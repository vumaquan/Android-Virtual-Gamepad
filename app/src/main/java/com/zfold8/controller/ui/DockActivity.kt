package com.zfold8.controller.ui

import android.content.Intent
import android.graphics.Color
import android.graphics.Point
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import com.zfold8.controller.data.PrefsRepository
import com.zfold8.controller.input.ControllerInputRouter
import com.zfold8.controller.model.FoldMetrics
import com.zfold8.controller.model.OrientationLockMode
import com.zfold8.controller.service.ControllerOverlayService
import com.zfold8.controller.service.FoldAccessibilityService
import kotlinx.coroutines.launch

/**
 * Split-Screen Bottom-Half Dock Activity for Samsung Galaxy Z Fold 8.
 *
 * Key behavior (v2.0):
 *  - NEVER calls CATEGORY_HOME (which cancels Split-Screen on Android/One UI!).
 *  - Instead triggers Split-Screen and launches TopLauncherActivity into the adjacent top half!
 *  - Automatically detects when Split-Screen is Top/Bottom with DockActivity on the Bottom,
 *    snaps ControllerOverlayService pixel-for-pixel to the split divider, and hides/pauses
 *    the overlay during split setup so One UI's divider handle is never blocked!
 */
class DockActivity : ComponentActivity() {

    private val handler = Handler(Looper.getMainLooper())
    private var autoSplitAttempted = false
    private lateinit var statusTitle: TextView
    private lateinit var statusBody: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PrefsRepository.init(this)

        val orientMode = PrefsRepository.config.value.orientationMode
        if (orientMode != OrientationLockMode.OFF) {
            requestedOrientation = orientMode.activityOrientation
        }

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = 0xFF08090C.toInt()
        window.navigationBarColor = 0xFF08090C.toInt()

        val rootView = buildDockView()
        setContentView(rootView)

