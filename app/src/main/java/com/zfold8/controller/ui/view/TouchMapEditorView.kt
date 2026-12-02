package com.zfold8.controller.ui.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import com.zfold8.controller.model.TouchMappingProfile
import kotlin.math.hypot
import kotlin.math.min

/**
 * Full-Screen interactive drag-and-drop Touch Mapping Editor.
 * - Spans the ENTIRE Z Fold 8 screen (both top half and bottom half) so you can align touch
 *   targets onto Eden, Peanut Native, or any mobile game's virtual buttons anywhere on screen!
 * - Underlying controller automatically turns semi-transparent (20%) while editing, with a 1-tap
 *   button on this toolbar ("Mờ: 20% / 0% / 45%") so buttons directly underneath are crystal clear!
 */
class TouchMapEditorView(
    context: Context,
    initialProfile: TouchMappingProfile,
    private val splitLineY: Int,
    private val blockedOverlayRects: List<Rect>,
    private val onControllerEditAlphaChanged: (Float) -> Unit,
    private val onSave: (TouchMappingProfile) -> Unit,
    private val onReset: () -> TouchMappingProfile,
    private val onClose: () -> Unit
) : FrameLayout(context) {

    private var profile: TouchMappingProfile = initialProfile
    private val editableTargets = initialProfile.targets.toMutableList()
    private var lastSelectedStickIdx = -1
    private var toolbarPositionState = 0 // 0 = Middle (above split line), 1 = Top (below status bar), 2 = Bottom

    private val alphaSteps = floatArrayOf(0.20f, 0.0f, 0.45f)
    private var alphaStepIdx = 0

    private val canvasView: EditorCanvasView
    private val toolbarWrapper: HorizontalScrollView
    private lateinit var alphaBtn: TextView

    init {
        setBackgroundColor(Color.argb(38, 6, 10, 18))

        canvasView = EditorCanvasView(context)
        addView(canvasView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = false
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                setColor(0xF20D1322.toInt())
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), 0xFF00E5FF.toInt())
            }
        }

        bar.addView(makeChipButton("↕", "#334155") {
            toolbarPositionState = (toolbarPositionState + 1) % 3
            applyToolbarPosition()
        })

        alphaBtn = makeChipButton("Mờ: 20%", "#4F46E5") {
            alphaStepIdx = (alphaStepIdx + 1) % alphaSteps.size
            val nextAlpha = alphaSteps[alphaStepIdx]
            alphaBtn.text = if (nextAlpha <= 0.01f) "Ẩn tay cầm" else "Mờ: ${(nextAlpha * 100).toInt()}%"
            onControllerEditAlphaChanged(nextAlpha)
        }
        bar.addView(alphaBtn)

        bar.addView(makeChipButton("R-", "#475569") { adjustSelectedStickRadius(-0.015f) })
        bar.addView(makeChipButton("R+", "#475569") { adjustSelectedStickRadius(+0.015f) })

        bar.addView(makeChipButton("Mặc định", "#334155") {
            val resetProfile = onReset()
            profile = resetProfile
            editableTargets.clear()
            editableTargets.addAll(resetProfile.targets)
            lastSelectedStickIdx = -1
            canvasView.invalidate()
        })

        bar.addView(makeChipButton("Lưu", "#0284C7") {
            val saved = profile.copy(targets = editableTargets.toList())
            onSave(saved)
            onClose()
        })

        bar.addView(makeChipButton("Đóng", "#B91C1C") {
            onClose()
        })

        toolbarWrapper = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            isClickable = true
            addView(bar)
        }

        addView(toolbarWrapper)
        applyToolbarPosition()
    }

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        v.toFloat(),
        resources.displayMetrics
    ).toInt()

    private fun getSafeStatusBarTopMargin(): Int {
        val resId = resources.getIdentifier("status_bar_height", "dimen", "android")
        val statusBarPx = if (resId > 0) resources.getDimensionPixelSize(resId) else dp(36)
        return statusBarPx + dp(14)
    }

    private fun applyToolbarPosition() {
        val lp = when (toolbarPositionState) {
            0 -> LayoutParams(
                LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply {
                topMargin = (splitLineY - dp(62)).coerceAtLeast(getSafeStatusBarTopMargin())
                leftMargin = dp(8)
                rightMargin = dp(8)
            }
            1 -> LayoutParams(
                LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply {
                topMargin = getSafeStatusBarTopMargin()
                leftMargin = dp(8)
                rightMargin = dp(8)
            }
            else -> LayoutParams(
                LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply {
                bottomMargin = dp(24)
                leftMargin = dp(8)
                rightMargin = dp(8)
            }
        }
        toolbarWrapper.layoutParams = lp
    }

    private fun adjustSelectedStickRadius(delta: Float) {
        val idx = if (lastSelectedStickIdx in editableTargets.indices && editableTargets[lastSelectedStickIdx].isStick) {
            lastSelectedStickIdx
        } else {
            editableTargets.indexOfFirst { it.isStick }
        }
        if (idx < 0) return
        val cur = editableTargets[idx]
        editableTargets[idx] = cur.copy(
            stickRadiusNorm = (cur.stickRadiusNorm + delta).coerceIn(0.05f, 0.25f)
        )
        canvasView.invalidate()
    }

    private fun makeChipButton(label: String, bgHex: String, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = dp(12).toFloat()
            }
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(3)
                marginEnd = dp(3)
            }
            setOnClickListener { onClick() }
        }
    }

    private inner class EditorCanvasView(context: Context) : View(context) {
        private var draggingIndex = -1
        private var downX = 0f
        private var downY = 0f
        private var moved = false

        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val dashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f
            pathEffect = DashPathEffect(floatArrayOf(12f, 10f), 0f)
        }
        private val splitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = 0x6600E5FF
            strokeWidth = 2.5f
            pathEffect = DashPathEffect(floatArrayOf(16f, 12f), 0f)
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
            color = Color.WHITE
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            // Reference dashed horizontal line separating top display half and bottom controller half
            if (splitLineY in 100..(height - 100)) {
                canvas.drawLine(0f, splitLineY.toFloat(), w, splitLineY.toFloat(), splitPaint)
            }

            val minDim = min(w, h)
            val btnRadius = (minDim * 0.036f).coerceIn(28f, 48f)
            var anyBlocked = false

            editableTargets.forEachIndexed { index, target ->
                val cx = target.normX * w
                val cy = target.normY * h
                val isBlocked = target.enabled && blockedOverlayRects.any { it.contains(cx.toInt(), cy.toInt()) }
                if (isBlocked) anyBlocked = true

                val isSelected = index == draggingIndex || (target.isStick && index == lastSelectedStickIdx)
                val activeColor = when {
                    !target.enabled -> 0xFF64748B.toInt()
                    isBlocked -> 0xFFEF4444.toInt()
                    target.isStick -> 0xFFE040FB.toInt()
                    target.id.startsWith("DPAD_") -> 0xFF22C55E.toInt()
                    target.id == "L3" || target.id == "R3" -> 0xFFF59E0B.toInt()
                    else -> 0xFF00E5FF.toInt()
                }

                if (target.isStick) {
                    val stickRange = minDim * target.stickRadiusNorm
                    dashPaint.color = (activeColor and 0x00FFFFFF) or (if (target.enabled) 0xC0000000.toInt() else 0x45000000)
                    canvas.drawCircle(cx, cy, stickRange, dashPaint)
                }

                val r = if (target.isStick) btnRadius * 1.15f else btnRadius
                fillPaint.color = if (isBlocked) 0xCC7F1D1D.toInt() else if (target.enabled) 0xA80F172A.toInt() else 0x480F172A
                canvas.drawCircle(cx, cy, r, fillPaint)

                strokePaint.color = if (isSelected) Color.YELLOW else activeColor
                strokePaint.strokeWidth = if (isSelected) 4.5f else 2.8f
                canvas.drawCircle(cx, cy, r, strokePaint)

                textPaint.alpha = if (target.enabled) 255 else 115
                textPaint.textSize = r * 0.52f
                val ty = cy - (textPaint.descent() + textPaint.ascent()) * 0.5f
                canvas.drawText(if (isBlocked) "⚠${target.label}" else target.label, cx, ty, textPaint)
            }

            if (anyBlocked) {
                fillPaint.color = 0xE67F1D1D.toInt()
                val bannerY = (splitLineY - dp(104)).coerceAtLeast(getSafeStatusBarTopMargin() + dp(56)).toFloat()
                canvas.drawRoundRect(dp(12).toFloat(), bannerY, w - dp(12).toFloat(), bannerY + dp(34).toFloat(), dp(10).toFloat(), dp(10).toFloat(), fillPaint)
                textPaint.alpha = 255
                textPaint.textSize = dp(11).toFloat()
                val ty = bannerY + dp(17).toFloat() - (textPaint.descent() + textPaint.ascent()) * 0.5f
                canvas.drawText("⚠ Nút đỏ nằm dưới tay cầm sẽ bị chặn! Kéo lên nửa trên hoặc bật Skin xuyên chạm 0ms", w * 0.5f, ty, textPaint)
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val w = width.toFloat().coerceAtLeast(1f)
            val h = height.toFloat().coerceAtLeast(1f)
            val hitRadius = (min(w, h) * 0.055f).coerceIn(44f, 80f)

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    moved = false
                    draggingIndex = findClosestTarget(event.x, event.y, w, h, hitRadius)
                    if (draggingIndex >= 0 && editableTargets[draggingIndex].isStick) {
                        lastSelectedStickIdx = draggingIndex
                    }
                    invalidate()
                    return draggingIndex >= 0
                }
                MotionEvent.ACTION_MOVE -> {
                    if (draggingIndex >= 0) {
                        if (hypot((event.x - downX).toDouble(), (event.y - downY).toDouble()) > 12.0) {
                            moved = true
                        }
                        val t = editableTargets[draggingIndex]
                        editableTargets[draggingIndex] = t.copy(
                            normX = (event.x / w).coerceIn(0.02f, 0.98f),
                            normY = (event.y / h).coerceIn(0.02f, 0.98f)
                        )
                        invalidate()
                        return true
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (draggingIndex >= 0 && !moved) {
                        val t = editableTargets[draggingIndex]
                        editableTargets[draggingIndex] = t.copy(enabled = !t.enabled)
                    }
                    draggingIndex = -1
                    invalidate()
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        private fun findClosestTarget(x: Float, y: Float, w: Float, h: Float, maxDist: Float): Int {
            var bestIdx = -1
            var bestDist = maxDist
            editableTargets.forEachIndexed { idx, t ->
                val d = hypot((x - t.normX * w).toDouble(), (y - t.normY * h).toDouble()).toFloat()
                if (d < bestDist) {
                    bestDist = d
                    bestIdx = idx
                }
            }
            return bestIdx
        }
    }
}
