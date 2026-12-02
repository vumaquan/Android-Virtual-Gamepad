package com.zfold8.controller.input

import android.graphics.Rect
import android.view.KeyEvent
import com.zfold8.controller.data.PrefsRepository
import com.zfold8.controller.model.ControllerTelemetry
import com.zfold8.controller.model.FoldMetrics
import com.zfold8.controller.model.GamepadButton
import com.zfold8.controller.model.InputBackendMode
import com.zfold8.controller.model.LeftStickImeMapping
import com.zfold8.controller.model.StickId
import com.zfold8.controller.model.StickState
import com.zfold8.controller.model.VirtualDisplayStatus
import com.zfold8.controller.shizuku.ShizukuGamepadManager
import com.zfold8.controller.shizuku.ShizukuHidState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs

/**
 * Zero-allocation gaming fast-path input router.
 * - Telemetry StateFlow & string formatting are ONLY updated when the in-app Tester tab is active.
 * - While gaming in Eden / emulators / mobile games, button & stick dispatches create 0 GC garbage.
 */
object ControllerInputRouter {

    // Bitmask for pressed buttons & raw stick axes (zero allocations while gaming!)
    @Volatile
    private var pressedMask: Int = 0
    @Volatile
    private var curLeftX: Float = 0f
    @Volatile
    private var curLeftY: Float = 0f
    @Volatile
    private var curRightX: Float = 0f
    @Volatile
    private var curRightY: Float = 0f

    @Volatile
    var telemetryEnabled: Boolean = false

    private val _telemetry = MutableStateFlow(ControllerTelemetry())
    val telemetry: StateFlow<ControllerTelemetry> = _telemetry.asStateFlow()

    private val _foldMetrics = MutableStateFlow(FoldMetrics())
    val foldMetrics: StateFlow<FoldMetrics> = _foldMetrics.asStateFlow()

    private val _overlayRunning = MutableStateFlow(false)
    val overlayRunning: StateFlow<Boolean> = _overlayRunning.asStateFlow()

    private val _accessibilityReady = MutableStateFlow(false)
    val accessibilityReady: StateFlow<Boolean> = _accessibilityReady.asStateFlow()

    private val _imeReady = MutableStateFlow(false)
    val imeReady: StateFlow<Boolean> = _imeReady.asStateFlow()

    private val _topHalfRect = MutableStateFlow(Rect(0, 0, 1080, 1080))
    val topHalfRect: StateFlow<Rect> = _topHalfRect.asStateFlow()

    private val _fullScreenRect = MutableStateFlow(Rect(0, 0, 1080, 2160))
    val fullScreenRect: StateFlow<Rect> = _fullScreenRect.asStateFlow()

    private val _virtualDisplayStatus = MutableStateFlow(VirtualDisplayStatus())
    val virtualDisplayStatus: StateFlow<VirtualDisplayStatus> = _virtualDisplayStatus.asStateFlow()

    /** Active touchable overlay rectangles so TouchInjectionEngine NEVER injects into our own overlay! */
    @Volatile
    var touchableOverlayRects: List<Rect> = emptyList()
        private set

    fun updateTouchableOverlayRects(rects: List<Rect>) {
        touchableOverlayRects = rects.map { Rect(it) }
    }

    fun isInsideOwnTouchableOverlay(x: Float, y: Float): Boolean {
        val xi = x.toInt()
        val yi = y.toInt()
        return touchableOverlayRects.any { it.contains(xi, yi) }
    }

    /** Exact bottom split-screen height reported by DockActivity when split Top/Bottom (0 = auto/slider). */
    private val _dockSplitBottomHeightPx = MutableStateFlow(0)
    val dockSplitBottomHeightPx: StateFlow<Int> = _dockSplitBottomHeightPx.asStateFlow()

    @Volatile
    var imeDispatcher: ((keyCode: Int, isDown: Boolean) -> Unit)? = null

    @Volatile
    var touchButtonDispatcher: ((buttonId: String, isDown: Boolean) -> Unit)? = null

