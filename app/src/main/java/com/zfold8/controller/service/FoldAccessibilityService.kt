package com.zfold8.controller.service

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.text.TextUtils
import android.view.accessibility.AccessibilityEvent
import com.zfold8.controller.data.PrefsRepository
import com.zfold8.controller.input.ControllerInputRouter
import com.zfold8.controller.input.TouchInjectionEngine

class FoldAccessibilityService : AccessibilityService() {

    private var touchEngine: TouchInjectionEngine? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        PrefsRepository.init(this)
        instance = this
        val engine = TouchInjectionEngine(this)
        touchEngine = engine

        ControllerInputRouter.touchButtonDispatcher = { buttonId, isDown ->
            engine.onButtonEvent(buttonId, isDown)
        }
        ControllerInputRouter.touchStickDispatcher = { stickId, x, y, active ->
            engine.onStickEvent(stickId, x, y, active)
        }
        ControllerInputRouter.setAccessibilityReady(true)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Lightweight passive observation only
    }

    override fun onInterrupt() {
        touchEngine?.cancelAll()
    }

    override fun onDestroy() {
        touchEngine?.cancelAll()
        touchEngine = null
        ControllerInputRouter.touchButtonDispatcher = null
        ControllerInputRouter.touchStickDispatcher = null
        ControllerInputRouter.setAccessibilityReady(false)
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun triggerSplitScreen(): Boolean {
        return performGlobalAction(GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN)
    }

    fun goHome(): Boolean {
        return performGlobalAction(GLOBAL_ACTION_HOME)
    }

    fun goBack(): Boolean {
        return performGlobalAction(GLOBAL_ACTION_BACK)
    }

    companion object {
        @Volatile
        var instance: FoldAccessibilityService? = null
            private set

        fun isEnabledInSettings(context: Context): Boolean {
            val expected = ComponentName(context, FoldAccessibilityService::class.java)
            val enabledServices = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            val splitter = TextUtils.SimpleStringSplitter(':')
            splitter.setString(enabledServices)
            while (splitter.hasNext()) {
                val component = ComponentName.unflattenFromString(splitter.next())
                if (component == expected) return true
            }
            return false
        }
    }
}
