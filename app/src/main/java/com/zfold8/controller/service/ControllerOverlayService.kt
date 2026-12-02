package com.zfold8.controller.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.zfold8.controller.R
import com.zfold8.controller.data.PrefsRepository
import com.zfold8.controller.input.ControllerInputRouter
import com.zfold8.controller.model.ControllerLayoutStyle
import com.zfold8.controller.model.InputBackendMode
import com.zfold8.controller.model.OrientationLockMode
import com.zfold8.controller.model.RgbTheme
import com.zfold8.controller.model.VirtualDisplayStatus
import com.zfold8.controller.shizuku.ShizukuGamepadManager
import com.zfold8.controller.ui.MainActivity
import com.zfold8.controller.ui.TopLauncherActivity
import com.zfold8.controller.ui.view.DualScreenWingView
import com.zfold8.controller.ui.view.GamepadCanvasView
import com.zfold8.controller.ui.view.TouchMapEditorView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Foreground Overlay Service managing:
 *  1) Orientation lock window (default Reverse Portrait 180°)
 *  2) Classic full-width controller OR Dual-Screen Left/Right Wings (center 100% open & touch-through)
 *  3) Pass-Through Skin Mode (FLAG_NOT_TOUCHABLE -> 0ms native touch directly into Peanut Native's
 *     built-in virtual buttons underneath, eliminating all double-touch/interception bugs!)
 *     with a tiny floating Menu pill so Quick Menu stays always accessible!
 *  4) Live DisplayManager Presentation listener detecting real independent secondary displays
 *     (Android "Simulate secondary displays" or external display) for Peanut Native / Eden Duo.
 *  5) Full-screen TouchMapEditorView with auto-translucent controller + overlap warning!
 */