    @Volatile
    var touchStickDispatcher: ((stickId: StickId, x: Float, y: Float, active: Boolean) -> Unit)? = null

    // Track 8 digital stick keys with a compact bitmask (0..3 = Left U/D/L/R, 4..7 = Right U/D/L/R)
    private var stickKeyMask: Int = 0

    fun setOverlayRunning(running: Boolean) {
        _overlayRunning.value = running
    }

    fun setAccessibilityReady(ready: Boolean) {
        _accessibilityReady.value = ready
    }

    fun setImeReady(ready: Boolean) {
        _imeReady.value = ready
    }

    fun updateFoldMetrics(metrics: FoldMetrics) {
        if (_foldMetrics.value != metrics) {
            _foldMetrics.value = metrics
        }
    }

    fun updateTopHalfRect(rect: Rect) {
        if (_topHalfRect.value != rect) {
            _topHalfRect.value = Rect(rect)
        }
    }

    fun updateFullScreenRect(rect: Rect) {
        if (_fullScreenRect.value != rect) {
            _fullScreenRect.value = Rect(rect)
        }
    }

    fun updateVirtualDisplayStatus(status: VirtualDisplayStatus) {
        _virtualDisplayStatus.value = status
    }

    fun updateDockSplitBottomHeight(heightPx: Int) {
        val clamped = heightPx.coerceAtLeast(0)
        if (_dockSplitBottomHeightPx.value != clamped) {
            _dockSplitBottomHeightPx.value = clamped
        }
    }

    fun onButtonChanged(button: GamepadButton, pressed: Boolean, dispatchToSystem: Boolean = true) {
        val bit = 1 shl button.ordinal
        val prevMask = pressedMask
        val nextMask = if (pressed) prevMask or bit else prevMask and bit.inv()
        if (nextMask == prevMask) return
        pressedMask = nextMask

        if (telemetryEnabled) {
            val pressedSet = buildSet {
                GamepadButton.entries.forEach { b ->
                    if ((nextMask and (1 shl b.ordinal)) != 0) add(b)
                }
            }
            val cur = _telemetry.value
            _telemetry.value = cur.copy(
                pressedButtons = pressedSet,
                ltValue = if (button == GamepadButton.LT) (if (pressed) 1f else 0f) else cur.ltValue,
                rtValue = if (button == GamepadButton.RT) (if (pressed) 1f else 0f) else cur.rtValue,
                lastEventLabel = "${button.displayLabel} ${if (pressed) "▼" else "▲"}"
            )
        }

        if (!dispatchToSystem) return

        val config = PrefsRepository.config.value
        val mode = config.inputMode
        val hidConnected = ShizukuGamepadManager.state.value == ShizukuHidState.CONNECTED

        if (mode == InputBackendMode.HARDWARE_HID || (mode == InputBackendMode.HYBRID && hidConnected)) {
            ShizukuGamepadManager.updateStateAndSend(nextMask, curLeftX, curLeftY, curRightX, curRightY)
            return
        }
        if (mode == InputBackendMode.GAMEPAD_IME || mode == InputBackendMode.HYBRID) {
            imeDispatcher?.invoke(button.keyCode, pressed)
        }
        if (mode == InputBackendMode.TOUCH_MAPPER || mode == InputBackendMode.HYBRID) {
            touchButtonDispatcher?.invoke(button.name, pressed)
        }
    }

