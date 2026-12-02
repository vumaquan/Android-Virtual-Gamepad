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
 * Dual-Screen Handheld Controller Wing (LEFT or RIGHT).
 * Two independent overlay windows sit on the left & right sides of the bottom half, leaving
 * a 100% transparent, natively touch-through secondary display window in the center (for
 * Eden Duo, 3DS Citra/Azahar, DS MelonDS/DraStic, Wii U Cemu, or a companion map/wiki app!).
 *
 * Layout mirrors the dual-screen handheld design:
 *  - LEFT Wing:  [LT(ZL) | L1(L) | PAUSE(-)], [MENU], [Left RGB Analog], [L3 | 8-way D-Pad]
 *  - RIGHT Wing: [START(+) | R1(R) | RT(ZR)],         [ABXY Diamond],    [Right RGB Analog | R3]
 *
 * Uses the same static Bitmap caching + zero-allocation onDraw() + 0% idle GPU engine.
 */
class DualScreenWingView(
    context: Context,
    private val side: WingSide
) : View(context) {

    enum class WingSide { LEFT, RIGHT }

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

    // Geometry
    private val centerOuterTop = PointF()   // LT (Left) or RT (Right)
    private val centerMidTop = PointF()     // L1 (Left) or R1 (Right)
    private val centerInnerTop = PointF()   // PAUSE (Left) or START (Right)
    private var radiusTopMain = 0f
    private var radiusTopSmall = 0f

    private val centerMenu = PointF()       // Left wing compact Menu button (long-press = Quick Menu)
    private var radiusMenu = 0f
    private val rectMenuArc = RectF()

    private val centerStick = PointF()      // Left Stick (middle) or Right Stick (bottom-inner)
    private var radiusStickRing = 0f
    private var radiusStickCap = 0f
    private var maxStickTravel = 0f

    private val centerDpad = PointF()       // Left wing bottom-inner
    private var radiusDpadWell = 0f
    private var dpadArmLen = 0f
    private var dpadArmHalfW = 0f
    private var dpadCornerR = 0f
    private val dpadPath = Path()
    private val rectDpadUp = RectF()
    private val rectDpadDown = RectF()
    private val rectDpadLeft = RectF()
    private val rectDpadRight = RectF()

    private val centerAbxy = PointF()       // Right wing middle
    private var radiusAbxyWell = 0f
    private var radiusFaceBtn = 0f
    private val faceCenters = mutableMapOf<GamepadButton, PointF>()

    private val centerThumbClick = PointF() // L3 (Left bottom-outer) or R3 (Right bottom-outer)
    private var radiusThumbClick = 0f

    // Cached static bitmap & reusable shaders
    private var staticWingBitmap: Bitmap? = null
    private var stickCapShaderNormal: RadialGradient? = null
    private var stickCapShaderPressed: RadialGradient? = null
    private val stickCapMatrix = Matrix()
    private var rgbShader: SweepGradient? = null
    private val rgbMatrix = Matrix()
    private var rgbAngleDeg = 0f

    // Live interactive state
    private val pressedButtons = mutableSetOf<GamepadButton>()
    private val stickVec = PointF(0f, 0f)
    private var stickPointerId = MotionEvent.INVALID_POINTER_ID
    private var lastStickTapMs = 0L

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
        data object Stick : PointerTarget()
    }

    private val pointerTargets = mutableMapOf<Int, PointerTarget>()
    private val dpadActiveByPointer = mutableMapOf<Int, Set<GamepadButton>>()
    private val abxyActiveByPointer = mutableMapOf<Int, Set<GamepadButton>>()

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

    private val animTickRunnable = object : Runnable {
        override fun run() {
            if (!isAttachedToWindow) return
            val needsRgbAnim = config.animateRgb && config.rgbTheme == RgbTheme.RAINBOW
            val needsMenuArc = menuDownTimeMs > 0L && !menuLongPressFired
            if (!needsRgbAnim && !needsMenuArc) return

            if (needsRgbAnim) rgbAngleDeg = (rgbAngleDeg + 3.6f) % 360f
            invalidate()
            postDelayed(this, if (needsMenuArc) 32L else 42L)
        }
    }

    init {
        isFocusable = false
        isFocusableInTouchMode = false
    }

    fun applyConfig(newConfig: ControllerConfig) {
        val visualChanged = config.rgbTheme != newConfig.rgbTheme ||
            config.animateRgb != newConfig.animateRgb ||
            config.abxyLayout != newConfig.abxyLayout
        config = newConfig
        if (visualChanged) {
            rebuildFacePositions()
            rebuildRgbShader()
            rebuildStaticWingBitmap()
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
        staticWingBitmap?.recycle()
        staticWingBitmap = null
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return

        val wf = w.toFloat()
        val hf = h.toFloat()

        // Top row circular controls matching the screenshot: [ZL | L | -] on Left, [+ | R | ZR] on Right
        val topY = hf * 0.095f
        radiusTopMain = min(wf * 0.132f, hf * 0.068f).coerceAtLeast(18f)
        radiusTopSmall = min(wf * 0.105f, hf * 0.055f).coerceAtLeast(16f)

        if (side == WingSide.LEFT) {
            centerOuterTop.set(wf * 0.175f, topY) // LT / ZL
            centerMidTop.set(wf * 0.485f, topY)   // L1 / L
            centerInnerTop.set(wf * 0.805f, topY) // PAUSE / -

            // Compact MENU button below PAUSE (long-press 0.5s opens Quick Menu)
            radiusMenu = min(wf * 0.078f, hf * 0.040f).coerceAtLeast(14f)
            centerMenu.set(wf * 0.805f, topY + radiusTopSmall + radiusMenu * 1.55f)
            rectMenuArc.set(
                centerMenu.x - radiusMenu * 1.18f,
                centerMenu.y - radiusMenu * 1.18f,
                centerMenu.x + radiusMenu * 1.18f,
                centerMenu.y + radiusMenu * 1.18f
            )

            // Middle: Left Analog Stick
            radiusStickRing = min(wf * 0.295f, hf * 0.145f).coerceAtLeast(32f)
            centerStick.set(wf * 0.47f, hf * 0.44f)

            // Bottom: L3 (outer-left) + D-Pad (inner-right)
            radiusThumbClick = min(wf * 0.105f, hf * 0.052f).coerceAtLeast(16f)
            val botY = (hf * 0.80f).coerceAtMost(hf - min(wf * 0.295f, hf * 0.148f) - hf * 0.045f)
            centerThumbClick.set(wf * 0.165f, botY)

            radiusDpadWell = min(wf * 0.295f, hf * 0.148f).coerceAtLeast(34f)
            centerDpad.set(wf * 0.64f, botY)
            rebuildDpadGeometry()
        } else {
            centerInnerTop.set(wf * 0.195f, topY) // START / +
            centerMidTop.set(wf * 0.515f, topY)   // R1 / R
            centerOuterTop.set(wf * 0.825f, topY) // RT / ZR

            // Compact MENU mirror button below START so user can open Quick Menu with either thumb!
            radiusMenu = min(wf * 0.078f, hf * 0.040f).coerceAtLeast(14f)
            centerMenu.set(wf * 0.195f, topY + radiusTopSmall + radiusMenu * 1.55f)
            rectMenuArc.set(
                centerMenu.x - radiusMenu * 1.18f,
                centerMenu.y - radiusMenu * 1.18f,
                centerMenu.x + radiusMenu * 1.18f,
                centerMenu.y + radiusMenu * 1.18f
            )

            // Middle: ABXY Diamond Cluster
            radiusAbxyWell = min(wf * 0.355f, hf * 0.172f).coerceAtLeast(42f)
            radiusFaceBtn = radiusAbxyWell * 0.30f
            centerAbxy.set(wf * 0.52f, hf * 0.44f)
            rebuildFacePositions()

            // Bottom: Right Analog Stick (inner-left) + R3 (outer-right)
            radiusStickRing = min(wf * 0.285f, hf * 0.142f).coerceAtLeast(32f)
            radiusThumbClick = min(wf * 0.105f, hf * 0.052f).coerceAtLeast(16f)
            val botY = (hf * 0.80f).coerceAtMost(hf - radiusStickRing * 1.15f - hf * 0.045f)
            centerStick.set(wf * 0.38f, botY)
            centerThumbClick.set(wf * 0.84f, botY)
        }

        radiusStickCap = radiusStickRing * 0.63f
        maxStickTravel = radiusStickRing * 0.55f

        stickCapShaderNormal = RadialGradient(
            -radiusStickCap * 0.2f, -radiusStickCap * 0.2f, radiusStickCap * 1.2f,
            COL_STICK_CAP_TOP, COL_STICK_CAP_BOT, Shader.TileMode.CLAMP
        )
        stickCapShaderPressed = RadialGradient(
            -radiusStickCap * 0.2f, -radiusStickCap * 0.2f, radiusStickCap * 1.2f,
            COL_STICK_CAP_PRESSED, COL_STICK_CAP_BOT, Shader.TileMode.CLAMP
        )

        rebuildRgbShader()
        rebuildStaticWingBitmap()
    }

    private fun rebuildDpadGeometry() {
        dpadArmLen = radiusDpadWell * 0.82f
        dpadArmHalfW = radiusDpadWell * 0.28f
        dpadCornerR = dpadArmHalfW * 0.30f

        dpadPath.reset()
        dpadPath.addRoundRect(
            RectF(centerDpad.x - dpadArmHalfW, centerDpad.y - dpadArmLen, centerDpad.x + dpadArmHalfW, centerDpad.y + dpadArmLen),
            dpadCornerR, dpadCornerR, Path.Direction.CW
        )
        dpadPath.addRoundRect(
            RectF(centerDpad.x - dpadArmLen, centerDpad.y - dpadArmHalfW, centerDpad.x + dpadArmLen, centerDpad.y + dpadArmHalfW),
            dpadCornerR, dpadCornerR, Path.Direction.CW
        )

        rectDpadUp.set(centerDpad.x - dpadArmHalfW * 0.85f, centerDpad.y - dpadArmLen + 2f, centerDpad.x + dpadArmHalfW * 0.85f, centerDpad.y - dpadArmHalfW * 0.7f)
        rectDpadDown.set(centerDpad.x - dpadArmHalfW * 0.85f, centerDpad.y + dpadArmHalfW * 0.7f, centerDpad.x + dpadArmHalfW * 0.85f, centerDpad.y + dpadArmLen - 2f)
        rectDpadLeft.set(centerDpad.x - dpadArmLen + 2f, centerDpad.y - dpadArmHalfW * 0.85f, centerDpad.x - dpadArmHalfW * 0.7f, centerDpad.y + dpadArmHalfW * 0.85f)
        rectDpadRight.set(centerDpad.x + dpadArmHalfW * 0.7f, centerDpad.y - dpadArmHalfW * 0.85f, centerDpad.x + dpadArmLen - 2f, centerDpad.y + dpadArmHalfW * 0.85f)
    }

    private fun rebuildFacePositions() {
        if (side != WingSide.RIGHT) return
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

    private fun rebuildRgbShader() {
        if (radiusStickRing <= 0f) return
        val colors = when (config.rgbTheme) {
            RgbTheme.RAINBOW -> RAINBOW_COLORS
            RgbTheme.CYBER_CYAN -> CYAN_COLORS
            RgbTheme.NEON_VIOLET -> VIOLET_COLORS
            RgbTheme.FIRE_AMBER -> FIRE_COLORS
            RgbTheme.STEALTH -> STEALTH_COLORS
        }
        rgbShader = SweepGradient(centerStick.x, centerStick.y, colors, null)
    }

    private fun rebuildStaticWingBitmap() {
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

        // Matte obsidian wing deck
        paintFill.shader = LinearGradient(
            0f, 0f, 0f, hf,
            intArrayOf(COL_BG_TOP, COL_BG_MID, COL_BG_BOT),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
        c.drawRect(0f, 0f, wf, hf, paintFill)
        paintFill.shader = null

        // Sleek bezel border along top & inner edge framing the center secondary screen
        paintFill.color = COL_BEZEL
        c.drawRect(0f, 0f, wf, 3f, paintFill)
        val innerEdgeX = if (side == WingSide.LEFT) wf - 2.5f else 0f
        paintFill.color = COL_INNER_EDGE
        c.drawRect(innerEdgeX, 0f, innerEdgeX + 2.5f, hf, paintFill)

        // Top row circular buttons
        if (side == WingSide.LEFT) {
            drawCircleButton(c, centerOuterTop, radiusTopMain, "ZL", pressed = false, accent = COL_CYAN)
            drawCircleButton(c, centerMidTop, radiusTopMain, "L", pressed = false, accent = COL_VIOLET)
            drawCircleButton(c, centerInnerTop, radiusTopSmall, "−", pressed = false, accent = COL_BLUE_LED)
            drawMenuButton(c, pressed = false, drawArc = false)
            drawStickSocketStatic(c)
            drawCircleButton(c, centerThumbClick, radiusThumbClick, "L3", pressed = false, accent = COL_AMBER)
            drawDpadBase(c)
        } else {
            drawCircleButton(c, centerInnerTop, radiusTopSmall, "+", pressed = false, accent = COL_BLUE_LED)
            drawCircleButton(c, centerMidTop, radiusTopMain, "R", pressed = false, accent = COL_VIOLET)
            drawCircleButton(c, centerOuterTop, radiusTopMain, "ZR", pressed = false, accent = COL_CYAN)
            drawMenuButton(c, pressed = false, drawArc = false)

            // ABXY recessed circular well
            paintFill.color = COL_WELL
            c.drawCircle(centerAbxy.x, centerAbxy.y, radiusAbxyWell, paintFill)
            paintStroke.color = COL_WELL_BORDER
            paintStroke.strokeWidth = 2f
            c.drawCircle(centerAbxy.x, centerAbxy.y, radiusAbxyWell, paintStroke)
            for ((btn, pos) in faceCenters) {
                drawFaceButton(c, btn, pos, pressed = false)
            }

            drawStickSocketStatic(c)
            drawCircleButton(c, centerThumbClick, radiusThumbClick, "R3", pressed = false, accent = COL_AMBER)
        }

        staticWingBitmap = bmp
    }

    private fun drawStickSocketStatic(canvas: Canvas) {
        val ringR = radiusStickRing
        paintFill.color = COL_STICK_WELL
        canvas.drawCircle(centerStick.x, centerStick.y, ringR * 1.12f, paintFill)

        val shader = rgbShader
        if (!config.animateRgb && shader != null) {
            rgbMatrix.reset()
            rgbMatrix.setRotate(rgbAngleDeg, centerStick.x, centerStick.y)
            shader.setLocalMatrix(rgbMatrix)

            paintGlow.shader = shader
            paintGlow.strokeWidth = ringR * 0.16f
            paintGlow.alpha = 90
            canvas.drawCircle(centerStick.x, centerStick.y, ringR * 0.94f, paintGlow)

            paintStroke.shader = shader
            paintStroke.strokeWidth = ringR * 0.09f
            paintStroke.alpha = 255
            canvas.drawCircle(centerStick.x, centerStick.y, ringR * 0.94f, paintStroke)

            paintGlow.shader = null
            paintGlow.alpha = 255
            paintStroke.shader = null
        }

        paintFill.color = COL_STICK_SOCKET
        canvas.drawCircle(centerStick.x, centerStick.y, ringR * 0.85f, paintFill)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bmp = staticWingBitmap
        if (bmp != null && !bmp.isRecycled) {
            canvas.drawBitmap(bmp, 0f, 0f, null)
        }

        if (pressedButtons.isNotEmpty()) {
            if (pressedButtons.contains(GamepadButton.MENU)) {
                drawMenuButton(canvas, pressed = true, drawArc = true)
            }

            if (side == WingSide.LEFT) {
                if (pressedButtons.contains(GamepadButton.LT)) drawCircleButton(canvas, centerOuterTop, radiusTopMain, "ZL", true, COL_CYAN)
                if (pressedButtons.contains(GamepadButton.L1)) drawCircleButton(canvas, centerMidTop, radiusTopMain, "L", true, COL_VIOLET)
                if (pressedButtons.contains(GamepadButton.PAUSE)) drawCircleButton(canvas, centerInnerTop, radiusTopSmall, "−", true, COL_BLUE_LED)
                if (pressedButtons.contains(GamepadButton.L3)) drawCircleButton(canvas, centerThumbClick, radiusThumbClick, "L3", true, COL_AMBER)

                val u = pressedButtons.contains(GamepadButton.DPAD_UP)
                val d = pressedButtons.contains(GamepadButton.DPAD_DOWN)
                val l = pressedButtons.contains(GamepadButton.DPAD_LEFT)
                val r = pressedButtons.contains(GamepadButton.DPAD_RIGHT)
                if (u || d || l || r) drawDpadHighlights(canvas, u, d, l, r)
            } else {
                if (pressedButtons.contains(GamepadButton.START)) drawCircleButton(canvas, centerInnerTop, radiusTopSmall, "+", true, COL_BLUE_LED)
                if (pressedButtons.contains(GamepadButton.R1)) drawCircleButton(canvas, centerMidTop, radiusTopMain, "R", true, COL_VIOLET)
                if (pressedButtons.contains(GamepadButton.RT)) drawCircleButton(canvas, centerOuterTop, radiusTopMain, "ZR", true, COL_CYAN)
                if (pressedButtons.contains(GamepadButton.R3)) drawCircleButton(canvas, centerThumbClick, radiusThumbClick, "R3", true, COL_AMBER)

                for ((btn, pos) in faceCenters) {
                    if (pressedButtons.contains(btn)) drawFaceButton(canvas, btn, pos, pressed = true)
                }
            }
        }

        drawStickDynamic(canvas)
    }

    private fun drawCircleButton(canvas: Canvas, center: PointF, r: Float, label: String, pressed: Boolean, accent: Int) {
        paintFill.color = COL_WELL
        canvas.drawCircle(center.x, center.y, r * 1.12f, paintFill)

        if (pressed) {
            paintGlow.color = (accent and 0x00FFFFFF) or 0x96000000.toInt()
            paintGlow.strokeWidth = 5f
            canvas.drawCircle(center.x, center.y, r * 1.04f, paintGlow)
        }

        paintFill.color = if (pressed) COL_BTN_PRESSED else COL_BTN_NORMAL
        canvas.drawCircle(center.x, center.y, r, paintFill)

        paintStroke.color = if (pressed) accent else COL_BTN_BORDER
        paintStroke.strokeWidth = if (pressed) 2.8f else 2f
        canvas.drawCircle(center.x, center.y, r, paintStroke)

        paintText.color = if (pressed) accent else COL_TEXT_LIGHT
        paintText.textSize = r * 0.72f
        val ty = center.y - (paintText.descent() + paintText.ascent()) * 0.5f
        canvas.drawText(label, center.x, ty, paintText)
    }

    private fun drawMenuButton(canvas: Canvas, pressed: Boolean, drawArc: Boolean) {
        val r = radiusMenu
        paintFill.color = if (pressed) COL_BTN_PRESSED else COL_BTN_MENU
        canvas.drawCircle(centerMenu.x, centerMenu.y, r, paintFill)

        paintStroke.color = if (pressed) COL_CYAN else COL_BTN_BORDER
        paintStroke.strokeWidth = 1.8f
        canvas.drawCircle(centerMenu.x, centerMenu.y, r, paintStroke)

        val barW = r * 0.72f
        val barGap = r * 0.28f
        paintStroke.color = if (pressed) COL_CYAN else COL_TEXT_MUTED
        paintStroke.strokeWidth = 2f
        paintStroke.strokeCap = Paint.Cap.ROUND
        canvas.drawLine(centerMenu.x - barW * 0.5f, centerMenu.y - barGap, centerMenu.x + barW * 0.5f, centerMenu.y - barGap, paintStroke)
        canvas.drawLine(centerMenu.x - barW * 0.5f, centerMenu.y, centerMenu.x + barW * 0.5f, centerMenu.y, paintStroke)
        canvas.drawLine(centerMenu.x - barW * 0.5f, centerMenu.y + barGap, centerMenu.x + barW * 0.5f, centerMenu.y + barGap, paintStroke)

        if (drawArc && menuDownTimeMs > 0L && !menuLongPressFired) {
            val elapsed = (System.currentTimeMillis() - menuDownTimeMs).coerceIn(0L, 450L)
            paintStroke.color = COL_CYAN
            paintStroke.strokeWidth = 3.6f
            canvas.drawArc(rectMenuArc, -90f, 360f * (elapsed / 450f), false, paintStroke)
        }
    }

    private fun drawDpadBase(canvas: Canvas) {
        paintFill.color = COL_WELL
        canvas.drawCircle(centerDpad.x, centerDpad.y, radiusDpadWell, paintFill)
        paintStroke.color = COL_WELL_BORDER
        paintStroke.strokeWidth = 2f
        canvas.drawCircle(centerDpad.x, centerDpad.y, radiusDpadWell, paintStroke)

        paintFill.color = COL_DPAD_BODY
        canvas.drawPath(dpadPath, paintFill)
        paintStroke.color = COL_BTN_BORDER
        paintStroke.strokeWidth = 2f
        canvas.drawPath(dpadPath, paintStroke)

        paintFill.color = COL_DPAD_CENTER
        canvas.drawCircle(centerDpad.x, centerDpad.y, dpadArmHalfW * 0.68f, paintFill)
    }

    private fun drawDpadHighlights(canvas: Canvas, u: Boolean, d: Boolean, l: Boolean, r: Boolean) {
        paintFill.color = COL_DPAD_ACTIVE
        if (u) canvas.drawRoundRect(rectDpadUp, dpadCornerR, dpadCornerR, paintFill)
        if (d) canvas.drawRoundRect(rectDpadDown, dpadCornerR, dpadCornerR, paintFill)
        if (l) canvas.drawRoundRect(rectDpadLeft, dpadCornerR, dpadCornerR, paintFill)
        if (r) canvas.drawRoundRect(rectDpadRight, dpadCornerR, dpadCornerR, paintFill)
    }

    private fun drawFaceButton(canvas: Canvas, btn: GamepadButton, pos: PointF, pressed: Boolean) {
        val letterColor = when (btn) {
            GamepadButton.A -> COL_BTN_A
            GamepadButton.B -> COL_BTN_B
            GamepadButton.X -> COL_BTN_X
            GamepadButton.Y -> COL_BTN_Y
            else -> Color.WHITE
        }
        if (pressed) {
            paintGlow.color = (letterColor and 0x00FFFFFF) or 0xA0000000.toInt()
            paintGlow.strokeWidth = 5f
            canvas.drawCircle(pos.x, pos.y, radiusFaceBtn * 1.06f, paintGlow)
        }
        paintFill.color = if (pressed) COL_BTN_PRESSED else COL_BTN_FACE
        canvas.drawCircle(pos.x, pos.y, radiusFaceBtn, paintFill)

        paintStroke.color = if (pressed) letterColor else COL_BTN_BORDER
        paintStroke.strokeWidth = if (pressed) 2.6f else 1.8f
        canvas.drawCircle(pos.x, pos.y, radiusFaceBtn, paintStroke)

        paintText.color = if (pressed) Color.WHITE else letterColor
        paintText.textSize = radiusFaceBtn * 0.96f
        val ty = pos.y - (paintText.descent() + paintText.ascent()) * 0.5f
        canvas.drawText(btn.displayLabel, pos.x, ty, paintText)
    }

    private fun drawStickDynamic(canvas: Canvas) {
        val ringR = radiusStickRing
        val isActive = stickPointerId != MotionEvent.INVALID_POINTER_ID
        val isThumbPressed = pressedButtons.contains(if (side == WingSide.LEFT) GamepadButton.L3 else GamepadButton.R3)

        val shader = rgbShader
        if ((config.animateRgb || isActive) && shader != null) {
            rgbMatrix.reset()
            rgbMatrix.setRotate(rgbAngleDeg, centerStick.x, centerStick.y)
            shader.setLocalMatrix(rgbMatrix)

            paintGlow.shader = shader
            paintGlow.strokeWidth = if (isActive) ringR * 0.22f else ringR * 0.16f
            paintGlow.alpha = if (isActive) 140 else 90
            canvas.drawCircle(centerStick.x, centerStick.y, ringR * 0.94f, paintGlow)

            paintStroke.shader = shader
            paintStroke.strokeWidth = if (isActive) ringR * 0.11f else ringR * 0.09f
            paintStroke.alpha = 255
            canvas.drawCircle(centerStick.x, centerStick.y, ringR * 0.94f, paintStroke)

            paintGlow.shader = null
            paintGlow.alpha = 255
            paintStroke.shader = null

            paintFill.color = COL_STICK_SOCKET
            canvas.drawCircle(centerStick.x, centerStick.y, ringR * 0.85f, paintFill)
        }

        val capX = centerStick.x + stickVec.x * maxStickTravel
        val capY = centerStick.y + stickVec.y * maxStickTravel

        paintFill.color = COL_CAP_SHADOW
        canvas.drawCircle(capX, capY + 3f, radiusStickCap * 1.04f, paintFill)

        val capShader = if (isThumbPressed) stickCapShaderPressed else stickCapShaderNormal
        if (capShader != null) {
            stickCapMatrix.setTranslate(capX, capY)
            capShader.setLocalMatrix(stickCapMatrix)
            paintFill.shader = capShader
            canvas.drawCircle(capX, capY, radiusStickCap, paintFill)
            paintFill.shader = null
        }

        paintStroke.color = if (isActive || isThumbPressed) COL_SKY else COL_BTN_BORDER
        paintStroke.strokeWidth = 2f
        canvas.drawCircle(capX, capY, radiusStickCap * 0.72f, paintStroke)

        val label = if (side == WingSide.LEFT) "L" else "R"
        paintSmallText.color = if (isActive) COL_CAP_LABEL_ON else COL_CAP_LABEL_OFF
        paintSmallText.textSize = radiusStickCap * 0.36f
        val ty = capY - (paintSmallText.descent() + paintSmallText.ascent()) * 0.5f
        canvas.drawText(if (isThumbPressed) "${label}3" else label, capX, ty, paintSmallText)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        val idx = event.actionIndex

        when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                assignPointer(event.getPointerId(idx), event.getX(idx), event.getY(idx))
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
        // Top row buttons
        val outerBtn = if (side == WingSide.LEFT) GamepadButton.LT else GamepadButton.RT
        val midBtn = if (side == WingSide.LEFT) GamepadButton.L1 else GamepadButton.R1
        val innerBtn = if (side == WingSide.LEFT) GamepadButton.PAUSE else GamepadButton.START
        val thumbBtn = if (side == WingSide.LEFT) GamepadButton.L3 else GamepadButton.R3

        when {
            dist(x, y, centerOuterTop.x, centerOuterTop.y) <= radiusTopMain * 1.35f -> {
                pointerTargets[pointerId] = PointerTarget.SingleButton(outerBtn)
                setButtonPressed(outerBtn, true)
                return
            }
            dist(x, y, centerMidTop.x, centerMidTop.y) <= radiusTopMain * 1.35f -> {
                pointerTargets[pointerId] = PointerTarget.SingleButton(midBtn)
                setButtonPressed(midBtn, true)
                return
            }
            dist(x, y, centerInnerTop.x, centerInnerTop.y) <= radiusTopSmall * 1.45f -> {
                pointerTargets[pointerId] = PointerTarget.SingleButton(innerBtn)
                setButtonPressed(innerBtn, true)
                return
            }
            dist(x, y, centerMenu.x, centerMenu.y) <= radiusMenu * 1.75f -> {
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
            dist(x, y, centerThumbClick.x, centerThumbClick.y) <= radiusThumbClick * 1.45f -> {
                pointerTargets[pointerId] = PointerTarget.SingleButton(thumbBtn)
                setButtonPressed(thumbBtn, true)
                return
            }
        }

        // Analog Stick
        if (stickPointerId == MotionEvent.INVALID_POINTER_ID &&
            dist(x, y, centerStick.x, centerStick.y) <= radiusStickRing * 1.32f
        ) {
            stickPointerId = pointerId
            pointerTargets[pointerId] = PointerTarget.Stick
            val now = System.currentTimeMillis()
            if (now - lastStickTapMs in 40L..260L) {
                setButtonPressed(thumbBtn, true)
            }
            lastStickTapMs = now
            updateStickFromTouch(x, y)
            return
        }

        // D-Pad (Left wing) or ABXY (Right wing)
        if (side == WingSide.LEFT && dist(x, y, centerDpad.x, centerDpad.y) <= radiusDpadWell * 1.28f) {
            pointerTargets[pointerId] = PointerTarget.Dpad
            updateDpadPointer(pointerId, x, y)
        } else if (side == WingSide.RIGHT && dist(x, y, centerAbxy.x, centerAbxy.y) <= radiusAbxyWell * 1.28f) {
            pointerTargets[pointerId] = PointerTarget.AbxyCluster
            updateAbxyPointer(pointerId, x, y)
        }
    }

    private fun updatePointerMove(pointerId: Int, x: Float, y: Float) {
        when (pointerTargets[pointerId]) {
            PointerTarget.Stick -> updateStickFromTouch(x, y)
            PointerTarget.Dpad -> updateDpadPointer(pointerId, x, y)
            PointerTarget.AbxyCluster -> updateAbxyPointer(pointerId, x, y)
            else -> Unit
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
            PointerTarget.Stick -> {
                stickPointerId = MotionEvent.INVALID_POINTER_ID
                stickVec.set(0f, 0f)
                val stickId = if (side == WingSide.LEFT) StickId.LEFT else StickId.RIGHT
                val thumbBtn = if (side == WingSide.LEFT) GamepadButton.L3 else GamepadButton.R3
                setButtonPressed(thumbBtn, false)
                ControllerInputRouter.onStickChanged(stickId, 0f, 0f, active = false, dispatchToSystem = dispatchToSystem)
            }
            null -> Unit
        }
    }

    private fun clearAllPointers() {
        pointerTargets.keys.toList().forEach { releasePointer(it) }
        pointerTargets.clear()
        dpadActiveByPointer.clear()
        abxyActiveByPointer.clear()
    }

    private fun updateStickFromTouch(x: Float, y: Float) {
        val dx = x - centerStick.x
        val dy = y - centerStick.y
        val distance = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        val clamped = min(distance, maxStickTravel)
        val angle = atan2(dy.toDouble(), dx.toDouble())
        val normX = if (maxStickTravel > 0f) (cos(angle) * clamped / maxStickTravel).toFloat() else 0f
        val normY = if (maxStickTravel > 0f) (sin(angle) * clamped / maxStickTravel).toFloat() else 0f
        stickVec.set(normX, normY)
        val stickId = if (side == WingSide.LEFT) StickId.LEFT else StickId.RIGHT
        ControllerInputRouter.onStickChanged(stickId, normX, normY, active = true, dispatchToSystem = dispatchToSystem)
    }

    private fun updateDpadPointer(pointerId: Int, x: Float, y: Float) {
        val dx = x - centerDpad.x
        val dy = y - centerDpad.y
        val distance = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        val deadCenter = radiusDpadWell * 0.17f

        val next = mutableSetOf<GamepadButton>()
        if (distance >= deadCenter) {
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
            if (dist(x, y, center.x, center.y) <= hitThreshold) next.add(btn)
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
        runCatching { vib.vibrate(VibrationEffect.createOneShot(dur, amp)) }
    }

    private fun dist(x1: Float, y1: Float, x2: Float, y2: Float): Float {
        return hypot((x1 - x2).toDouble(), (y1 - y2).toDouble()).toFloat()
    }

    companion object {
        private const val COL_BG_TOP = 0xFF0D0F15.toInt()
        private const val COL_BG_MID = 0xFF07080B.toInt()
        private const val COL_BG_BOT = 0xFF0C0E14.toInt()
        private const val COL_BEZEL = 0xFF1B202E.toInt()
        private const val COL_INNER_EDGE = 0x5500E5FF
        private const val COL_CYAN = 0xFF00E5FF.toInt()
        private const val COL_VIOLET = 0xFFA78BFA.toInt()
        private const val COL_AMBER = 0xFFF59E0B.toInt()
        private const val COL_BLUE_LED = 0xFF3B82F6.toInt()
        private const val COL_SKY = 0xFF38BDF8.toInt()
        private const val COL_BTN_PRESSED = 0xFF232B3D.toInt()
        private const val COL_BTN_NORMAL = 0xFF141720.toInt()
        private const val COL_BTN_MENU = 0xFF161922.toInt()
        private const val COL_BTN_FACE = 0xFF161923.toInt()
        private const val COL_BTN_BORDER = 0xFF2B3142.toInt()
        private const val COL_TEXT_LIGHT = 0xFFCBD5E1.toInt()
        private const val COL_TEXT_MUTED = 0xFF94A3B8.toInt()
        private const val COL_WELL = 0xFF050608.toInt()
        private const val COL_WELL_BORDER = 0xFF1D2230.toInt()
        private const val COL_STICK_WELL = 0xFF040507.toInt()
        private const val COL_STICK_SOCKET = 0xFF0A0C12.toInt()
        private const val COL_DPAD_BODY = 0xFF171A23.toInt()
        private const val COL_DPAD_CENTER = 0xFF0F1118.toInt()
        private const val COL_DPAD_ACTIVE = 0xAA00E5FF.toInt()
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
            0xFFFF2CF7.toInt(), 0xFF00E5FF.toInt(), 0xFF00FF9D.toInt(),
            0xFFFFD600.toInt(), 0xFFFF3D71.toInt(), 0xFFFF2CF7.toInt()
        )
        private val CYAN_COLORS = intArrayOf(0xFF00E5FF.toInt(), 0xFF2979FF.toInt(), 0xFF18FFFF.toInt(), 0xFF00E5FF.toInt())
        private val VIOLET_COLORS = intArrayOf(0xFFE040FB.toInt(), 0xFF7C4DFF.toInt(), 0xFFFF4081.toInt(), 0xFFE040FB.toInt())
        private val FIRE_COLORS = intArrayOf(0xFFFF9100.toInt(), 0xFFFF3D00.toInt(), 0xFFFFD740.toInt(), 0xFFFF9100.toInt())
        private val STEALTH_COLORS = intArrayOf(0xFF374151.toInt(), 0xFF6B7280.toInt(), 0xFF374151.toInt())
    }
}
