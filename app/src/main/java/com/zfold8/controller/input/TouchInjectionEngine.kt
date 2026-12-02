package com.zfold8.controller.input

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.PointF
import android.os.Handler
import android.os.Looper
import com.zfold8.controller.data.PrefsRepository
import com.zfold8.controller.model.StickId
import com.zfold8.controller.model.TouchTarget
import kotlin.math.abs
import kotlin.math.min

/**
 * High-responsiveness, zero-ADB, zero-Root multi-touch gesture pump via AccessibilityService.
 * Designed specifically for smooth Nintendo Switch emulation (Eden invisible overlay) and mobile games:
 *  - Simultaneous multi-touch (up to 10 fingers: Left Stick + Right Stick + ABXY + Triggers at once!)
 *  - Adaptive frame pacing: 16ms (~60Hz) during active taps/stick movement, 36ms during steady hold
 *  - Quick-tap guarantee: even a <15ms tap is guaranteed to dispatch a clean press+release stroke.
 */
class TouchInjectionEngine(
    private val service: AccessibilityService
) {
    private data class VirtualFinger(
        val id: String,
        var currentX: Float,
        var currentY: Float,
        var targetX: Float,
        var targetY: Float,
        var pressed: Boolean,
        var hasDispatchedDown: Boolean = false,
        var lastStroke: GestureDescription.StrokeDescription? = null
    )

    private val handler = Handler(Looper.getMainLooper())
    private val fingers = linkedMapOf<String, VirtualFinger>()
    private var isDispatching = false

    fun onButtonEvent(buttonId: String, isDown: Boolean) {
        handler.post {
            val target = findTarget(buttonId) ?: return@post
            if (!target.enabled) return@post
            val pt = targetToScreenPoint(target, 0f, 0f)
            // Prevent self-trigger / double-touch feedback loop when target overlaps our own touchable overlay!
            if (isDown && ControllerInputRouter.isInsideOwnTouchableOverlay(pt.x, pt.y)) return@post
            if (isDown) {
                val existing = fingers[buttonId]
                if (existing == null) {
                    fingers[buttonId] = VirtualFinger(
                        id = buttonId,
                        currentX = pt.x,
                        currentY = pt.y,
                        targetX = pt.x,
                        targetY = pt.y,
                        pressed = true
                    )
                } else {
                    existing.targetX = pt.x
                    existing.targetY = pt.y
                    existing.pressed = true
                }
            } else {
                fingers[buttonId]?.pressed = false
            }
            pumpIfIdle()
        }
    }

    fun onStickEvent(stickId: StickId, normDx: Float, normDy: Float, active: Boolean) {
        handler.post {
            val key = if (stickId == StickId.LEFT) "L_STICK" else "R_STICK"
            val target = findTarget(key) ?: return@post
            if (!target.enabled) return@post

            val center = targetToScreenPoint(target, 0f, 0f)
            val dest = targetToScreenPoint(target, normDx, normDy)
            // Prevent self-trigger / double-touch feedback loop when stick target overlaps our own touchable overlay!
            if (active && ControllerInputRouter.isInsideOwnTouchableOverlay(center.x, center.y)) return@post

            if (active) {
                val existing = fingers[key]
                if (existing == null) {
                    // Begin finger touch at stick center so Eden / games lock onto the virtual joystick cleanly
                    fingers[key] = VirtualFinger(
                        id = key,
                        currentX = center.x,
                        currentY = center.y,
                        targetX = dest.x,
                        targetY = dest.y,
                        pressed = true
                    )
                } else {
                    existing.targetX = dest.x
                    existing.targetY = dest.y
                    existing.pressed = true
                }
            } else {
                fingers[key]?.pressed = false
            }
            pumpIfIdle()
        }
    }

    fun cancelAll() {
        handler.post {
            fingers.clear()
            isDispatching = false
        }
    }

    private fun pumpIfIdle() {
        if (isDispatching) return
        if (fingers.isEmpty()) return

        // Use snappy 16ms tick when anything is changing/moving, or low-CPU 36ms when holding steady
        var anyChanging = false
        for (f in fingers.values) {
            if (!f.hasDispatchedDown || !f.pressed ||
                abs(f.targetX - f.currentX) > 0.5f ||
                abs(f.targetY - f.currentY) > 0.5f
            ) {
                anyChanging = true
                break
            }
        }
        val frameMs = if (anyChanging) 16L else 36L

        val builder = GestureDescription.Builder()
        var strokeCount = 0
        val toRemoveAfterRelease = mutableListOf<String>()

        for ((id, finger) in fingers) {
            if (strokeCount >= GestureDescription.getMaxStrokeCount()) break

            val path = Path().apply {
                moveTo(finger.currentX, finger.currentY)
                lineTo(finger.targetX, finger.targetY)
            }

            // Guarantee even a fast tap sends a full down+up frame cleanly
            val willContinue = finger.pressed
            val strokeDuration = if (!finger.hasDispatchedDown && !willContinue) 20L else frameMs

            val stroke: GestureDescription.StrokeDescription = try {
                val prev = finger.lastStroke
                if (prev != null) {
                    prev.continueStroke(path, 0L, strokeDuration, willContinue)
                } else {
                    GestureDescription.StrokeDescription(path, 0L, strokeDuration, willContinue)
                }
            } catch (_: Throwable) {
                GestureDescription.StrokeDescription(path, 0L, strokeDuration, willContinue)
            }

            builder.addStroke(stroke)
            strokeCount++

            finger.currentX = finger.targetX
            finger.currentY = finger.targetY
            finger.hasDispatchedDown = true

            if (willContinue) {
                finger.lastStroke = stroke
            } else {
                finger.lastStroke = null
                toRemoveAfterRelease.add(id)
            }
        }

        toRemoveAfterRelease.forEach { fingers.remove(it) }
        if (strokeCount == 0) return

        isDispatching = true
        val dispatched = try {
            service.dispatchGesture(
                builder.build(),
                object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        isDispatching = false
                        if (fingers.isNotEmpty()) {
                            pumpIfIdle()
                        }
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        fingers.values.forEach { it.lastStroke = null }
                        isDispatching = false
                        if (fingers.isNotEmpty()) {
                            handler.postDelayed({ pumpIfIdle() }, 12L)
                        }
                    }
                },
                handler
            )
        } catch (_: Throwable) {
            false
        }

        if (!dispatched) {
            fingers.values.forEach { it.lastStroke = null }
            isDispatching = false
        }
    }

    private fun findTarget(id: String): TouchTarget? {
        return PrefsRepository.getActiveProfile().targets.firstOrNull { it.id == id }
    }

    private fun targetToScreenPoint(target: TouchTarget, dx: Float, dy: Float): PointF {
        val fullRect = ControllerInputRouter.fullScreenRect.value
        val w = fullRect.width().coerceAtLeast(100)
        val h = fullRect.height().coerceAtLeast(100)

        val baseX = fullRect.left + target.normX * w
        val baseY = fullRect.top + target.normY * h

        if (!target.isStick) {
            return PointF(
                baseX.coerceIn(fullRect.left + 2f, fullRect.right - 2f),
                baseY.coerceIn(fullRect.top + 2f, fullRect.bottom - 2f)
            )
        }

        val radiusPx = min(w, h) * target.stickRadiusNorm
        val x = (baseX + dx * radiusPx).coerceIn(fullRect.left + 4f, fullRect.right - 4f)
        val y = (baseY + dy * radiusPx).coerceIn(fullRect.top + 4f, fullRect.bottom - 4f)
        return PointF(x, y)
    }
}