        rootView.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            syncExactSplitBounds(v)
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                WindowInfoTracker.getOrCreate(this@DockActivity)
                    .windowLayoutInfo(this@DockActivity)
                    .collect { info ->
                        val fold = info.displayFeatures
                            .filterIsInstance<FoldingFeature>()
                            .firstOrNull()
                        val metrics = resources.displayMetrics
                        val hasHoriz = fold != null && fold.orientation == FoldingFeature.Orientation.HORIZONTAL
                        ControllerInputRouter.updateFoldMetrics(
                            FoldMetrics(
                                screenWidthPx = metrics.widthPixels,
                                screenHeightPx = metrics.heightPixels,
                                hasHorizontalHinge = hasHoriz,
                                hingeTopPx = if (hasHoriz) fold!!.bounds.top else 0,
                                hingeBottomPx = if (hasHoriz) fold!!.bounds.bottom else 0,
                                isHalfOpened = fold?.state == FoldingFeature.State.HALF_OPENED
                            )
                        )
                    }
            }
        }

        val shouldAutoSplit = intent.getBooleanExtra(EXTRA_AUTO_SPLIT, true)
        if (shouldAutoSplit && !isInMultiWindowMode && !autoSplitAttempted) {
            autoSplitAttempted = true
            // Keep overlay hidden briefly while One UI enters split-screen so buttons aren't blocked
            ControllerOverlayService.setOverlayVisible(this, false)
            handler.postDelayed({ attemptAutoSplitWithTopLauncher() }, 280L)
        }
    }

    override fun onResume() {
        super.onResume()
        window?.decorView?.post { syncExactSplitBounds(window.decorView) }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        ControllerInputRouter.updateDockSplitBottomHeight(0)
        super.onDestroy()
    }

    private fun attemptAutoSplitWithTopLauncher() {
        if (isInMultiWindowMode) {
            launchAdjacentTopLauncher()
            return
        }
        val acc = FoldAccessibilityService.instance
        if (acc != null) {
            acc.triggerSplitScreen()
            handler.postDelayed({
                launchAdjacentTopLauncher()
            }, 480L)
        } else {
            Toast.makeText(
                this,
                "Bật Dịch vụ Trợ năng để tự động chia đôi, hoặc tự chia đôi thủ công trong Đa nhiệm",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun launchAdjacentTopLauncher() {
        val topIntent = Intent(this, TopLauncherActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT or
                Intent.FLAG_ACTIVITY_MULTIPLE_TASK
        }
        runCatching { startActivity(topIntent) }
    }

    private fun syncExactSplitBounds(view: View) {
        if (!isInMultiWindowMode) {
            ControllerInputRouter.updateDockSplitBottomHeight(0)
            // Keep overlay hidden while full-screen Dock setup controls are shown so nothing is covered!
            if (ControllerInputRouter.overlayRunning.value) {
                ControllerOverlayService.setOverlayVisible(this, false)
            }
            statusTitle.text = "CHỜ CHIA ĐÔI MÀN HÌNH TRÊN / DƯỚI"
            statusBody.text = "Để game & Launcher hiển thị FULL nửa trên (không bị che):\n" +
                "1. Nhấn \"Tự chia đôi + Launcher\" bên dưới, HOẶC mở Đa nhiệm → giữ icon ZFold8 Controller Dock → Chia đôi Trên/Dưới → chọn \"ZFold8 Top Launcher\" (hoặc game Eden).\n" +
                "2. Mẹo: Chạm thanh chia giữa → Lưu cặp ứng dụng (App Pair) ra màn hình chính để lần sau mở 1 chạm!"
            return
        }

        val (fullW, fullH) = getRealDisplaySize()
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        val viewW = view.width
        val viewTopY = loc[1]

        when {
            // Perfect state: Top/Bottom split AND DockActivity is in the BOTTOM half!
            viewW >= fullW * 0.85f && viewTopY > fullH * 0.25f -> {
                val exactBottomH = (fullH - viewTopY).coerceAtLeast(0)
                ControllerInputRouter.updateDockSplitBottomHeight(exactBottomH)
                statusTitle.text = "ĐÃ KHỚP CHIA ĐÔI TRÊN / DƯỚI ✓"
                statusBody.text = "Nửa trên hiển thị full Launcher / Game • Nửa dưới là tay cầm RGB."
                if (Settings.canDrawOverlays(this)) {
                    if (!ControllerInputRouter.overlayRunning.value) {
                        ControllerOverlayService.start(this)
                    } else {
                        ControllerOverlayService.setOverlayVisible(this, true)
                    }
                }
            }
            // Top/Bottom split but DockActivity landed in the TOP slot -> ask user to swap top/bottom!
            viewW >= fullW * 0.85f && viewTopY <= fullH * 0.25f -> {
                ControllerInputRouter.updateDockSplitBottomHeight(0)
                ControllerOverlayService.setOverlayVisible(this, false)
                statusTitle.text = "ĐANG Ở NỬA TRÊN — CẦN ĐẢO XUỐNG DƯỚI"
                statusBody.text = "Chạm thanh chia màu xám ở giữa 2 cửa sổ → chọn nút Đảo vị trí (↕) để đưa Tay cầm xuống nửa dưới và Game lên nửa trên!"
            }
            // Side-by-side (Left/Right) split -> ask user to switch split direction to Top/Bottom!
            else -> {
                ControllerInputRouter.updateDockSplitBottomHeight(0)
                ControllerOverlayService.setOverlayVisible(this, false)
                statusTitle.text = "ĐANG CHIA TRÁI / PHẢI"
                statusBody.text = "Chạm thanh chia ở giữa 2 cửa sổ → chọn biểu tượng xoay sang Chia Trên / Dưới. Ngay khi đổi xong, tay cầm sẽ tự hiện khớp nửa dưới!"
            }
        }
    }

    private fun getRealDisplaySize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = windowManager.maximumWindowMetrics.bounds
            b.width() to b.height()
        } else {
            @Suppress("DEPRECATION")
            val pt = Point()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealSize(pt)
            pt.x to pt.y
        }
    }

    private fun dp(value: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value.toFloat(),
        resources.displayMetrics
    ).toInt()

    private fun buildDockView(): LinearLayout {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // Pin setup UI in the TOP HALF so the bottom controller can NEVER overlap these buttons!
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            setBackgroundColor(0xFF08090C.toInt())
            setPadding(dp(24), dp(72), dp(24), dp(18))
        }

        statusTitle = TextView(this).apply {
            text = "ZFOLD8 CONTROLLER DOCK"
            setTextColor(0xFF00E5FF.toInt())
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        root.addView(statusTitle)

        statusBody = TextView(this).apply {
            text = "Đang chuẩn bị chia đôi màn hình..."
            setTextColor(0xFFCBD5E1.toInt())
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(16))
        }
        root.addView(statusBody)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

        btnRow.addView(makeActionBtn("Tự chia đôi + Launcher", 0xFF00E5FF.toInt(), 0xFF041016.toInt()) {
            attemptAutoSplitWithTopLauncher()
        })

        btnRow.addView(makeActionBtn("Bật tay cầm ngay", 0xFF1E293B.toInt(), Color.WHITE) {
            if (Settings.canDrawOverlays(this)) {
                ControllerOverlayService.start(this)
                ControllerOverlayService.setOverlayVisible(this, true)
            }
        })

        btnRow.addView(makeActionBtn("Tắt", 0xFF7F1D1D.toInt(), Color.WHITE) {
            ControllerOverlayService.stop(this)
            finish()
        })

        root.addView(btnRow)
        return root
    }

    private fun makeActionBtn(label: String, bgColor: Int, textColor: Int, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(textColor)
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                setColor(bgColor)
                cornerRadius = dp(12).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(4)
                marginEnd = dp(4)
            }
            setOnClickListener { onClick() }
        }
    }

    companion object {
        const val EXTRA_AUTO_SPLIT = "extra_auto_split"
    }
}
