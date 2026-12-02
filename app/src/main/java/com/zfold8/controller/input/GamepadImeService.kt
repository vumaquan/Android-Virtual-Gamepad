package com.zfold8.controller.input

import android.content.Context
import android.inputmethodservice.InputMethodService
import android.os.SystemClock
import android.provider.Settings
import android.view.InputDevice
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import com.zfold8.controller.data.PrefsRepository
import com.zfold8.controller.ui.view.GamepadCanvasView
import kotlin.math.roundToInt

/**
 * Virtual Gamepad IME:
 * - Dispatches standard hardware KeyEvents (BUTTON_A/B/X/Y, DPAD, L1/L2/R1/R2, START/SELECT/MODE)
 *   to emulators (PPSSPP, NetherSX2, RetroArch, Dolphin, DuckStation, etc.) and controller games.
 * - Can run invisibly behind ControllerOverlayService OR render the full GamepadCanvasView
 *   as a native bottom-half input method automatically resizing the top app!
 */
class GamepadImeService : InputMethodService() {

    private var imeGamepadView: GamepadCanvasView? = null
    private val keyDownTimes = mutableMapOf<Int, Long>()

    override fun onCreate() {
        super.onCreate()
        PrefsRepository.init(this)
        instance = this
        ControllerInputRouter.imeDispatcher = { keyCode, isDown ->
            dispatchGamepadKey(keyCode, isDown)
        }
        ControllerInputRouter.setImeReady(true)
    }

    override fun onCreateInputView(): View {
        val metrics = resources.displayMetrics
        val targetHeight = (metrics.heightPixels * PrefsRepository.config.value.bottomHeightFraction).roundToInt()

        val container = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, targetHeight)
        }

        val pad = GamepadCanvasView(this).apply {
            dispatchToSystem = true
            applyConfig(PrefsRepository.config.value)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                targetHeight
            )
        }
        imeGamepadView = pad
        container.addView(pad)
        return container
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        imeGamepadView?.applyConfig(PrefsRepository.config.value)
    }

    override fun onEvaluateFullscreenMode(): Boolean {
        // NEVER take fullscreen extract UI — always keep top half visible for the game!
        return false
    }

    fun dispatchGamepadKey(keyCode: Int, isDown: Boolean) {
        val now = SystemClock.uptimeMillis()
        val downTime = if (isDown) {
            keyDownTimes[keyCode] = now
            now
        } else {
            keyDownTimes.remove(keyCode) ?: now
        }

        val event = KeyEvent(
            downTime,
            now,
            if (isDown) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP,
            keyCode,
            0,
            0,
            -1,
            0,
            KeyEvent.FLAG_SOFT_KEYBOARD or KeyEvent.FLAG_KEEP_TOUCH_MODE,
            InputDevice.SOURCE_GAMEPAD
        )

        val ic = currentInputConnection
        if (ic != null) {
            ic.sendKeyEvent(event)
        } else if (isDown) {
            sendDownUpKeyEvents(keyCode)
        }
    }

    override fun onDestroy() {
        ControllerInputRouter.imeDispatcher = null
        ControllerInputRouter.setImeReady(false)
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        @Volatile
        var instance: GamepadImeService? = null
            private set

        fun isEnabled(context: Context): Boolean {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return false
            return imm.enabledInputMethodList.any { it.packageName == context.packageName }
        }

        fun isSelectedAsDefault(context: Context): Boolean {
            val current = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.DEFAULT_INPUT_METHOD
            ) ?: return false
            return current.startsWith(context.packageName)
        }
    }
}