    fun onStickChanged(stick: StickId, rawX: Float, rawY: Float, active: Boolean, dispatchToSystem: Boolean = true) {
        val config = PrefsRepository.config.value
        val deadzone = config.stickDeadzone
        val x = if (active && abs(rawX) > deadzone) rawX.coerceIn(-1f, 1f) else 0f
        val y = if (active && abs(rawY) > deadzone) rawY.coerceIn(-1f, 1f) else 0f

        if (stick == StickId.LEFT) {
            curLeftX = x
            curLeftY = y
        } else {
            curRightX = x
            curRightY = y
        }

        if (telemetryEnabled) {
            val state = StickState(x, y)
            val cur = _telemetry.value
            _telemetry.value = when (stick) {
                StickId.LEFT -> cur.copy(
                    leftStick = state,
                    lastEventLabel = if (active) "L (${"%.2f".format(x)}, ${"%.2f".format(y)})" else cur.lastEventLabel
                )
                StickId.RIGHT -> cur.copy(
                    rightStick = state,
                    lastEventLabel = if (active) "R (${"%.2f".format(x)}, ${"%.2f".format(y)})" else cur.lastEventLabel
                )
            }
        }

        if (!dispatchToSystem) return

        val mode = config.inputMode
        val hidConnected = ShizukuGamepadManager.state.value == ShizukuHidState.CONNECTED

        if (mode == InputBackendMode.HARDWARE_HID || (mode == InputBackendMode.HYBRID && hidConnected)) {
            ShizukuGamepadManager.updateStateAndSend(pressedMask, curLeftX, curLeftY, curRightX, curRightY)
            return
        }
        if (mode == InputBackendMode.GAMEPAD_IME || mode == InputBackendMode.HYBRID) {
            dispatchStickAsImeKeys(stick, x, y, config.leftStickImeMapping)
        }
        if (mode == InputBackendMode.TOUCH_MAPPER || mode == InputBackendMode.HYBRID) {
            val isEngaged = active && (x != 0f || y != 0f)
            touchStickDispatcher?.invoke(stick, x, y, isEngaged)
        }
    }

    private fun dispatchStickAsImeKeys(
        stick: StickId,
        x: Float,
        y: Float,
        leftMapping: LeftStickImeMapping
    ) {
        val dispatcher = imeDispatcher ?: return
        val threshold = 0.38f

        if (stick == StickId.LEFT) {
            val up = if (leftMapping == LeftStickImeMapping.DPAD) KeyEvent.KEYCODE_DPAD_UP else KeyEvent.KEYCODE_W
            val down = if (leftMapping == LeftStickImeMapping.DPAD) KeyEvent.KEYCODE_DPAD_DOWN else KeyEvent.KEYCODE_S
            val left = if (leftMapping == LeftStickImeMapping.DPAD) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_A
            val right = if (leftMapping == LeftStickImeMapping.DPAD) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_D

            updateStickBit(dispatcher, 0, up, y < -threshold)
            updateStickBit(dispatcher, 1, down, y > threshold)
            updateStickBit(dispatcher, 2, left, x < -threshold)
            updateStickBit(dispatcher, 3, right, x > threshold)
        } else {
            updateStickBit(dispatcher, 4, KeyEvent.KEYCODE_I, y < -threshold)
            updateStickBit(dispatcher, 5, KeyEvent.KEYCODE_K, y > threshold)
            updateStickBit(dispatcher, 6, KeyEvent.KEYCODE_J, x < -threshold)
            updateStickBit(dispatcher, 7, KeyEvent.KEYCODE_L, x > threshold)
        }
    }

    private fun updateStickBit(
        dispatcher: (Int, Boolean) -> Unit,
        bitIndex: Int,
        keyCode: Int,
        shouldBePressed: Boolean
    ) {
        val bit = 1 shl bitIndex
        val currentlyPressed = (stickKeyMask and bit) != 0
        if (shouldBePressed && !currentlyPressed) {
            stickKeyMask = stickKeyMask or bit
            dispatcher(keyCode, true)
        } else if (!shouldBePressed && currentlyPressed) {
            stickKeyMask = stickKeyMask and bit.inv()
            dispatcher(keyCode, false)
        }
    }

    fun releaseAll() {
        val mask = pressedMask
        if (mask != 0) {
            GamepadButton.entries.forEach { btn ->
                if ((mask and (1 shl btn.ordinal)) != 0) {
                    onButtonChanged(btn, false, dispatchToSystem = true)
                }
            }
        }
        onStickChanged(StickId.LEFT, 0f, 0f, active = false, dispatchToSystem = true)
        onStickChanged(StickId.RIGHT, 0f, 0f, active = false, dispatchToSystem = true)
    }
}