class ControllerOverlayService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var windowManager: WindowManager
    private lateinit var displayManager: DisplayManager

    private var orientationLockView: View? = null
    private var orientationLockParams: WindowManager.LayoutParams? = null

    // Classic single full-width bottom controller
    private var controllerContainer: FrameLayout? = null
    private var gamepadView: GamepadCanvasView? = null
    private var controllerParams: WindowManager.LayoutParams? = null

    // Dual-Screen mode: TWO independent side windows leaving center 100% open & touch-through
    private var leftWingView: DualScreenWingView? = null
    private var leftWingParams: WindowManager.LayoutParams? = null
    private var rightWingView: DualScreenWingView? = null
    private var rightWingParams: WindowManager.LayoutParams? = null

    // Compact touchable Menu pill shown ONLY while Pass-Through Skin Mode is ON
    private var passThroughMenuPill: View? = null
    private var passThroughMenuParams: WindowManager.LayoutParams? = null

    // Always-available 1-tap draggable Quick Hide/Show floating button
    private var quickToggleView: TextView? = null
    private var quickToggleParams: WindowManager.LayoutParams? = null

    private var activeAttachedStyle: ControllerLayoutStyle? = null
    private var overlayVisible: Boolean = true
    private var isEditingTouchMap: Boolean = false
    private var editorControllerAlpha: Float = 0.20f

    private var quickMenuView: View? = null
    private var touchEditorView: TouchMapEditorView? = null

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = refreshPresentationDisplayStatus()
        override fun onDisplayRemoved(displayId: Int) = refreshPresentationDisplayStatus()
        override fun onDisplayChanged(displayId: Int) = refreshPresentationDisplayStatus()
    }

    override fun onCreate() {
        super.onCreate()
        PrefsRepository.init(this)
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        displayManager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        displayManager.registerDisplayListener(displayListener, mainHandler)
        refreshPresentationDisplayStatus()

        createNotificationChannel()
        startForegroundSafely()

        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Vui lòng cấp quyền Hiển thị trên ứng dụng khác", Toast.LENGTH_LONG).show()
            stopSelf()
            return
        }

        attachOrientationLockIfNeeded()
        attachControllerOverlay()
        attachQuickToggleButton()
        ControllerInputRouter.setOverlayRunning(true)

        if (PrefsRepository.config.value.inputMode == InputBackendMode.HARDWARE_HID) {
            ShizukuGamepadManager.initListeners()
            ShizukuGamepadManager.connectAndStart()
        }

        serviceScope.launch {
            PrefsRepository.config.collect { cfg ->
                if (activeAttachedStyle != cfg.layoutStyle) {
                    detachControllerOverlay()
                    attachControllerOverlay()
                }
                gamepadView?.applyConfig(cfg)
                leftWingView?.applyConfig(cfg)
                rightWingView?.applyConfig(cfg)
                if (!isEditingTouchMap) {
                    val touchable = !cfg.passThroughSkin
                    applyControllerAlphaAndTouchability(cfg.controllerAlpha, touchable = touchable)
                    syncPassThroughMenuPill(cfg.passThroughSkin && overlayVisible)
                }
                updateOrientationLock(cfg.orientationMode)
                updateOverlayGeometry()
            }
        }
        serviceScope.launch {
            ControllerInputRouter.foldMetrics.collect { updateOverlayGeometry() }
        }
        serviceScope.launch {
            ControllerInputRouter.dockSplitBottomHeightPx.collect { updateOverlayGeometry() }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val visible = intent.getBooleanExtra(EXTRA_VISIBLE, true)
                applyOverlayVisibility(visible)
            }
            ACTION_START_SHIZUKU_GAMEPAD -> {
                if (PrefsRepository.config.value.layoutStyle != ControllerLayoutStyle.DUAL_SCREEN) {
                    PrefsRepository.updateConfig(this) { it.copy(layoutStyle = ControllerLayoutStyle.DUAL_SCREEN) }
                }
                applyOverlayVisibility(true)
                ShizukuGamepadManager.initListeners()
                ShizukuGamepadManager.connectAndStart(startGamepad = true)
            }
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_TOUCH_EDITOR -> {
                if (touchEditorView == null) showTouchMapEditor() else hideTouchMapEditor()
            }
            ACTION_TOGGLE_VISIBLE -> {
                applyOverlayVisibility(!overlayVisible)
            }
            ACTION_REFRESH -> {
                updateOverlayGeometry()
                refreshPresentationDisplayStatus()
            }
            ACTION_SET_VISIBLE -> {
                val visible = intent.getBooleanExtra(EXTRA_VISIBLE, true)
                applyOverlayVisibility(visible)
                if (!visible) {
                    hideQuickMenu()
                    hideTouchMapEditor()
                }
            }
        }
        return START_STICKY
    }

    private fun applyOverlayVisibility(visible: Boolean) {
        overlayVisible = visible
        val vis = if (visible) View.VISIBLE else View.GONE
        controllerContainer?.visibility = vis
        leftWingView?.visibility = vis
        rightWingView?.visibility = vis

        if (!visible) {
            ControllerInputRouter.releaseAll()
            hideQuickMenu()
            hideTouchMapEditor()
        }
        syncPassThroughMenuPill(PrefsRepository.config.value.passThroughSkin && visible && !isEditingTouchMap)
        updateQuickToggleAppearance()
        publishTouchableOverlayRects()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateOverlayGeometry()
        if (touchEditorView != null) {
            hideTouchMapEditor()
            showTouchMapEditor()
        }
    }

    override fun onDestroy() {
        runCatching { displayManager.unregisterDisplayListener(displayListener) }
        ControllerInputRouter.releaseAll()
        ControllerInputRouter.updateTouchableOverlayRects(emptyList())
        ShizukuGamepadManager.stopAndDisconnect()
        ControllerInputRouter.setOverlayRunning(false)
        hideQuickMenu()
        hideTouchMapEditor()
        detachQuickToggleButton()
        detachPassThroughMenuPill()
        detachControllerOverlay()
        detachOrientationLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun refreshPresentationDisplayStatus() {
        val status = queryIndependentSecondaryDisplay(displayManager)
        ControllerInputRouter.updateVirtualDisplayStatus(status)
    }

    private fun startForegroundSafely() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "ZFold8 GamePad Controller",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Hiển thị tay cầm ảo cho Z Fold 8"
            setShowBadge(false)
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm?.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ControllerOverlayService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val editorIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, ControllerOverlayService::class.java).apply { action = ACTION_TOGGLE_TOUCH_EDITOR },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val toggleIntent = PendingIntent.getService(
            this,
            3,
            Intent(this, ControllerOverlayService::class.java).apply { action = ACTION_TOGGLE_VISIBLE },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_gamepad_notif)
            .setContentTitle("ZFold8 GamePad đang hoạt động")
            .setContentText("Chạm nút nổi góc phải để ẩn/hiện tay cầm 1 chạm")
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, "Ẩn/Hiện", toggleIntent)
            .addAction(0, "Chỉnh chạm", editorIntent)
            .addAction(0, "Tắt", stopIntent)
            .build()
    }

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        v.toFloat(),
        resources.displayMetrics
    ).toInt()

    private fun getScreenDimensions(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            @Suppress("DEPRECATION")
            val pt = Point()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealSize(pt)
            pt.x to pt.y
        }
    }

    private fun computeSplitHeights(): Pair<Int, Int> {
        val (screenW, screenH) = getScreenDimensions()
        val cfg = PrefsRepository.config.value
        val fold = ControllerInputRouter.foldMetrics.value
        val exactDockH = ControllerInputRouter.dockSplitBottomHeightPx.value

        val minH = (screenH * 0.34f).roundToInt()
        val maxH = (screenH * 0.64f).roundToInt()

        val bottomH = when {
            exactDockH in minH..maxH -> exactDockH
            cfg.autoAlignHinge && fold.hasHorizontalHinge && fold.hingeBottomPx > 0 ->
                (screenH - fold.hingeBottomPx).coerceIn(minH, maxH)
            else -> (screenH * cfg.bottomHeightFraction).roundToInt().coerceIn(minH, maxH)
        }
        val topH = (screenH - bottomH).coerceAtLeast(100)
        ControllerInputRouter.updateTopHalfRect(Rect(0, 0, screenW, topH))
        ControllerInputRouter.updateFullScreenRect(Rect(0, 0, screenW, screenH))
        return topH to bottomH
    }

    private fun publishTouchableOverlayRects() {
        val cfg = PrefsRepository.config.value
        if (!overlayVisible || cfg.passThroughSkin || isEditingTouchMap) {
            ControllerInputRouter.updateTouchableOverlayRects(emptyList())
            return
        }
        val (screenW, screenH) = getScreenDimensions()
        val (topH, _) = computeSplitHeights()

        val rects = if (cfg.layoutStyle == ControllerLayoutStyle.DUAL_SCREEN) {
            val wingW = computeWingWidth(screenW, cfg.centerWindowFraction)
            listOf(
                Rect(0, topH, wingW, screenH),
                Rect(screenW - wingW, topH, screenW, screenH)
            )
        } else {
            listOf(Rect(0, topH, screenW, screenH))
        }
        ControllerInputRouter.updateTouchableOverlayRects(rects)
    }

    private fun attachOrientationLockIfNeeded() {
        updateOrientationLock(PrefsRepository.config.value.orientationMode)
    }

    private fun updateOrientationLock(mode: OrientationLockMode) {
        if (mode == OrientationLockMode.OFF) {
            detachOrientationLock()
            return
        }

        val existingView = orientationLockView
        val existingParams = orientationLockParams
        if (existingView != null && existingParams != null) {
            if (existingParams.screenOrientation != mode.activityOrientation) {
                existingParams.screenOrientation = mode.activityOrientation
                runCatching { windowManager.updateViewLayout(existingView, existingParams) }
            }
            return
        }

        val view = View(this)
        val params = WindowManager.LayoutParams(
            0,
            0,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            screenOrientation = mode.activityOrientation
        }
        runCatching {
            windowManager.addView(view, params)
            orientationLockView = view
            orientationLockParams = params
        }
    }

    private fun detachOrientationLock() {
        orientationLockView?.let { v -> runCatching { windowManager.removeView(v) } }
        orientationLockView = null
        orientationLockParams = null
    }

    private fun attachControllerOverlay() {
        val cfg = PrefsRepository.config.value
        val (_, bottomH) = computeSplitHeights()
        val vis = if (overlayVisible) View.VISIBLE else View.GONE
        val curAlpha = if (isEditingTouchMap) editorControllerAlpha else cfg.controllerAlpha
        val isTouchable = !isEditingTouchMap && !cfg.passThroughSkin

        if (cfg.layoutStyle == ControllerLayoutStyle.DUAL_SCREEN) {
            if (leftWingView != null && rightWingView != null) return
            val (screenW, _) = getScreenDimensions()
            val wingW = computeWingWidth(screenW, cfg.centerWindowFraction)

            val left = DualScreenWingView(this, DualScreenWingView.WingSide.LEFT).apply {
                dispatchToSystem = true
                applyConfig(cfg)
                onMenuLongPress = { toggleQuickMenu() }
                visibility = vis
                alpha = curAlpha
            }
            val right = DualScreenWingView(this, DualScreenWingView.WingSide.RIGHT).apply {
                dispatchToSystem = true
                applyConfig(cfg)
                onMenuLongPress = { toggleQuickMenu() }
                visibility = vis
                alpha = curAlpha
            }

            val leftLp = buildOverlayWindowParams(wingW, bottomH, Gravity.BOTTOM or Gravity.START, touchable = isTouchable)
            val rightLp = buildOverlayWindowParams(wingW, bottomH, Gravity.BOTTOM or Gravity.END, touchable = isTouchable)

            runCatching {
                windowManager.addView(left, leftLp)
                windowManager.addView(right, rightLp)
                leftWingView = left
                leftWingParams = leftLp
                rightWingView = right
                rightWingParams = rightLp
                activeAttachedStyle = ControllerLayoutStyle.DUAL_SCREEN
            }
            syncPassThroughMenuPill(cfg.passThroughSkin && overlayVisible && !isEditingTouchMap)
            publishTouchableOverlayRects()
            return
        }

        if (controllerContainer != null) return
        val container = FrameLayout(this).apply {
            visibility = vis
            alpha = curAlpha
        }
        val pad = GamepadCanvasView(this).apply {
            dispatchToSystem = true
            applyConfig(cfg)
            onMenuLongPress = { toggleQuickMenu() }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        container.addView(pad)

        val params = buildOverlayWindowParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            bottomH,
            Gravity.BOTTOM or Gravity.START,
            touchable = isTouchable
        )

        runCatching {
            windowManager.addView(container, params)
            controllerContainer = container
            gamepadView = pad
            controllerParams = params
            activeAttachedStyle = ControllerLayoutStyle.CLASSIC
        }
        syncPassThroughMenuPill(cfg.passThroughSkin && overlayVisible && !isEditingTouchMap)
        publishTouchableOverlayRects()
    }

    private fun buildOverlayWindowParams(
        widthPx: Int,
        heightPx: Int,
        gravityFlags: Int,
        touchable: Boolean = true
    ): WindowManager.LayoutParams {
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        if (!touchable) {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        return WindowManager.LayoutParams(
            widthPx,
            heightPx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = gravityFlags
            x = 0
            y = 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    private fun syncPassThroughMenuPill(show: Boolean) {
        if (!show) {
            detachPassThroughMenuPill()
            return
        }
        val (topH, _) = computeSplitHeights()
        val existing = passThroughMenuPill
        val existingLp = passThroughMenuParams
        if (existing != null && existingLp != null) {
            val desiredY = (topH + dp(4)).coerceAtLeast(dp(24))
            if (existingLp.y != desiredY) {
                existingLp.y = desiredY
                runCatching { windowManager.updateViewLayout(existing, existingLp) }
            }
            return
        }

        val pill = TextView(this).apply {
            text = "≡"
            setTextColor(0xFF00E5FF.toInt())
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(0xCC0D1322.toInt())
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), 0xAA00E5FF.toInt())
            }
            setOnClickListener { toggleQuickMenu() }
        }

        val lp = WindowManager.LayoutParams(
            dp(34),
            dp(28),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = (topH + dp(4)).coerceAtLeast(dp(24))
        }

        runCatching {
            windowManager.addView(pill, lp)
            passThroughMenuPill = pill
            passThroughMenuParams = lp
        }
    }

    private fun detachPassThroughMenuPill() {
        passThroughMenuPill?.let { v -> runCatching { windowManager.removeView(v) } }
        passThroughMenuPill = null
        passThroughMenuParams = null
    }

    private fun attachQuickToggleButton() {
        if (quickToggleView != null) return
        val (topH, _) = computeSplitHeights()
        val (_, screenH) = getScreenDimensions()

        var downRawY = 0f
        var startY = 0
        var moved = false

        val btn = TextView(this).apply {
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
            setOnTouchListener { _, ev ->
                val lp = quickToggleParams ?: return@setOnTouchListener false
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downRawY = ev.rawY
                        startY = lp.y
                        moved = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dy = (ev.rawY - downRawY).roundToInt()
                        if (kotlin.math.abs(dy) > dp(8)) {
                            moved = true
                            lp.y = (startY + dy).coerceIn(dp(48), (screenH - dp(80)).coerceAtLeast(dp(120)))
                            runCatching { windowManager.updateViewLayout(this, lp) }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) {
                            applyOverlayVisibility(!overlayVisible)
                        }
                        true
                    }
                    else -> false
                }
            }
        }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = dp(6)
            y = (topH - dp(38)).coerceAtLeast(dp(64))
        }

        runCatching {
            windowManager.addView(btn, lp)
            quickToggleView = btn
            quickToggleParams = lp
            updateQuickToggleAppearance()
        }
    }

    private fun updateQuickToggleAppearance() {
        val btn = quickToggleView ?: return
        if (overlayVisible) {
            btn.text = "⌄ Ẩn"
            btn.textSize = 11f
            btn.setTextColor(0xFFCBD5E1.toInt())
            btn.setPadding(dp(10), dp(5), dp(10), dp(5))
            btn.background = GradientDrawable().apply {
                setColor(0xB80D1322.toInt())
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), 0x8000E5FF.toInt())
            }
        } else {
            btn.text = "🎮 Hiện"
            btn.textSize = 12f
            btn.setTextColor(0xFF00E5FF.toInt())
            btn.setPadding(dp(12), dp(8), dp(12), dp(8))
            btn.background = GradientDrawable().apply {
                setColor(0xE80D1322.toInt())
                cornerRadius = dp(18).toFloat()
                setStroke(dp(2), 0xFF00E5FF.toInt())
            }
        }
    }

    private fun detachQuickToggleButton() {
        quickToggleView?.let { v -> runCatching { windowManager.removeView(v) } }
        quickToggleView = null
        quickToggleParams = null
    }

    private fun applyControllerAlphaAndTouchability(alphaValue: Float, touchable: Boolean) {
        val clamped = alphaValue.coerceIn(0f, 1f)
        controllerContainer?.alpha = clamped
        leftWingView?.alpha = clamped
        rightWingView?.alpha = clamped

        updateTouchFlag(controllerContainer, controllerParams, touchable)
        updateTouchFlag(leftWingView, leftWingParams, touchable)
        updateTouchFlag(rightWingView, rightWingParams, touchable)
        publishTouchableOverlayRects()
    }

    private fun updateTouchFlag(view: View?, params: WindowManager.LayoutParams?, touchable: Boolean) {
        if (view == null || params == null) return
        val newFlags = if (touchable) {
            params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        } else {
            params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        if (newFlags != params.flags) {
            params.flags = newFlags
            runCatching { windowManager.updateViewLayout(view, params) }
        }
    }

    private fun computeWingWidth(screenW: Int, centerFraction: Float): Int {
        val clampedCenter = centerFraction.coerceIn(0.34f, 0.58f)
        return ((screenW * (1f - clampedCenter)) * 0.5f).roundToInt().coerceAtLeast(120)
    }

    private fun updateOverlayGeometry() {
        val (screenW, _) = getScreenDimensions()
        val (_, bottomH) = computeSplitHeights()
        val cfg = PrefsRepository.config.value

        val container = controllerContainer
        val params = controllerParams
        if (container != null && params != null && params.height != bottomH) {
            params.height = bottomH
            runCatching { windowManager.updateViewLayout(container, params) }
        }

        val wingW = computeWingWidth(screenW, cfg.centerWindowFraction)
        val lw = leftWingView
        val lwp = leftWingParams
        if (lw != null && lwp != null && (lwp.height != bottomH || lwp.width != wingW)) {
            lwp.height = bottomH
            lwp.width = wingW
            runCatching { windowManager.updateViewLayout(lw, lwp) }
        }
        val rw = rightWingView
        val rwp = rightWingParams
        if (rw != null && rwp != null && (rwp.height != bottomH || rwp.width != wingW)) {
            rwp.height = bottomH
            rwp.width = wingW
            runCatching { windowManager.updateViewLayout(rw, rwp) }
        }

        syncPassThroughMenuPill(cfg.passThroughSkin && overlayVisible && !isEditingTouchMap)
        publishTouchableOverlayRects()
    }

    private fun detachControllerOverlay() {
        controllerContainer?.let { v -> runCatching { windowManager.removeView(v) } }
        controllerContainer = null
        gamepadView = null
        controllerParams = null

        leftWingView?.let { v -> runCatching { windowManager.removeView(v) } }
        leftWingView = null
        leftWingParams = null

        rightWingView?.let { v -> runCatching { windowManager.removeView(v) } }
        rightWingView = null
        rightWingParams = null

        activeAttachedStyle = null
    }

    private fun toggleQuickMenu() {
        if (quickMenuView != null) hideQuickMenu() else showQuickMenu()
    }

    private fun showQuickMenu() {
        hideQuickMenu()
        val cfg = PrefsRepository.config.value
        val activeProfile = PrefsRepository.getActiveProfile()

        val barContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(20, 14, 20, 14)
            background = GradientDrawable().apply {
                setColor(Color.argb(242, 13, 18, 30))
                cornerRadius = 28f
                setStroke(2, Color.parseColor("#00E5FF"))
            }
        }

        barContainer.addView(makeQuickPill(
            if (cfg.passThroughSkin) "Xuyên chạm: BẬT" else "Xuyên chạm: TẮT",
            if (cfg.passThroughSkin) "#16A34A" else "#475569"
        ) {
            val next = !cfg.passThroughSkin
            PrefsRepository.updateConfig(this) { it.copy(passThroughSkin = next) }
            Toast.makeText(
                this,
                if (next) "Đã bật Skin xuyên chạm 0ms (bấm thẳng xuống nút Peanut Native bên dưới!)" else "Đã tắt Xuyên chạm — dùng tay cầm ảo",
                Toast.LENGTH_SHORT
            ).show()
            showQuickMenu()
        })

        barContainer.addView(makeQuickPill("Chỉnh chạm", "#0284C7") {
            hideQuickMenu()
            showTouchMapEditor()
        })

        barContainer.addView(makeQuickPill("Kiểu: ${cfg.layoutStyle.shortVi}", "#0D9488") {
            val next = if (cfg.layoutStyle == ControllerLayoutStyle.CLASSIC) {
                ControllerLayoutStyle.DUAL_SCREEN
            } else {
                ControllerLayoutStyle.CLASSIC
            }
            PrefsRepository.updateConfig(this) { it.copy(layoutStyle = next) }
            Toast.makeText(this, next.titleVi, Toast.LENGTH_SHORT).show()
            showQuickMenu()
        })

        barContainer.addView(makeQuickPill("Mode: ${shortModeLabel(cfg.inputMode)}", "#4F46E5") {
            val next = InputBackendMode.entries[(cfg.inputMode.ordinal + 1) % InputBackendMode.entries.size]
            PrefsRepository.updateConfig(this) { it.copy(inputMode = next) }
            Toast.makeText(this, "Chế độ: ${next.titleVi}", Toast.LENGTH_SHORT).show()
            showQuickMenu()
        })

        barContainer.addView(makeQuickPill("Profile: ${activeProfile.name.substringBefore(" ")}", "#0F766E") {
            val all = PrefsRepository.profiles.value
            val idx = all.indexOfFirst { it.id == activeProfile.id }.coerceAtLeast(0)
            val next = all[(idx + 1) % all.size]
            PrefsRepository.updateConfig(this) { it.copy(activeProfileId = next.id) }
            Toast.makeText(this, "Profile: ${next.name}", Toast.LENGTH_SHORT).show()
            showQuickMenu()
        })

        barContainer.addView(makeQuickPill("Xoay: ${cfg.orientationMode.shortVi}", "#334155") {
            val all = OrientationLockMode.entries
            val next = all[(cfg.orientationMode.ordinal + 1) % all.size]
            PrefsRepository.updateConfig(this) { it.copy(orientationMode = next) }
            Toast.makeText(this, "Hướng màn hình: ${next.titleVi}", Toast.LENGTH_SHORT).show()
            showQuickMenu()
        })

        barContainer.addView(makeQuickPill("RGB", "#7E22CE") {
            val next = RgbTheme.entries[(cfg.rgbTheme.ordinal + 1) % RgbTheme.entries.size]
            PrefsRepository.updateConfig(this) { it.copy(rgbTheme = next) }
            showQuickMenu()
        })

        barContainer.addView(makeQuickPill("Launcher", "#1E40AF") {
            hideQuickMenu()
            val topIntent = Intent(this, TopLauncherActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            runCatching { startActivity(topIntent) }
        })

        barContainer.addView(makeQuickPill("Ẩn tay cầm", "#0E7490") {
            applyOverlayVisibility(false)
        })

        barContainer.addView(makeQuickPill("Ẩn menu", "#475569") { hideQuickMenu() })

        barContainer.addView(makeQuickPill("Tắt", "#B91C1C") {
            hideQuickMenu()
            stopSelf()
        })

        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(barContainer)
        }

        val (topH, _) = computeSplitHeights()
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = (topH + 10).coerceAtLeast(16)
        }

        runCatching {
            windowManager.addView(scroll, params)
            quickMenuView = scroll
        }
    }

    private fun makeQuickPill(label: String, bgHex: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(22, 12, 22, 12)
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = 18f
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = 10 }
            setOnClickListener { onClick() }
        }
    }

    private fun shortModeLabel(mode: InputBackendMode): String = when (mode) {
        InputBackendMode.HYBRID -> "Auto"
        InputBackendMode.HARDWARE_HID -> "HID"
        InputBackendMode.GAMEPAD_IME -> "IME"
        InputBackendMode.TOUCH_MAPPER -> "Chạm"
    }

    private fun hideQuickMenu() {
        quickMenuView?.let { v -> runCatching { windowManager.removeView(v) } }
        quickMenuView = null
    }

    private fun showTouchMapEditor() {
        hideTouchMapEditor()
        val (screenW, screenH) = getScreenDimensions()
        val (topH, _) = computeSplitHeights()
        val cfg = PrefsRepository.config.value
        val activeProfile = PrefsRepository.getActiveProfile()

        // Compute which regions will be blocked by our touchable controller when playing
        val blockedRects = if (cfg.passThroughSkin) {
            emptyList()
        } else if (cfg.layoutStyle == ControllerLayoutStyle.DUAL_SCREEN) {
            val wingW = computeWingWidth(screenW, cfg.centerWindowFraction)
            listOf(Rect(0, topH, wingW, screenH), Rect(screenW - wingW, topH, screenW, screenH))
        } else {
            listOf(Rect(0, topH, screenW, screenH))
        }

        isEditingTouchMap = true
        editorControllerAlpha = 0.20f
        syncPassThroughMenuPill(false)
        applyControllerAlphaAndTouchability(editorControllerAlpha, touchable = false)

        val editor = TouchMapEditorView(
            context = this,
            initialProfile = activeProfile,
            splitLineY = topH,
            blockedOverlayRects = blockedRects,
            onControllerEditAlphaChanged = { newAlpha ->
                editorControllerAlpha = newAlpha
                applyControllerAlphaAndTouchability(newAlpha, touchable = false)
            },
            onSave = { updated ->
                PrefsRepository.saveProfile(this, updated)
                Toast.makeText(this, "Đã lưu vị trí chạm (${updated.name})", Toast.LENGTH_SHORT).show()
            },
            onReset = {
                PrefsRepository.resetProfileToDefault(this, activeProfile.id)
                PrefsRepository.getActiveProfile()
            },
            onClose = {
                hideTouchMapEditor()
            }
        )

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        runCatching {
            windowManager.addView(editor, params)
            touchEditorView = editor
        }
    }

    private fun hideTouchMapEditor() {
        touchEditorView?.let { v -> runCatching { windowManager.removeView(v) } }
        touchEditorView = null
        if (isEditingTouchMap) {
            isEditingTouchMap = false
            val cfg = PrefsRepository.config.value
            applyControllerAlphaAndTouchability(cfg.controllerAlpha, touchable = !cfg.passThroughSkin)
            syncPassThroughMenuPill(cfg.passThroughSkin && overlayVisible)
        }
    }

    companion object {
        const val ACTION_START = "com.zfold8.controller.START"
        const val ACTION_START_SHIZUKU_GAMEPAD = "com.zfold8.controller.START_SHIZUKU_GAMEPAD"
        const val ACTION_STOP = "com.zfold8.controller.STOP"
        const val ACTION_TOGGLE_TOUCH_EDITOR = "com.zfold8.controller.TOGGLE_TOUCH_EDITOR"
        const val ACTION_TOGGLE_VISIBLE = "com.zfold8.controller.TOGGLE_VISIBLE"
        const val ACTION_REFRESH = "com.zfold8.controller.REFRESH"
        const val ACTION_SET_VISIBLE = "com.zfold8.controller.SET_VISIBLE"
        const val EXTRA_VISIBLE = "extra_visible"

        private const val CHANNEL_ID = "zfold8_gamepad_channel"
        private const val NOTIFICATION_ID = 8088

        fun startShizukuGamepadDualMode(context: Context) {
            val intent = Intent(context, ControllerOverlayService::class.java).apply {
                action = ACTION_START_SHIZUKU_GAMEPAD
            }
            context.startForegroundService(intent)
        }

        fun queryIndependentSecondaryDisplay(dm: DisplayManager): VirtualDisplayStatus {
            val presentationDisplays = runCatching {
                dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
            }.getOrDefault(emptyArray())

            val secondary = presentationDisplays.firstOrNull { it.displayId != android.view.Display.DEFAULT_DISPLAY }
            return if (secondary != null) {
                val mode = secondary.mode
                VirtualDisplayStatus(
                    active = true,
                    displayId = secondary.displayId,
                    widthPx = mode.physicalWidth,
                    heightPx = mode.physicalHeight,
                    message = "Đã phát hiện màn hình phụ độc lập (#${secondary.displayId}, ${mode.physicalWidth}×${mode.physicalHeight}) ✓ — Kéo khung màn hình phụ vào giữa 2 cánh tay cầm rồi mở Peanut Native!"
                )
            } else {
                VirtualDisplayStatus(
                    active = false,
                    displayId = -1,
                    widthPx = 0,
                    heightPx = 0,
                    message = "Android 14+ chặn app thường tự tạo màn hình độc lập (chỉ cho phản chiếu). Hãy bật \"Mô phỏng màn hình phụ\" (720×480 hoặc 1280×720) trong Tùy chọn nhà phát triển rồi kéo khung đó vào giữa 2 cánh tay cầm!"
                )
            }
        }

        fun start(context: Context, startVisible: Boolean = true) {
            val intent = Intent(context, ControllerOverlayService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_VISIBLE, startVisible)
            }
            context.startForegroundService(intent)
        }

        fun setOverlayVisible(context: Context, visible: Boolean) {
            val intent = Intent(context, ControllerOverlayService::class.java).apply {
                action = ACTION_SET_VISIBLE
                putExtra(EXTRA_VISIBLE, visible)
            }
            runCatching { context.startService(intent) }
        }

        fun stop(context: Context) {
            val intent = Intent(context, ControllerOverlayService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}
