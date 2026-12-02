package com.zfold8.controller.ui.view

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.zfold8.controller.data.PrefsRepository
import com.zfold8.controller.input.ControllerInputRouter
import com.zfold8.controller.model.AbxyLayout
import com.zfold8.controller.model.ControllerConfig
import com.zfold8.controller.model.GamepadButton
import com.zfold8.controller.model.HapticLevel
import com.zfold8.controller.model.RgbTheme
import com.zfold8.controller.model.StickId
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * Ultra-lightweight, zero-allocation Virtual Handheld Controller View engineered for heavy gaming
 * (e.g., Nintendo Switch emulation in Eden on Galaxy Z Fold 8):
 *  - Entire static obsidian chassis, recessed wells, divider bezel, and static RGB rings are
 *    pre-rendered ONCE into a cached Bitmap (staticDeckBitmap).
 *  - ZERO object allocations inside onDraw() (no Color.parseColor, no RectF, no RadialGradient!).
 *  - ZERO idle redraws (0% CPU/GPU usage when untouched!) unless user explicitly enables
 *    animated RGB (which is capped cleanly at ~24 FPS).
 */
class GamepadCanvasView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var dispatchToSystem: Boolean = true
    var onMenuLongPress: (() -> Unit)? = null

    private var config: ControllerConfig = PrefsRepository.config.value

    private val vibrator: Vibrator? by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            vm?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }

    // Geometry rects & centers computed ONLY in onSizeChanged
    private val rectLT = RectF()
    private val rectL1 = RectF()
    private val rectR1 = RectF()
    private val rectRT = RectF()
    private val rectPause = RectF()
    private val rectStart = RectF()
    private val rectPauseWell = RectF()
    private val rectStartWell = RectF()
    private val rectMenuArc = RectF()
    private val rectDpadUp = RectF()
    private val rectDpadDown = RectF()
    private val rectDpadLeft = RectF()
    private val rectDpadRight = RectF()

    private val centerMenu = PointF()
    private var radiusMenu = 0f

    private val centerDpad = PointF()
    private var radiusDpadWell = 0f
    private var dpadArmLen = 0f
    private var dpadArmHalfW = 0f
    private var dpadCornerR = 0f

    private val centerAbxy = PointF()
    private var radiusAbxyWell = 0f
    private var radiusFaceBtn = 0f
    private val faceCenters = mutableMapOf<GamepadButton, PointF>()

    private val centerLeftStick = PointF()
    private val centerRightStick = PointF()
    private var radiusStickRing = 0f
    private var radiusStickCap = 0f
    private var maxStickTravel = 0f

    private val centerL3 = PointF()
    private val centerR3 = PointF()
    private var radiusL3R3 = 0f

    // Cached static background bitmap (rebuilt ONLY on resize or config change)
    private var staticDeckBitmap: Bitmap? = null

    // Reusable pre-allocated stick cap RadialGradients translated via Matrix
    private var stickCapShaderNormal: RadialGradient? = null
    private var stickCapShaderPressed: RadialGradient? = null
    private val stickCapMatrix = Matrix()

    // Live interactive state
    private val pressedButtons = mutableSetOf<GamepadButton>()
    private val leftStickVec = PointF(0f, 0f)
    private val rightStickVec = PointF(0f, 0f)
    private var leftStickPointerId = MotionEvent.INVALID_POINTER_ID
    private var rightStickPointerId = MotionEvent.INVALID_POINTER_ID

    // Double-tap tracking for L3 / R3
    private var lastLeftStickTapMs = 0L
    private var lastRightStickTapMs = 0L

    // Menu long-press progress ring
    private val uiHandler = Handler(Looper.getMainLooper())
    private var menuDownTimeMs = 0L
    private var menuLongPressFired = false
    private val menuHoldRunnable = Runnable {
        if (pressedButtons.contains(GamepadButton.MENU) && !menuLongPressFired) {
            menuLongPressFired = true
            performHaptic(strong = true)
            onMenuLongPress?.invoke()
            invalidate()
        }
    }

    private sealed class PointerTarget {
        data class SingleButton(val button: GamepadButton) : PointerTarget()
        data object Dpad : PointerTarget()
        data object AbxyCluster : PointerTarget()
        data class Stick(val id: StickId) : PointerTarget()
    }

    private val pointerTargets = mutableMapOf<Int, PointerTarget>()
    private val dpadActiveByPointer = mutableMapOf<Int, Set<GamepadButton>>()
    private val abxyActiveByPointer = mutableMapOf<Int, Set<GamepadButton>>()

    // RGB animation (OFF by default -> 0% idle GPU usage; when ON -> gentle 24 FPS)
    private var rgbAngleDeg = 0f
    private val rgbMatrix = Matrix()
    private var rainbowShaderLeft: SweepGradient? = null
    private var rainbowShaderRight: SweepGradient? = null

    // Reusable Paints (ZERO allocations in onDraw!)
    private val paintFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val paintStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val paintGlow = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val paintText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }
    private val paintSmallText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
    }
    private val dpadPath = Path()

    private val animTickRunnable = object : Runnable {
        override fun run() {
            if (!isAttachedToWindow) return
            val needsRgbAnim = config.animateRgb && config.rgbTheme == RgbTheme.RAINBOW
            val needsMenuArc = menuDownTimeMs > 0L && !menuLongPressFired
            if (!needsRgbAnim && !needsMenuArc) return

            if (needsRgbAnim) {
                rgbAngleDeg = (rgbAngleDeg + 3.6f) % 360f
            }
            invalidate()
            // Gentle 24 FPS (~42ms) for optional RGB animation, 30 FPS for brief menu hold arc
            postDelayed(this, if (needsMenuArc) 32L else 42L)
        }
    }

    init {
        isFocusable = false
        isFocusableInTouchMode = false
    }

    fun applyConfig(newConfig: ControllerConfig) {
        val changedVisual = config.rgbTheme != newConfig.rgbTheme ||
            config.animateRgb != newConfig.animateRgb ||
            config.abxyLayout != newConfig.abxyLayout
        config = newConfig
        if (changedVisual) {
            rebuildFaceButtonPositions()
            rebuildRgbShaders()
            rebuildStaticDeckBitmap()
        }
        removeCallbacks(animTickRunnable)
        if (config.animateRgb && config.rgbTheme == RgbTheme.RAINBOW && isAttachedToWindow) {
            postDelayed(animTickRunnable, 42L)
        }
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (config.animateRgb && config.rgbTheme == RgbTheme.RAINBOW) {
            removeCallbacks(animTickRunnable)
            postDelayed(animTickRunnable, 42L)
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(animTickRunnable)
        uiHandler.removeCallbacks(menuHoldRunnable)
        clearAllPointers()
        recycleStaticBitmap()
        super.onDetachedFromWindow()
    }

    private fun recycleStaticBitmap() {
        staticDeckBitmap?.recycle()
        staticDeckBitmap = null
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return

        val wf = w.toFloat()
        val hf = h.toFloat()
        val unit = min(wf * 0.56f, hf)

        // Top shoulder & trigger pads right along the split boundary
        val topPadY = hf * 0.035f
        val shoulderH = (hf * 0.130f).coerceIn(unit * 0.10f, unit * 0.15f)
        val marginX = wf * 0.03f
        val gap = wf * 0.015f
        val outerW = (wf * 0.155f).coerceAtLeast(unit * 0.21f)
        val innerW = (wf * 0.135f).coerceAtLeast(unit * 0.18f)

        rectLT.set(marginX, topPadY, marginX + outerW, topPadY + shoulderH)
        rectL1.set(rectLT.right + gap, topPadY, rectLT.right + gap + innerW, topPadY + shoulderH)

        rectRT.set(wf - marginX - outerW, topPadY, wf - marginX, topPadY + shoulderH)
        rectR1.set(rectRT.left - gap - innerW, topPadY, rectRT.left - gap, topPadY + shoulderH)

        // Center Menu circular emblem
        radiusMenu = (unit * 0.062f).coerceAtLeast(18f)
        centerMenu.set(wf * 0.50f, topPadY + shoulderH * 0.85f + radiusMenu * 0.55f)
        rectMenuArc.set(
            centerMenu.x - radiusMenu * 1.15f,
            centerMenu.y - radiusMenu * 1.15f,
            centerMenu.x + radiusMenu * 1.15f,
            centerMenu.y + radiusMenu * 1.15f
        )

        // Pause & Start pills centered cleanly like the reference photo
        val pillW = (wf * 0.095f).coerceIn(unit * 0.12f, unit * 0.185f)
        val pillH = (unit * 0.048f).coerceAtLeast(16f)
        val pillY = hf * 0.450f
        val pillSpacing = pillW * 0.22f
        rectPause.set(wf * 0.50f - pillSpacing - pillW, pillY - pillH * 0.5f, wf * 0.50f - pillSpacing, pillY + pillH * 0.5f)
        rectStart.set(wf * 0.50f + pillSpacing, pillY - pillH * 0.5f, wf * 0.50f + pillSpacing + pillW, pillY + pillH * 0.5f)
        rectPauseWell.set(rectPause.left - 3f, rectPause.top - 3f, rectPause.right + 3f, rectPause.bottom + 3f)
        rectStartWell.set(rectStart.left - 3f, rectStart.top - 3f, rectStart.right + 3f, rectStart.bottom + 3f)

        // D-Pad & ABXY circular wells
        val wellRadius = (unit * 0.215f).coerceAtMost(wf * 0.175f)
        radiusDpadWell = wellRadius
        radiusAbxyWell = wellRadius
        val sideClusterX = (wf * 0.185f).coerceAtLeast(marginX + wellRadius * 1.04f)
        val midClusterY = hf * 0.435f

        centerDpad.set(sideClusterX, midClusterY)
        centerAbxy.set(wf - sideClusterX, midClusterY)

        dpadArmLen = wellRadius * 0.80f
        dpadArmHalfW = wellRadius * 0.27f
        dpadCornerR = dpadArmHalfW * 0.32f

        dpadPath.reset()
        dpadPath.addRoundRect(
            RectF(centerDpad.x - dpadArmHalfW, centerDpad.y - dpadArmLen, centerDpad.x + dpadArmHalfW, centerDpad.y + dpadArmLen),
            dpadCornerR, dpadCornerR, Path.Direction.CW
        )
        dpadPath.addRoundRect(
            RectF(centerDpad.x - dpadArmLen, centerDpad.y - dpadArmHalfW, centerDpad.x + dpadArmLen, centerDpad.y + dpadArmHalfW),
            dpadCornerR, dpadCornerR, Path.Direction.CW
        )

        rectDpadUp.set(centerDpad.x - dpadArmHalfW * 0.86f, centerDpad.y - dpadArmLen + 3f, centerDpad.x + dpadArmHalfW * 0.86f, centerDpad.y - dpadArmHalfW * 0.7f)
        rectDpadDown.set(centerDpad.x - dpadArmHalfW * 0.86f, centerDpad.y + dpadArmHalfW * 0.7f, centerDpad.x + dpadArmHalfW * 0.86f, centerDpad.y + dpadArmLen - 3f)
        rectDpadLeft.set(centerDpad.x - dpadArmLen + 3f, centerDpad.y - dpadArmHalfW * 0.86f, centerDpad.x - dpadArmHalfW * 0.7f, centerDpad.y + dpadArmHalfW * 0.86f)
        rectDpadRight.set(centerDpad.x + dpadArmHalfW * 0.7f, centerDpad.y - dpadArmHalfW * 0.86f, centerDpad.x + dpadArmLen - 3f, centerDpad.y + dpadArmHalfW * 0.86f)

        radiusFaceBtn = radiusAbxyWell * 0.30f
        rebuildFaceButtonPositions()

        // Dual bottom RGB Analog Sticks
        radiusStickRing = (unit * 0.165f).coerceAtMost(wf * 0.135f)
        radiusStickCap = radiusStickRing * 0.64f
        maxStickTravel = radiusStickRing * 0.56f

        val stickY = (hf * 0.775f).coerceAtMost(hf - radiusStickRing * 1.18f - hf * 0.03f)
        val idealStickOffset = (wf * 0.155f).coerceAtLeast(radiusStickRing * 1.28f)
        centerLeftStick.set(wf * 0.50f - idealStickOffset, stickY)
        centerRightStick.set(wf * 0.50f + idealStickOffset, stickY)

        // Dedicated tactile L3 / R3 buttons in the outer-bottom corners (clear of D-Pad/ABXY & RGB sticks)
        radiusL3R3 = (unit * 0.066f).coerceIn(22f, wf * 0.055f)
        val l3r3Y = (hf * 0.825f).coerceAtMost(hf - radiusL3R3 * 1.45f)
        val l3r3X = (wf * 0.115f).coerceAtLeast(marginX + radiusL3R3 * 1.2f)
        centerL3.set(l3r3X, l3r3Y)
        centerR3.set(wf - l3r3X, l3r3Y)

        // Pre-allocate origin-centered stick cap shaders (translated via Matrix in onDraw!)
        stickCapShaderNormal = RadialGradient(
            -radiusStickCap * 0.2f,
            -radiusStickCap * 0.2f,
            radiusStickCap * 1.2f,
            COL_STICK_CAP_TOP,
            COL_STICK_CAP_BOT,
            Shader.TileMode.CLAMP
        )
        stickCapShaderPressed = RadialGradient(
            -radiusStickCap * 0.2f,
            -radiusStickCap * 0.2f,
            radiusStickCap * 1.2f,
            COL_STICK_CAP_PRESSED,
            COL_STICK_CAP_BOT,
            Shader.TileMode.CLAMP
        )

        rebuildRgbShaders()
        rebuildStaticDeckBitmap()
    }

    private fun rebuildFaceButtonPositions() {
        faceCenters.clear()
        val offset = radiusAbxyWell * 0.56f
        val topBtn = if (config.abxyLayout == AbxyLayout.XBOX) GamepadButton.Y else GamepadButton.X
        val bottomBtn = if (config.abxyLayout == AbxyLayout.XBOX) GamepadButton.A else GamepadButton.B
        val leftBtn = if (config.abxyLayout == AbxyLayout.XBOX) GamepadButton.X else GamepadButton.Y
        val rightBtn = if (config.abxyLayout == AbxyLayout.XBOX) GamepadButton.B else GamepadButton.A

        faceCenters[topBtn] = PointF(centerAbxy.x, centerAbxy.y - offset)
        faceCenters[bottomBtn] = PointF(centerAbxy.x, centerAbxy.y + offset)
        faceCenters[leftBtn] = PointF(centerAbxy.x - offset, centerAbxy.y)
        faceCenters[rightBtn] = PointF(centerAbxy.x + offset, centerAbxy.y)
    }

    private fun rebuildRgbShaders() {
        if (radiusStickRing <= 0f) return
        val colors = when (config.rgbTheme) {
            RgbTheme.RAINBOW -> RAINBOW_COLORS
            RgbTheme.CYBER_CYAN -> CYAN_COLORS
            RgbTheme.NEON_VIOLET -> VIOLET_COLORS
            RgbTheme.FIRE_AMBER -> FIRE_COLORS
            RgbTheme.STEALTH -> STEALTH_COLORS
        }
        rainbowShaderLeft = SweepGradient(centerLeftStick.x, centerLeftStick.y, colors, null)
        rainbowShaderRight = SweepGradient(centerRightStick.x, centerRightStick.y, colors, null)
    }

    /**
     * Pre-renders ALL static elements (chassis gradient, divider bar, recessed wells,
     * unpressed button bodies, static RGB rings if animateRgb is OFF) ONCE into an offscreen Bitmap.
     */
    private fun rebuildStaticDeckBitmap() {
        if (width <= 0 || height <= 0) return
        recycleStaticBitmap()

        val bmp = try {
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        } catch (_: OutOfMemoryError) {
            return
        }
        val c = Canvas(bmp)
        val wf = width.toFloat()
        val hf = height.toFloat()

        // 1. Matte Obsidian Deck Gradient
        paintFill.shader = LinearGradient(
            0f, 0f, 0f, hf,
            intArrayOf(COL_BG_TOP, COL_BG_MID, COL_BG_BOT),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP
        )
        c.drawRect(0f, 0f, wf, hf, paintFill)
        paintFill.shader = null

        // Subtle divider bezel line at top edge
        paintFill.color = COL_BEZEL
        c.drawRect(0f, 0f, wf, 3.5f, paintFill)
        paintFill.color = COL_BEZEL_GLOW
        c.drawRect(wf * 0.28f, 0f, wf * 0.72f, 2.5f, paintFill)

        // 2. Unpressed Shoulder Buttons
        drawShoulderButton(c, rectLT, "LT", pressed = false, isTrigger = true)
        drawShoulderButton(c, rectL1, "L1", pressed = false, isTrigger = false)
        drawShoulderButton(c, rectR1, "R1", pressed = false, isTrigger = false)
        drawShoulderButton(c, rectRT, "RT", pressed = false, isTrigger = true)

        // 3. Unpressed Menu Button + label
        drawMenuButton(c, pressed = false, drawArc = false)

        // 4. Unpressed Pause & Start Pills
        drawPillButton(c, rectPause, rectPauseWell, "PAUSE", pressed = false)
        drawPillButton(c, rectStart, rectStartWell, "START", pressed = false)

        // 5. Recessed D-Pad Well & unpressed cross
        drawDpadBase(c)

        // 6. Recessed ABXY Well & unpressed buttons
        paintFill.color = COL_WELL
        c.drawCircle(centerAbxy.x, centerAbxy.y, radiusAbxyWell, paintFill)
        paintStroke.color = COL_WELL_BORDER
        paintStroke.strokeWidth = 2f
        c.drawCircle(centerAbxy.x, centerAbxy.y, radiusAbxyWell, paintStroke)
        for ((btn, pos) in faceCenters) {
            drawSingleFaceButton(c, btn, pos, pressed = false)
        }

        // 7. Analog Stick outer recessed wells & static RGB rings (when animateRgb == false)
        drawStickSocketStatic(c, centerLeftStick, rainbowShaderLeft)
        drawStickSocketStatic(c, centerRightStick, rainbowShaderRight)

        // 8. Dedicated L3 / R3 tactile buttons (unpressed base)
        drawThumbClickButton(c, centerL3, "L3", pressed = false)
        drawThumbClickButton(c, centerR3, "R3", pressed = false)

        staticDeckBitmap = bmp
    }

    private fun drawStickSocketStatic(canvas: Canvas, center: PointF, shader: SweepGradient?) {
        val ringR = radiusStickRing
        paintFill.color = COL_STICK_WELL
        canvas.drawCircle(center.x, center.y, ringR * 1.12f, paintFill)

        if (!config.animateRgb && shader != null) {
            rgbMatrix.reset()
            rgbMatrix.setRotate(rgbAngleDeg, center.x, center.y)
            shader.setLocalMatrix(rgbMatrix)

            paintGlow.shader = shader
            paintGlow.strokeWidth = ringR * 0.16f
            paintGlow.alpha = 90
            canvas.drawCircle(center.x, center.y, ringR * 0.94f, paintGlow)

            paintStroke.shader = shader
            paintStroke.strokeWidth = ringR * 0.09f
            paintStroke.alpha = 255
            canvas.drawCircle(center.x, center.y, ringR * 0.94f, paintStroke)

            paintGlow.shader = null
            paintGlow.alpha = 255
            paintStroke.shader = null
        }

        paintFill.color = COL_STICK_SOCKET
        canvas.drawCircle(center.x, center.y, ringR * 0.85f, paintFill)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bmp = staticDeckBitmap
        if (bmp != null && !bmp.isRecycled) {
            // Single ultra-fast blit of the entire static controller!
            canvas.drawBitmap(bmp, 0f, 0f, null)
        }

        // Draw ONLY pressed buttons (zero work when unpressed!)
        if (pressedButtons.isNotEmpty()) {
            if (pressedButtons.contains(GamepadButton.LT)) drawShoulderButton(canvas, rectLT, "LT", true, true)
            if (pressedButtons.contains(GamepadButton.L1)) drawShoulderButton(canvas, rectL1, "L1", true, false)
            if (pressedButtons.contains(GamepadButton.R1)) drawShoulderButton(canvas, rectR1, "R1", true, false)
            if (pressedButtons.contains(GamepadButton.RT)) drawShoulderButton(canvas, rectRT, "RT", true, true)

            if (pressedButtons.contains(GamepadButton.PAUSE)) drawPillButton(canvas, rectPause, rectPauseWell, "PAUSE", true)
            if (pressedButtons.contains(GamepadButton.START)) drawPillButton(canvas, rectStart, rectStartWell, "START", true)
            if (pressedButtons.contains(GamepadButton.MENU)) drawMenuButton(canvas, pressed = true, drawArc = true)
            if (pressedButtons.contains(GamepadButton.L3)) drawThumbClickButton(canvas, centerL3, "L3", pressed = true)
            if (pressedButtons.contains(GamepadButton.R3)) drawThumbClickButton(canvas, centerR3, "R3", pressed = true)

            val up = pressedButtons.contains(GamepadButton.DPAD_UP)
            val down = pressedButtons.contains(GamepadButton.DPAD_DOWN)
            val left = pressedButtons.contains(GamepadButton.DPAD_LEFT)
            val right = pressedButtons.contains(GamepadButton.DPAD_RIGHT)
            if (up || down || left || right) {
                drawDpadHighlights(canvas, up, down, left, right)
            }

            for ((btn, pos) in faceCenters) {
                if (pressedButtons.contains(btn)) {
                    drawSingleFaceButton(canvas, btn, pos, pressed = true)
                }
            }
        }

        // Optional animated RGB ring redraw + dynamic thumbstick caps
        drawStickDynamic(
            canvas,
            centerLeftStick,
            leftStickVec,
            rainbowShaderLeft,
            isActive = leftStickPointerId != MotionEvent.INVALID_POINTER_ID,
            isL3Pressed = pressedButtons.contains(GamepadButton.L3),
            label = "L"
        )
        drawStickDynamic(
            canvas,
            centerRightStick,
            rightStickVec,
            rainbowShaderRight,
            isActive = rightStickPointerId != MotionEvent.INVALID_POINTER_ID,
            isL3Pressed = pressedButtons.contains(GamepadButton.R3),
            label = "R"
        )
    }

    private fun drawShoulderButton(
        canvas: Canvas,
        rect: RectF,
        label: String,
        pressed: Boolean,
        isTrigger: Boolean
    ) {
        val corner = rect.height() * 0.42f
        val accent = if (isTrigger) COL_CYAN else COL_VIOLET

        if (pressed) {
            paintGlow.color = if (isTrigger) COL_CYAN_GLOW else COL_VIOLET_GLOW
            paintGlow.strokeWidth = 5f
            canvas.drawRoundRect(rect, corner, corner, paintGlow)
        }

        paintFill.color = if (pressed) COL_BTN_PRESSED else COL_BTN_NORMAL
        canvas.drawRoundRect(rect, corner, corner, paintFill)

        paintStroke.color = if (pressed) accent else COL_BTN_BORDER
        paintStroke.strokeWidth = if (pressed) 2.8f else 1.8f
        canvas.drawRoundRect(rect, corner, corner, paintStroke)

        paintStroke.color = if (pressed) COL_TOP_SPEC_ON else COL_TOP_SPEC_OFF
        paintStroke.strokeWidth = 1.4f
        canvas.drawLine(rect.left + corner, rect.top + 2.5f, rect.right - corner, rect.top + 2.5f, paintStroke)

        paintText.color = if (pressed) accent else COL_TEXT_LIGHT
        paintText.textSize = rect.height() * 0.42f
        val textY = rect.centerY() - (paintText.descent() + paintText.ascent()) * 0.5f
        canvas.drawText(label, rect.centerX(), textY, paintText)
    }

    private fun drawMenuButton(canvas: Canvas, pressed: Boolean, drawArc: Boolean) {
        val r = radiusMenu
        paintFill.color = COL_WELL
        canvas.drawCircle(centerMenu.x, centerMenu.y, r * 1.16f, paintFill)

        paintFill.color = if (pressed) COL_BTN_PRESSED else COL_BTN_MENU
        canvas.drawCircle(centerMenu.x, centerMenu.y, r, paintFill)

        paintStroke.color = if (pressed) COL_CYAN else COL_BTN_BORDER
        paintStroke.strokeWidth = 2.2f
        canvas.drawCircle(centerMenu.x, centerMenu.y, r, paintStroke)

        val barW = r * 0.72f
        val barGap = r * 0.28f
        paintStroke.color = if (pressed) COL_CYAN else COL_TEXT_MUTED
        paintStroke.strokeWidth = (r * 0.12f).coerceAtLeast(2.2f)
        paintStroke.strokeCap = Paint.Cap.ROUND
        canvas.drawLine(centerMenu.x - barW * 0.5f, centerMenu.y - barGap, centerMenu.x + barW * 0.5f, centerMenu.y - barGap, paintStroke)
        canvas.drawLine(centerMenu.x - barW * 0.5f, centerMenu.y, centerMenu.x + barW * 0.5f, centerMenu.y, paintStroke)
        canvas.drawLine(centerMenu.x - barW * 0.5f, centerMenu.y + barGap, centerMenu.x + barW * 0.5f, centerMenu.y + barGap, paintStroke)

        if (drawArc && menuDownTimeMs > 0L && !menuLongPressFired) {
            val elapsed = (System.currentTimeMillis() - menuDownTimeMs).coerceIn(0L, 450L)
            val sweep = 360f * (elapsed / 450f)
            paintStroke.color = COL_CYAN
            paintStroke.strokeWidth = 4f
            canvas.drawArc(rectMenuArc, -90f, sweep, false, paintStroke)
        }

        paintSmallText.color = COL_TEXT_DIM
        paintSmallText.textSize = (r * 0.44f).coerceAtLeast(10f)
        canvas.drawText("MENU", centerMenu.x, centerMenu.y + r * 1.62f, paintSmallText)
    }

    private fun drawPillButton(canvas: Canvas, rect: RectF, wellRect: RectF, label: String, pressed: Boolean) {
        val radius = rect.height() * 0.5f
        paintFill.color = COL_STICK_WELL
        canvas.drawRoundRect(wellRect, radius + 3f, radius + 3f, paintFill)

        paintFill.color = if (pressed) COL_PILL_PRESSED else COL_PILL_NORMAL
        canvas.drawRoundRect(rect, radius, radius, paintFill)

        paintStroke.color = if (pressed) COL_SKY else COL_BTN_BORDER
        paintStroke.strokeWidth = if (pressed) 2.4f else 1.5f
        canvas.drawRoundRect(rect, radius, radius, paintStroke)

        paintSmallText.textSize = (rect.height() * 0.62f).coerceAtLeast(11f)
        paintSmallText.color = if (pressed) COL_SKY_LIGHT else COL_BLUE_LED
        canvas.drawText(label, rect.centerX(), rect.bottom + paintSmallText.textSize * 1.25f, paintSmallText)
    }

    private fun drawDpadBase(canvas: Canvas) {
        val cx = centerDpad.x
        val cy = centerDpad.y
        paintFill.color = COL_WELL
        canvas.drawCircle(cx, cy, radiusDpadWell, paintFill)
        paintStroke.color = COL_WELL_BORDER
        paintStroke.strokeWidth = 2f
        canvas.drawCircle(cx, cy, radiusDpadWell, paintStroke)

        paintFill.color = COL_DPAD_BODY
        canvas.drawPath(dpadPath, paintFill)
        paintStroke.color = COL_BTN_BORDER
        paintStroke.strokeWidth = 2f
        canvas.drawPath(dpadPath, paintStroke)

        paintFill.color = COL_DPAD_CENTER
        canvas.drawCircle(cx, cy, dpadArmHalfW * 0.72f, paintFill)

        val chevOff = dpadArmLen * 0.66f
        val chevSize = dpadArmHalfW * 0.38f
        drawChevron(canvas, cx, cy - chevOff, 0f, chevSize, false)
        drawChevron(canvas, cx, cy + chevOff, 180f, chevSize, false)
        drawChevron(canvas, cx - chevOff, cy, -90f, chevSize, false)
        drawChevron(canvas, cx + chevOff, cy, 90f, chevSize, false)
    }

    private fun drawDpadHighlights(canvas: Canvas, up: Boolean, down: Boolean, left: Boolean, right: Boolean) {
        val cx = centerDpad.x
        val cy = centerDpad.y
        val chevOff = dpadArmLen * 0.66f
        val chevSize = dpadArmHalfW * 0.38f

        paintFill.color = COL_DPAD_ACTIVE
        if (up) {
            canvas.drawRoundRect(rectDpadUp, dpadCornerR, dpadCornerR, paintFill)
            drawChevron(canvas, cx, cy - chevOff, 0f, chevSize, true)
        }
        if (down) {
            canvas.drawRoundRect(rectDpadDown, dpadCornerR, dpadCornerR, paintFill)
            drawChevron(canvas, cx, cy + chevOff, 180f, chevSize, true)
        }
        if (left) {
            canvas.drawRoundRect(rectDpadLeft, dpadCornerR, dpadCornerR, paintFill)
            drawChevron(canvas, cx - chevOff, cy, -90f, chevSize, true)
        }
        if (right) {
            canvas.drawRoundRect(rectDpadRight, dpadCornerR, dpadCornerR, paintFill)
            drawChevron(canvas, cx + chevOff, cy, 90f, chevSize, true)
        }
    }

    private fun drawChevron(canvas: Canvas, x: Float, y: Float, deg: Float, size: Float, active: Boolean) {
        canvas.save()
        canvas.translate(x, y)
        canvas.rotate(deg)
        paintStroke.color = if (active) Color.WHITE else COL_CHEVRON
        paintStroke.strokeWidth = 2.6f
        paintStroke.strokeCap = Paint.Cap.ROUND
        canvas.drawLine(-size, size * 0.45f, 0f, -size * 0.55f, paintStroke)
        canvas.drawLine(0f, -size * 0.55f, size, size * 0.45f, paintStroke)
        canvas.restore()
    }

    private fun drawSingleFaceButton(canvas: Canvas, btn: GamepadButton, pos: PointF, pressed: Boolean) {
        val letterColor = when (btn) {
            GamepadButton.A -> COL_BTN_A
            GamepadButton.B -> COL_BTN_B
            GamepadButton.X -> COL_BTN_X
            GamepadButton.Y -> COL_BTN_Y
            else -> Color.WHITE
        }

        if (pressed) {
            paintGlow.color = (letterColor and 0x00FFFFFF) or 0xA0000000.toInt()
            paintGlow.strokeWidth = 6f
            canvas.drawCircle(pos.x, pos.y, radiusFaceBtn * 1.06f, paintGlow)
        }

        paintFill.color = if (pressed) COL_BTN_PRESSED else COL_BTN_FACE
        canvas.drawCircle(pos.x, pos.y, radiusFaceBtn, paintFill)

        paintStroke.color = if (pressed) letterColor else COL_BTN_BORDER
        paintStroke.strokeWidth = if (pressed) 2.8f else 1.8f
        canvas.drawCircle(pos.x, pos.y, radiusFaceBtn, paintStroke)

        paintText.color = if (pressed) Color.WHITE else letterColor
        paintText.textSize = radiusFaceBtn * 0.96f
        val ty = pos.y - (paintText.descent() + paintText.ascent()) * 0.5f
        canvas.drawText(btn.displayLabel, pos.x, ty, paintText)
    }

    private fun drawThumbClickButton(canvas: Canvas, center: PointF, label: String, pressed: Boolean) {
        val r = radiusL3R3
        if (r <= 0f) return

        paintFill.color = COL_WELL
        canvas.drawCircle(center.x, center.y, r * 1.15f, paintFill)

        if (pressed) {
            paintGlow.color = COL_AMBER_GLOW
            paintGlow.strokeWidth = 5f
            canvas.drawCircle(center.x, center.y, r * 1.05f, paintGlow)
        }

        paintFill.color = if (pressed) COL_BTN_PRESSED else COL_BTN_NORMAL
        canvas.drawCircle(center.x, center.y, r, paintFill)

        paintStroke.color = if (pressed) COL_AMBER else COL_BTN_BORDER
        paintStroke.strokeWidth = if (pressed) 2.6f else 1.8f
        canvas.drawCircle(center.x, center.y, r, paintStroke)

        paintSmallText.color = if (pressed) COL_AMBER else COL_TEXT_MUTED
        paintSmallText.textSize = r * 0.68f
        val ty = center.y - (paintSmallText.descent() + paintSmallText.ascent()) * 0.5f
        canvas.drawText(label, center.x, ty, paintSmallText)
    }

    private fun drawStickDynamic(
        canvas: Canvas,
        center: PointF,
        vec: PointF,
        shader: SweepGradient?,
        isActive: Boolean,
        isL3Pressed: Boolean,
        label: String
    ) {
        val ringR = radiusStickRing

        // Only redraw the RGB ring dynamically when animateRgb is ON or when stick is actively moved!
        if ((config.animateRgb || isActive) && shader != null) {
            rgbMatrix.reset()
            rgbMatrix.setRotate(rgbAngleDeg, center.x, center.y)
            shader.setLocalMatrix(rgbMatrix)

            paintGlow.shader = shader
            paintGlow.strokeWidth = if (isActive) ringR * 0.22f else ringR * 0.16f
            paintGlow.alpha = if (isActive) 140 else 90
            canvas.drawCircle(center.x, center.y, ringR * 0.94f, paintGlow)

            paintStroke.shader = shader
            paintStroke.strokeWidth = if (isActive) ringR * 0.11f else ringR * 0.09f
            paintStroke.alpha = 255
            canvas.drawCircle(center.x, center.y, ringR * 0.94f, paintStroke)

            paintGlow.shader = null
            paintGlow.alpha = 255
            paintStroke.shader = null

            paintFill.color = COL_STICK_SOCKET
            canvas.drawCircle(center.x, center.y, ringR * 0.85f, paintFill)
        }

        val capX = center.x + vec.x * maxStickTravel
        val capY = center.y + vec.y * maxStickTravel

        // Drop shadow under thumbstick cap
        paintFill.color = COL_CAP_SHADOW
        canvas.drawCircle(capX, capY + 4f, radiusStickCap * 1.04f, paintFill)

        // Reuse pre-allocated RadialGradient via Matrix translation (ZERO allocation!)
        val capShader = if (isL3Pressed) stickCapShaderPressed else stickCapShaderNormal
        if (capShader != null) {
            stickCapMatrix.setTranslate(capX, capY)
            capShader.setLocalMatrix(stickCapMatrix)
            paintFill.shader = capShader
            canvas.drawCircle(capX, capY, radiusStickCap, paintFill)
            paintFill.shader = null
        }

        paintStroke.color = if (isActive || isL3Pressed) COL_SKY else COL_BTN_BORDER
        paintStroke.strokeWidth = 2.2f
        canvas.drawCircle(capX, capY, radiusStickCap * 0.72f, paintStroke)

        paintSmallText.color = if (isActive) COL_CAP_LABEL_ON else COL_CAP_LABEL_OFF
        paintSmallText.textSize = radiusStickCap * 0.36f
        val ty = capY - (paintSmallText.descent() + paintSmallText.ascent()) * 0.5f
        canvas.drawText(if (isL3Pressed) "${label}3" else label, capX, ty, paintSmallText)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        val idx = event.actionIndex

        when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val pointerId = event.getPointerId(idx)
                assignPointer(pointerId, event.getX(idx), event.getY(idx))
            }
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until event.pointerCount) {
                    updatePointerMove(event.getPointerId(i), event.getX(i), event.getY(i))
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                releasePointer(event.getPointerId(idx))
            }
            MotionEvent.ACTION_CANCEL -> {
                clearAllPointers()
            }
        }
        invalidate()
        return true
    }

    private fun assignPointer(pointerId: Int, x: Float, y: Float) {
        val slop = 14f
        when {
            containsSlop(rectLT, x, y, slop) -> {
                pointerTargets[pointerId] = PointerTarget.SingleButton(GamepadButton.LT)
                setButtonPressed(GamepadButton.LT, true)
                return
            }
            containsSlop(rectL1, x, y, slop) -> {
                pointerTargets[pointerId] = PointerTarget.SingleButton(GamepadButton.L1)
                setButtonPressed(GamepadButton.L1, true)
                return
            }
            containsSlop(rectR1, x, y, slop) -> {
                pointerTargets[pointerId] = PointerTarget.SingleButton(GamepadButton.R1)
                setButtonPressed(GamepadButton.R1, true)
                return
            }
            containsSlop(rectRT, x, y, slop) -> {
                pointerTargets[pointerId] = PointerTarget.SingleButton(GamepadButton.RT)
                setButtonPressed(GamepadButton.RT, true)
                return
            }
            containsSlop(rectPause, x, y, slop * 1.4f) -> {
                pointerTargets[pointerId] = PointerTarget.SingleButton(GamepadButton.PAUSE)
                setButtonPressed(GamepadButton.PAUSE, true)
                return
            }
            containsSlop(rectStart, x, y, slop * 1.4f) -> {
                pointerTargets[pointerId] = PointerTarget.SingleButton(GamepadButton.START)
                setButtonPressed(GamepadButton.START, true)
                return
            }
            dist(x, y, centerMenu.x, centerMenu.y) <= radiusMenu * 1.55f -> {
                pointerTargets[pointerId] = PointerTarget.SingleButton(GamepadButton.MENU)
                menuDownTimeMs = System.currentTimeMillis()
                menuLongPressFired = false
                setButtonPressed(GamepadButton.MENU, true)
                uiHandler.removeCallbacks(menuHoldRunnable)
                uiHandler.postDelayed(menuHoldRunnable, 450L)
                removeCallbacks(animTickRunnable)
                postDelayed(animTickRunnable, 32L)
                return
            }
            dist(x, y, centerL3.x, centerL3.y) <= radiusL3R3 * 1.50f -> {
                pointerTargets[pointerId] = PointerTarget.SingleButton(GamepadButton.L3)
                setButtonPressed(GamepadButton.L3, true)
                return
            }
            dist(x, y, centerR3.x, centerR3.y) <= radiusL3R3 * 1.50f -> {
                pointerTargets[pointerId] = PointerTarget.SingleButton(GamepadButton.R3)
                setButtonPressed(GamepadButton.R3, true)
                return
            }
        }

        val stickHitR = radiusStickRing * 1.35f
        if (leftStickPointerId == MotionEvent.INVALID_POINTER_ID &&
            dist(x, y, centerLeftStick.x, centerLeftStick.y) <= stickHitR
        ) {
            leftStickPointerId = pointerId
            pointerTargets[pointerId] = PointerTarget.Stick(StickId.LEFT)
            val now = System.currentTimeMillis()
            if (now - lastLeftStickTapMs in 40L..260L) {
                setButtonPressed(GamepadButton.L3, true)
            }
            lastLeftStickTapMs = now
            updateStickFromTouch(StickId.LEFT, x, y)
            return
        }
        if (rightStickPointerId == MotionEvent.INVALID_POINTER_ID &&
            dist(x, y, centerRightStick.x, centerRightStick.y) <= stickHitR
        ) {
            rightStickPointerId = pointerId
            pointerTargets[pointerId] = PointerTarget.Stick(StickId.RIGHT)
            val now = System.currentTimeMillis()
            if (now - lastRightStickTapMs in 40L..260L) {
                setButtonPressed(GamepadButton.R3, true)
            }
            lastRightStickTapMs = now
            updateStickFromTouch(StickId.RIGHT, x, y)
            return
        }

        if (dist(x, y, centerDpad.x, centerDpad.y) <= radiusDpadWell * 1.28f) {
            pointerTargets[pointerId] = PointerTarget.Dpad
            updateDpadPointer(pointerId, x, y)
            return
        }

        if (dist(x, y, centerAbxy.x, centerAbxy.y) <= radiusAbxyWell * 1.28f) {
            pointerTargets[pointerId] = PointerTarget.AbxyCluster
            updateAbxyPointer(pointerId, x, y)
            return
        }
    }

    private fun updatePointerMove(pointerId: Int, x: Float, y: Float) {
        when (val target = pointerTargets[pointerId]) {
            is PointerTarget.Stick -> updateStickFromTouch(target.id, x, y)
            PointerTarget.Dpad -> updateDpadPointer(pointerId, x, y)
            PointerTarget.AbxyCluster -> updateAbxyPointer(pointerId, x, y)
            is PointerTarget.SingleButton, null -> Unit
        }
    }

    private fun releasePointer(pointerId: Int) {
        when (val target = pointerTargets.remove(pointerId)) {
            is PointerTarget.SingleButton -> {
                if (target.button == GamepadButton.MENU) {
                    uiHandler.removeCallbacks(menuHoldRunnable)
                    menuDownTimeMs = 0L
                }
                setButtonPressed(target.button, false)
            }
            PointerTarget.Dpad -> {
                dpadActiveByPointer.remove(pointerId)
                recomputeDpadButtons()
            }
            PointerTarget.AbxyCluster -> {
                abxyActiveByPointer.remove(pointerId)
                recomputeAbxyButtons()
            }
            is PointerTarget.Stick -> {
                if (target.id == StickId.LEFT) {
                    leftStickPointerId = MotionEvent.INVALID_POINTER_ID
                    leftStickVec.set(0f, 0f)
                    setButtonPressed(GamepadButton.L3, false)
                    ControllerInputRouter.onStickChanged(StickId.LEFT, 0f, 0f, active = false, dispatchToSystem = dispatchToSystem)
                } else {
                    rightStickPointerId = MotionEvent.INVALID_POINTER_ID
                    rightStickVec.set(0f, 0f)
                    setButtonPressed(GamepadButton.R3, false)
                    ControllerInputRouter.onStickChanged(StickId.RIGHT, 0f, 0f, active = false, dispatchToSystem = dispatchToSystem)
                }
            }
            null -> Unit
        }
    }

    private fun clearAllPointers() {
        val ids = pointerTargets.keys.toList()
        ids.forEach { releasePointer(it) }
        pointerTargets.clear()
        dpadActiveByPointer.clear()
        abxyActiveByPointer.clear()
    }

    private fun updateStickFromTouch(stickId: StickId, x: Float, y: Float) {
        val center = if (stickId == StickId.LEFT) centerLeftStick else centerRightStick
        val dx = x - center.x
        val dy = y - center.y
        val distance = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        val clampedDist = min(distance, maxStickTravel)
        val angle = atan2(dy.toDouble(), dx.toDouble())
        val normX = if (maxStickTravel > 0f) (cos(angle) * clampedDist / maxStickTravel).toFloat() else 0f
        val normY = if (maxStickTravel > 0f) (sin(angle) * clampedDist / maxStickTravel).toFloat() else 0f

        if (stickId == StickId.LEFT) {
            leftStickVec.set(normX, normY)
        } else {
            rightStickVec.set(normX, normY)
        }
        ControllerInputRouter.onStickChanged(stickId, normX, normY, active = true, dispatchToSystem = dispatchToSystem)
    }

    private fun updateDpadPointer(pointerId: Int, x: Float, y: Float) {
        val dx = x - centerDpad.x
        val dy = y - centerDpad.y
        val distance = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        val deadCenter = radiusDpadWell * 0.17f

        val next = mutableSetOf<GamepadButton>()
        if (distance >= deadCenter) {
            // Crisp 60-degree pure cardinal zones (+/-30 deg) + 30-degree diagonal corners
            // Prevents accidental wrong-direction misfires when tapping Up/Down/Left/Right!
            val deg = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble()))
            if (deg in -150.0..-30.0) next.add(GamepadButton.DPAD_UP)
            if (deg in 30.0..150.0) next.add(GamepadButton.DPAD_DOWN)
            if (deg >= 120.0 || deg <= -120.0) next.add(GamepadButton.DPAD_LEFT)
            if (deg in -60.0..60.0) next.add(GamepadButton.DPAD_RIGHT)
        }
        dpadActiveByPointer[pointerId] = next
        recomputeDpadButtons()
    }

    private fun recomputeDpadButtons() {
        val union = dpadActiveByPointer.values.flatten().toSet()
        setButtonPressed(GamepadButton.DPAD_UP, union.contains(GamepadButton.DPAD_UP))
        setButtonPressed(GamepadButton.DPAD_DOWN, union.contains(GamepadButton.DPAD_DOWN))
        setButtonPressed(GamepadButton.DPAD_LEFT, union.contains(GamepadButton.DPAD_LEFT))
        setButtonPressed(GamepadButton.DPAD_RIGHT, union.contains(GamepadButton.DPAD_RIGHT))
    }

    private fun updateAbxyPointer(pointerId: Int, x: Float, y: Float) {
        val hitThreshold = radiusFaceBtn * 1.48f
        val next = mutableSetOf<GamepadButton>()
        for ((btn, center) in faceCenters) {
            if (dist(x, y, center.x, center.y) <= hitThreshold) {
                next.add(btn)
            }
        }
        abxyActiveByPointer[pointerId] = next
        recomputeAbxyButtons()
    }

    private fun recomputeAbxyButtons() {
        val union = abxyActiveByPointer.values.flatten().toSet()
        setButtonPressed(GamepadButton.A, union.contains(GamepadButton.A))
        setButtonPressed(GamepadButton.B, union.contains(GamepadButton.B))
        setButtonPressed(GamepadButton.X, union.contains(GamepadButton.X))
        setButtonPressed(GamepadButton.Y, union.contains(GamepadButton.Y))
    }

    private fun setButtonPressed(button: GamepadButton, pressed: Boolean) {
        val changed = if (pressed) pressedButtons.add(button) else pressedButtons.remove(button)
        if (!changed) return

        if (pressed) {
            performHaptic(strong = button == GamepadButton.LT || button == GamepadButton.RT)
        }
        ControllerInputRouter.onButtonChanged(button, pressed, dispatchToSystem = dispatchToSystem)
    }

    private fun performHaptic(strong: Boolean = false) {
        val level = config.hapticLevel
        if (level == HapticLevel.OFF) return
        val vib = vibrator ?: return
        if (!vib.hasVibrator()) return
        val dur = if (strong) (level.durationMs + 5L) else level.durationMs
        val amp = if (strong) (level.amplitude + 25).coerceAtMost(255) else level.amplitude
        runCatching {
            vib.vibrate(VibrationEffect.createOneShot(dur, amp))
        }
    }

    private fun containsSlop(rect: RectF, x: Float, y: Float, slop: Float): Boolean {
        return x >= rect.left - slop && x <= rect.right + slop && y >= rect.top - slop && y <= rect.bottom + slop
    }

    private fun dist(x1: Float, y1: Float, x2: Float, y2: Float): Float {
        return hypot((x1 - x2).toDouble(), (y1 - y2).toDouble()).toFloat()
    }

    companion object {
        // Pre-parsed color constants (ZERO Color.parseColor calls at draw time!)
        private const val COL_BG_TOP = 0xFF0D0F15.toInt()
        private const val COL_BG_MID = 0xFF07080B.toInt()
        private const val COL_BG_BOT = 0xFF0C0E14.toInt()
        private const val COL_BEZEL = 0xFF1B202E.toInt()
        private const val COL_BEZEL_GLOW = 0x6E00E5FF
        private const val COL_CYAN = 0xFF00E5FF.toInt()
        private const val COL_CYAN_GLOW = 0x9100E5FF.toInt()
        private const val COL_VIOLET = 0xFFA78BFA.toInt()
        private const val COL_VIOLET_GLOW = 0x91A78BFA.toInt()
        private const val COL_AMBER = 0xFFF59E0B.toInt()
        private const val COL_AMBER_GLOW = 0x96F59E0B.toInt()
        private const val COL_BTN_PRESSED = 0xFF232B3D.toInt()
        private const val COL_BTN_NORMAL = 0xFF141720.toInt()
        private const val COL_BTN_MENU = 0xFF161922.toInt()
        private const val COL_BTN_FACE = 0xFF161923.toInt()
        private const val COL_BTN_BORDER = 0xFF2B3142.toInt()
        private const val COL_TOP_SPEC_ON = 0x82FFFFFF.toInt()
        private const val COL_TOP_SPEC_OFF = 0x37FFFFFF
        private const val COL_TEXT_LIGHT = 0xFFCBD5E1.toInt()
        private const val COL_TEXT_MUTED = 0xFF94A3B8.toInt()
        private const val COL_TEXT_DIM = 0xFF64748B.toInt()
        private const val COL_WELL = 0xFF050608.toInt()
        private const val COL_WELL_BORDER = 0xFF1D2230.toInt()
        private const val COL_STICK_WELL = 0xFF040507.toInt()
        private const val COL_STICK_SOCKET = 0xFF0A0C12.toInt()
        private const val COL_PILL_PRESSED = 0xFF243048.toInt()
        private const val COL_PILL_NORMAL = 0xFF181B24.toInt()
        private const val COL_SKY = 0xFF38BDF8.toInt()
        private const val COL_SKY_LIGHT = 0xFF7DD3FC.toInt()
        private const val COL_BLUE_LED = 0xFF3B82F6.toInt()
        private const val COL_DPAD_BODY = 0xFF171A23.toInt()
        private const val COL_DPAD_CENTER = 0xFF0F1118.toInt()
        private const val COL_DPAD_ACTIVE = 0xAA00E5FF.toInt()
        private const val COL_CHEVRON = 0xFF475569.toInt()
        private const val COL_BTN_A = 0xFF4ADE80.toInt()
        private const val COL_BTN_B = 0xFFF87171.toInt()
        private const val COL_BTN_X = 0xFF60A5FA.toInt()
        private const val COL_BTN_Y = 0xFFFACC15.toInt()
        private const val COL_CAP_SHADOW = 0x96000000.toInt()
        private const val COL_STICK_CAP_TOP = 0xFF232836.toInt()
        private const val COL_STICK_CAP_PRESSED = 0xFF334155.toInt()
        private const val COL_STICK_CAP_BOT = 0xFF0E1016.toInt()
        private const val COL_CAP_LABEL_ON = 0xD2E2E8F0.toInt()
        private const val COL_CAP_LABEL_OFF = 0x69E2E8F0

        private val RAINBOW_COLORS = intArrayOf(
            0xFFFF2CF7.toInt(),
            0xFF00E5FF.toInt(),
            0xFF00FF9D.toInt(),
            0xFFFFD600.toInt(),
            0xFFFF3D71.toInt(),
            0xFFFF2CF7.toInt()
        )
        private val CYAN_COLORS = intArrayOf(0xFF00E5FF.toInt(), 0xFF2979FF.toInt(), 0xFF18FFFF.toInt(), 0xFF00E5FF.toInt())
        private val VIOLET_COLORS = intArrayOf(0xFFE040FB.toInt(), 0xFF7C4DFF.toInt(), 0xFFFF4081.toInt(), 0xFFE040FB.toInt())
        private val FIRE_COLORS = intArrayOf(0xFFFF9100.toInt(), 0xFFFF3D00.toInt(), 0xFFFFD740.toInt(), 0xFFFF9100.toInt())
        private val STEALTH_COLORS = intArrayOf(0xFF374151.toInt(), 0xFF6B7280.toInt(), 0xFF374151.toInt())
    }
}
