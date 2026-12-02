package com.zfold8.controller.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Gamepad
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import com.zfold8.controller.data.PrefsRepository
import com.zfold8.controller.input.ControllerInputRouter
import com.zfold8.controller.input.GamepadImeService
import com.zfold8.controller.model.AbxyLayout
import com.zfold8.controller.model.ControllerConfig
import com.zfold8.controller.model.ControllerLayoutStyle
import com.zfold8.controller.model.FoldMetrics
import com.zfold8.controller.model.HapticLevel
import com.zfold8.controller.model.InputBackendMode
import com.zfold8.controller.model.LeftStickImeMapping
import com.zfold8.controller.model.OrientationLockMode
import com.zfold8.controller.model.RgbTheme
import com.zfold8.controller.model.VirtualDisplayStatus
import com.zfold8.controller.service.ControllerOverlayService
import com.zfold8.controller.service.FoldAccessibilityService
import com.zfold8.controller.shizuku.ShizukuGamepadManager
import com.zfold8.controller.shizuku.ShizukuHidState
import com.zfold8.controller.ui.view.DualScreenWingView
import com.zfold8.controller.ui.view.GamepadCanvasView
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* optional notification permission */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PrefsRepository.init(this)
        ShizukuGamepadManager.initListeners()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        // Track Z Fold 8 physical fold crease / display size in real time
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                WindowInfoTracker.getOrCreate(this@MainActivity)
                    .windowLayoutInfo(this@MainActivity)
                    .collect { info ->
                        val fold = info.displayFeatures
                            .filterIsInstance<FoldingFeature>()
                            .firstOrNull()
                        val dm = resources.displayMetrics
                        val hasHoriz = fold != null && fold.orientation == FoldingFeature.Orientation.HORIZONTAL
                        ControllerInputRouter.updateFoldMetrics(
                            FoldMetrics(
                                screenWidthPx = dm.widthPixels,
                                screenHeightPx = dm.heightPixels,
                                hasHorizontalHinge = hasHoriz,
                                hingeTopPx = if (hasHoriz) fold!!.bounds.top else 0,
                                hingeBottomPx = if (hasHoriz) fold!!.bounds.bottom else 0,
                                isHalfOpened = fold?.state == FoldingFeature.State.HALF_OPENED
                            )
                        )
                    }
            }
        }

        setContent {
            ZFold8Theme {
                MainDashboardScreen(
                    onLaunchHandheldMode = { autoSplit -> launchHandheldMode(autoSplit) },
                    onStartShizukuDualScreen = { launchShizukuDualScreen() },
                    onStopController = { ControllerOverlayService.stop(this) },
                    onOpenTouchEditor = {
                        if (!ControllerInputRouter.overlayRunning.value) {
                            launchHandheldMode(autoSplit = false)
                        }
                        startService(Intent(this, ControllerOverlayService::class.java).apply {
                            action = ControllerOverlayService.ACTION_TOGGLE_TOUCH_EDITOR
                        })
                    }
                )
            }
        }
    }

    private fun launchShizukuDualScreen() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Hãy cấp quyền Hiển thị trên ứng dụng khác trước", Toast.LENGTH_LONG).show()
            openOverlayPermissionSettings(this)
            return
        }
        val state = ShizukuGamepadManager.state.value
        if (state == ShizukuHidState.SHIZUKU_NOT_RUNNING) {
            val launch = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
            if (launch != null) {
                startActivity(launch)
                Toast.makeText(this, "Hãy nhấn Khởi chạy (Start) trong Shizuku rồi quay lại!", Toast.LENGTH_LONG).show()
            } else {
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=moe.shizuku.privileged.api")))
                }
            }
            return
        }
        if (state == ShizukuHidState.PERMISSION_NEEDED) {
            ShizukuGamepadManager.requestPermissionOrConnect(this) {
                startShizukuDualScreenService()
            }
            return
        }
        startShizukuDualScreenService()
    }

    private fun startShizukuDualScreenService() {
        PrefsRepository.updateConfig(this) {
            it.copy(
                layoutStyle = ControllerLayoutStyle.DUAL_SCREEN,
                passThroughSkin = false,
                inputMode = InputBackendMode.HARDWARE_HID
            )
        }
        ControllerOverlayService.startShizukuGamepadDualMode(this)
    }

    private fun launchHandheldMode(autoSplit: Boolean) {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Hãy cấp quyền Hiển thị trên ứng dụng khác trước", Toast.LENGTH_LONG).show()
            openOverlayPermissionSettings(this)
            return
        }

        if (autoSplit) {
            // Start service hidden first (locks orientation cleanly without covering DockActivity buttons!)
            // DockActivity automatically reveals the controller once split-screen Top/Bottom is active.
            ControllerOverlayService.start(this, startVisible = false)
            val dockIntent = Intent(this, DockActivity::class.java).apply {
                putExtra(DockActivity.EXTRA_AUTO_SPLIT, true)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            startActivity(dockIntent)
        } else {
            ControllerOverlayService.start(this, startVisible = true)
            val homeIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            startActivity(homeIntent)
        }
    }
}

private val BgDark = Color(0xFF090B10)
private val CardDark = Color(0xFF121622)
private val BorderDark = Color(0xFF232B3E)
private val CyanAccent = Color(0xFF00E5FF)
private val VioletAccent = Color(0xFF8B5CF6)
private val EmeraldOk = Color(0xFF22C55E)
private val AmberWarn = Color(0xFFF59E0B)

@Composable
private fun ZFold8Theme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = CyanAccent,
            secondary = VioletAccent,
            background = BgDark,
            surface = CardDark,
            onPrimary = Color.Black,
            onBackground = Color(0xFFF1F5F9),
            onSurface = Color(0xFFE2E8F0)
        ),
        content = content
    )
}

@Composable
private fun MainDashboardScreen(
    onLaunchHandheldMode: (Boolean) -> Unit,
    onStartShizukuDualScreen: () -> Unit,
    onStopController: () -> Unit,
    onOpenTouchEditor: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val config by PrefsRepository.config.collectAsState()
    val profiles by PrefsRepository.profiles.collectAsState()
    val overlayRunning by ControllerInputRouter.overlayRunning.collectAsState()
    val foldMetrics by ControllerInputRouter.foldMetrics.collectAsState()
    val telemetry by ControllerInputRouter.telemetry.collectAsState()
    val virtualDisplayStatus by ControllerInputRouter.virtualDisplayStatus.collectAsState()
    val shizukuState by ShizukuGamepadManager.state.collectAsState()
    val shizukuDetail by ShizukuGamepadManager.detailMessage.collectAsState()

    var selectedTab by remember { mutableIntStateOf(0) }

    // Enable live telemetry ONLY while the user is viewing the Tester tab (0% overhead during gaming!)
    DisposableEffect(selectedTab) {
        ControllerInputRouter.telemetryEnabled = (selectedTab == 1)
        onDispose { ControllerInputRouter.telemetryEnabled = false }
    }

    // Live permission checks refreshed on every resume
    var hasOverlay by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var hasAccessibility by remember { mutableStateOf(FoldAccessibilityService.isEnabledInSettings(context)) }
    var hasImeEnabled by remember { mutableStateOf(GamepadImeService.isEnabled(context)) }
    var isImeDefault by remember { mutableStateOf(GamepadImeService.isSelectedAsDefault(context)) }

    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasOverlay = Settings.canDrawOverlays(context)
                hasAccessibility = FoldAccessibilityService.isEnabledInSettings(context)
                hasImeEnabled = GamepadImeService.isEnabled(context)
                isImeDefault = GamepadImeService.isSelectedAsDefault(context)
                ShizukuGamepadManager.refreshStatus()
                val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                if (dm != null) {
                    ControllerInputRouter.updateVirtualDisplayStatus(
                        ControllerOverlayService.queryIndependentSecondaryDisplay(dm)
                    )
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    Scaffold(
        containerColor = BgDark,
        bottomBar = {
            NavigationBar(
                containerColor = Color(0xFF0E111B),
                tonalElevation = 0.dp
            ) {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { Icon(Icons.Default.SportsEsports, contentDescription = null) },
                    label = { Text("Máy chơi game") },
                    colors = NavigationBarItemDefaults.colors(
                        selectedIconColor = CyanAccent,
                        selectedTextColor = CyanAccent,
                        indicatorColor = Color(0xFF1A2336)
                    )
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { Icon(Icons.Default.Gamepad, contentDescription = null) },
                    label = { Text("Thử tay cầm") },
                    colors = NavigationBarItemDefaults.colors(
                        selectedIconColor = CyanAccent,
                        selectedTextColor = CyanAccent,
                        indicatorColor = Color(0xFF1A2336)
                    )
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    icon = { Icon(Icons.Default.Tune, contentDescription = null) },
                    label = { Text("Tùy chỉnh") },
                    colors = NavigationBarItemDefaults.colors(
                        selectedIconColor = CyanAccent,
                        selectedTextColor = CyanAccent,
                        indicatorColor = Color(0xFF1A2336)
                    )
                )
            }
        }
    ) { innerPadding ->
        when (selectedTab) {
            0 -> HubTab(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .statusBarsPadding(),
                config = config,
                profiles = profiles,
                overlayRunning = overlayRunning,
                foldMetrics = foldMetrics,
                hasOverlay = hasOverlay,
                hasAccessibility = hasAccessibility,
                hasImeEnabled = hasImeEnabled,
                isImeDefault = isImeDefault,
                virtualDisplayStatus = virtualDisplayStatus,
                shizukuState = shizukuState,
                shizukuDetail = shizukuDetail,
                onLaunchHandheldMode = onLaunchHandheldMode,
                onStartShizukuDualScreen = onStartShizukuDualScreen,
                onStopController = onStopController,
                onOpenTouchEditor = onOpenTouchEditor
            )
            1 -> LiveTesterTab(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .statusBarsPadding(),
                config = config,
                telemetry = telemetry
            )
            2 -> SettingsTab(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .statusBarsPadding(),
                config = config,
                shizukuState = shizukuState,
                shizukuDetail = shizukuDetail
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HubTab(
    modifier: Modifier,
    config: ControllerConfig,
    profiles: List<com.zfold8.controller.model.TouchMappingProfile>,
    overlayRunning: Boolean,
    foldMetrics: FoldMetrics,
    hasOverlay: Boolean,
    hasAccessibility: Boolean,
    hasImeEnabled: Boolean,
    isImeDefault: Boolean,
    virtualDisplayStatus: VirtualDisplayStatus,
    shizukuState: ShizukuHidState,
    shizukuDetail: String,
    onLaunchHandheldMode: (Boolean) -> Unit,
    onStartShizukuDualScreen: () -> Unit,
    onStopController: () -> Unit,
    onOpenTouchEditor: () -> Unit
) {
    val context = LocalContext.current

    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Header + Fold status chip
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column {
                Text(
                    text = "ZFold8 GamePad",
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
                Text(
                    text = "Nửa trên: Launcher & Game • Nửa dưới: Tay cầm RGB",
                    fontSize = 12.sp,
                    color = Color(0xFF94A3B8)
                )
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(16.dp))
                    .background(if (foldMetrics.hasHorizontalHinge) Color(0xFF0E332A) else Color(0xFF1A2133))
                    .border(
                        1.dp,
                        if (foldMetrics.hasHorizontalHinge) EmeraldOk else BorderDark,
                        RoundedCornerShape(16.dp)
                    )
                    .padding(horizontal = 10.dp, vertical = 6.dp)
            ) {
                Text(
                    text = if (foldMetrics.hasHorizontalHinge) "Nếp gập ngang ✓" else "${foldMetrics.screenWidthPx}×${foldMetrics.screenHeightPx}",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (foldMetrics.hasHorizontalHinge) EmeraldOk else CyanAccent
                )
            }
        }

        // Hero Launch Card
        Card(
            colors = CardDefaults.cardColors(containerColor = CardDark),
            border = BorderStroke(
                1.dp,
                Brush.linearGradient(listOf(CyanAccent.copy(alpha = 0.65f), VioletAccent.copy(alpha = 0.65f)))
            ),
            shape = RoundedCornerShape(20.dp)
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(if (overlayRunning) EmeraldOk else Color(0xFF64748B))
                    )
                    Text(
                        text = if (overlayRunning) "ĐANG CHẠY CHẾ ĐỘ MÁY CHƠI GAME" else "SẴN SÀNG KÍCH HOẠT",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (overlayRunning) EmeraldOk else CyanAccent
                    )
                }

                Text(
                    text = if (config.layoutStyle == ControllerLayoutStyle.DUAL_SCREEN) {
                        "Chế độ Màn hình phụ ở giữa: 2 cụm tay cầm Trái/Phải (ZL/L/R/ZR, Analog RGB, D-Pad, ABXY, L3/R3, +/-) kẹp 2 bên, chừa trống giữa 100% trong suốt & chạm xuyên cho màn hình phụ (Eden Duo, 3DS, DS, Wii U, bản đồ...)."
                    } else {
                        "Giữ Z Fold 8 ở chế độ dọc, chia đôi màn hình Trên / Dưới: nửa trên hiển thị full Launcher & game (tỉ lệ ngang fit trọn khung trên), nửa dưới là tay cầm ảo đầy đủ D-Pad, ABXY, L1/LT, R1/RT, Start, Pause, Menu, L3/R3 và 2 cần Analog RGB."
                    },
                    fontSize = 13.sp,
                    color = Color(0xFFCBD5E1),
                    lineHeight = 19.sp
                )

                // Quick 2-pill controller style switcher right in the Hero Card!
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    ControllerLayoutStyle.entries.forEach { style ->
                        val selected = config.layoutStyle == style
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (selected) Color(0xFF16324A) else Color(0xFF0D1019))
                                .border(1.dp, if (selected) CyanAccent else BorderDark, RoundedCornerShape(10.dp))
                                .clickable {
                                    PrefsRepository.updateConfig(context) { it.copy(layoutStyle = style) }
                                }
                                .padding(vertical = 10.dp, horizontal = 8.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = if (style == ControllerLayoutStyle.CLASSIC) "Tay cầm đầy đủ" else "Có Màn hình phụ",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (selected) CyanAccent else Color(0xFF94A3B8)
                            )
                        }
                    }
                }

                if (config.layoutStyle == ControllerLayoutStyle.DUAL_SCREEN) {
                    val shizukuReady = shizukuState == ShizukuHidState.CONNECTED
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xFF0D1426))
                            .border(
                                1.dp,
                                if (shizukuReady) EmeraldOk else VioletAccent.copy(alpha = 0.7f),
                                RoundedCornerShape(12.dp)
                            )
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = if (shizukuReady) {
                                "TAY CẦM PHẦN CỨNG ZFOLD8 PRO ĐÃ SẴN SÀNG ✓ (KHUNG GIỮA TRỐNG 100%)"
                            } else {
                                "CHẾ ĐỘ COMPANION CHUẨN CHO PEANUTS NATIVE (SHIZUKU)"
                            },
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (shizukuReady) EmeraldOk else VioletAccent
                        )
                        Text(
                            text = "Peanuts Native có sẵn chế độ Companion chia đôi trên 1 màn hình khi nhận tay cầm thật:\n" +
                                "1. Bấm nút bên dưới để bật Tay cầm phần cứng ZFold8 Pro (khung giữa để trống 100% không che).\n" +
                                "2. Trong Peanuts Native: Settings → Screens → bật \"Companion beside the game\" + vào mục Companion của game bấm Install.\n" +
                                "3. Vào game → mở menu trong game chọn \"Arrange screens\" để kéo màn Companion vào khít giữa 2 cánh tay cầm!\n" +
                                "Trạng thái Shizuku: $shizukuDetail",
                            fontSize = 11.sp,
                            color = Color(0xFFCBD5E1),
                            lineHeight = 16.sp
                        )
                        Button(
                            onClick = onStartShizukuDualScreen,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (shizukuReady) EmeraldOk else VioletAccent,
                                contentColor = if (shizukuReady) Color.Black else Color.White
                            )
                        ) {
                            Text(
                                text = when (shizukuState) {
                                    ShizukuHidState.SHIZUKU_NOT_RUNNING ->
                                        if (ShizukuGamepadManager.isShizukuInstalled(context)) "Mở Shizuku để kích hoạt (Bước 1)" else "Cài Shizuku (Bước 1)"
                                    ShizukuHidState.PERMISSION_NEEDED -> "Cấp quyền Shizuku & Bật Tay cầm thật"
                                    else -> "BẬT TAY CẦM PHẦN CỨNG + KHUNG GIỮA TRỐNG 100%"
                                },
                                fontWeight = FontWeight.Bold,
                                fontSize = 12.sp
                            )
                        }
                    }
                }

                // Pass-Through Skin Mode toggle for Peanut Native (0ms native touch straight to buttons underneath!)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (config.passThroughSkin) Color(0xFF0E2B1E) else Color(0xFF0D1019))
                        .border(
                            1.dp,
                            if (config.passThroughSkin) EmeraldOk else BorderDark,
                            RoundedCornerShape(12.dp)
                        )
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Skin xuyên chạm 0ms (Khuyên dùng cho Peanut Native)",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (config.passThroughSkin) EmeraldOk else Color.White
                        )
                        Text(
                            text = "Bấm xuyên thẳng qua tay cầm RGB xuống nút ảo của Peanut Native bên dưới — 0ms trễ, hết lỗi double chạm!",
                            fontSize = 11.sp,
                            color = Color(0xFF94A3B8),
                            lineHeight = 15.sp
                        )
                    }
                    Switch(
                        checked = config.passThroughSkin,
                        onCheckedChange = { checked ->
                            PrefsRepository.updateConfig(context) { it.copy(passThroughSkin = checked) }
                        },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.Black,
                            checkedTrackColor = EmeraldOk
                        )
                    )
                }

                if (!overlayRunning) {
                    val isDual = config.layoutStyle == ControllerLayoutStyle.DUAL_SCREEN
                    Button(
                        onClick = { onLaunchHandheldMode(!isDual) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = CyanAccent,
                            contentColor = Color(0xFF041016)
                        )
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (isDual) {
                                "BẬT TAY CẦM MÀN HÌNH PHỤ (DS / 3DS / EDEN DUO)"
                            } else {
                                "BẬT CHẾ ĐỘ MÁY CHƠI GAME (CHIA ĐÔI)"
                            },
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = 13.sp
                        )
                    }

                    OutlinedButton(
                        onClick = { onLaunchHandheldMode(isDual) },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, BorderDark)
                    ) {
                        Text(
                            text = if (isDual) {
                                "Bật kèm Chia đôi Trên / Dưới (nếu dùng app phụ riêng)"
                            } else {
                                "Chỉ bật tay cầm nổi nửa dưới (không chia đôi)"
                            },
                            color = Color(0xFFCBD5E1),
                            fontSize = 13.sp
                        )
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Button(
                            onClick = onOpenTouchEditor,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0284C7))
                        ) {
                            Icon(Icons.Default.TouchApp, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Chỉnh chạm", fontWeight = FontWeight.Bold)
                        }
                        Button(
                            onClick = onStopController,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFB91C1C))
                        ) {
                            Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Tắt tay cầm", fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }

        // Permissions Checklist Card
        Card(
            colors = CardDefaults.cardColors(containerColor = CardDark),
            border = BorderStroke(1.dp, BorderDark),
            shape = RoundedCornerShape(18.dp)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "Thiết lập quyền cần thiết",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )

                PermissionRow(
                    title = "1. Hiển thị trên ứng dụng khác (Bắt buộc)",
                    subtitle = "Hiển thị tay cầm RGB ở nửa dưới & khóa chiều dọc cho Z Fold 8",
                    granted = hasOverlay,
                    actionLabel = if (hasOverlay) "Đã bật" else "Cấp quyền",
                    onClick = { openOverlayPermissionSettings(context) }
                )

                PermissionRow(
                    title = "2. Dịch vụ Trợ năng (Bắt buộc cho Eden & Game — Không cần ADB/Root)",
                    subtitle = "Điều khiển đa điểm Eden (kể cả 2 cần Analog 360°) & tự chia đôi màn hình, không cần Wireless Debugging",
                    granted = hasAccessibility,
                    actionLabel = if (hasAccessibility) "Đã bật ✓" else "Bật ngay",
                    onClick = {
                        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    }
                )

                PermissionRow(
                    title = "3. Bàn phím Gamepad ảo (Tùy chọn cho giả lập cũ)",
                    subtitle = if (isImeDefault) {
                        "Đang chọn ZFold8 Virtual GamePad"
                    } else {
                        "Không bắt buộc với Eden — chỉ dùng nếu chơi giả lập cần phím bàn phím"
                    },
                    granted = hasImeEnabled && isImeDefault,
                    actionLabel = if (!hasImeEnabled) "Bật IME" else if (!isImeDefault) "Chọn IME" else "Đang dùng",
                    onClick = {
                        if (!hasImeEnabled) {
                            context.startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
                        } else {
                            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                            imm?.showInputMethodPicker()
                        }
                    }
                )
            }
        }

        // Input Mode & Touch Profile Card
        Card(
            colors = CardDefaults.cardColors(containerColor = CardDark),
            border = BorderStroke(1.dp, BorderDark),
            shape = RoundedCornerShape(18.dp)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "Phương thức điều khiển game",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )

                InputBackendMode.entries.forEach { mode ->
                    val selected = config.inputMode == mode
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (selected) Color(0xFF16253B) else Color(0xFF0D1019))
                            .border(1.dp, if (selected) CyanAccent else BorderDark, RoundedCornerShape(12.dp))
                            .clickable {
                                PrefsRepository.updateConfig(context) { it.copy(inputMode = mode) }
                            }
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = mode.titleVi,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 13.sp,
                                color = if (selected) CyanAccent else Color.White
                            )
                            Text(
                                text = mode.subtitleVi,
                                fontSize = 11.sp,
                                color = Color(0xFF94A3B8)
                            )
                        }
                    }
                }

                Spacer(Modifier.height(4.dp))
                Text(
                    text = "Profile vị trí chạm (nửa màn hình trên)",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFFCBD5E1)
                )

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    profiles.forEach { profile ->
                        val selected = config.activeProfileId == profile.id
                        FilterChip(
                            selected = selected,
                            onClick = {
                                PrefsRepository.updateConfig(context) { it.copy(activeProfileId = profile.id) }
                            },
                            label = { Text(profile.name, fontSize = 12.sp) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = Color(0xFF16324A),
                                selectedLabelColor = CyanAccent
                            )
                        )
                    }
                }
            }
        }

        // Quick Guide Card
        Card(
            colors = CardDefaults.cardColors(containerColor = Color(0xFF0E1320)),
            border = BorderStroke(1.dp, BorderDark),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = "Cách chơi Eden mượt 100% — KHÔNG cần Wireless Debugging / Root",
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp,
                    color = CyanAccent
                )
                Text(
                    text = "1. Bật quyền Hiển thị nổi + Dịch vụ Trợ năng ở trên, chọn Profile \"Eden (Switch)\" & chế độ \"Ánh xạ chạm đa điểm\".\n" +
                        "2. Mở game trong Eden ở nửa màn hình trên → bật Lớp phủ nút cảm ứng (Input Overlay) của Eden (tạm để độ mờ 50%).\n" +
                        "3. Giữ nút MENU (0.5s) trên tay cầm dưới → bấm \"Chỉnh chạm\" → kéo các nút (L-Stick, R-Stick, D-Pad, A/B/X/Y, ZL/L/R/ZR, +/-) khớp đè lên nút của Eden → bấm Lưu.\n" +
                        "4. Chỉnh Độ mờ (Opacity) lớp phủ trong Eden về 0% (ẩn hoàn toàn nút ảo trên màn hình game) → Xong! Chơi full màn hình trên sạch đẹp, điều khiển đa điểm & 2 cần Analog 360° cực mượt bằng tay cầm nửa dưới, khởi động lại máy vẫn dùng luôn!",
                    fontSize = 12.sp,
                    color = Color(0xFF94A3B8),
                    lineHeight = 18.sp
                )
            }
        }
    }
}

@Composable
private fun PermissionRow(
    title: String,
    subtitle: String,
    granted: Boolean,
    actionLabel: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFF0D1019))
            .border(1.dp, if (granted) EmeraldOk.copy(alpha = 0.4f) else BorderDark, RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Icon(
            imageVector = if (granted) Icons.Default.CheckCircle else Icons.Default.Warning,
            contentDescription = null,
            tint = if (granted) EmeraldOk else AmberWarn,
            modifier = Modifier.size(22.dp)
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
            Text(subtitle, fontSize = 11.sp, color = Color(0xFF94A3B8), lineHeight = 15.sp)
        }
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(if (granted) Color(0xFF103122) else Color(0xFF1D2C45))
                .padding(horizontal = 10.dp, vertical = 6.dp)
        ) {
            Text(
                text = actionLabel,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                color = if (granted) EmeraldOk else CyanAccent
            )
        }
    }
}

@Composable
private fun LiveTesterTab(
    modifier: Modifier,
    config: ControllerConfig,
    telemetry: com.zfold8.controller.model.ControllerTelemetry
) {
    val context = LocalContext.current

    Column(modifier = modifier) {
        // Top half simulates the Game Display + Live Telemetry HUD
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(Color(0xFF07090F))
                .padding(16.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "KIỂM TRA TAY CẦM TRỰC TIẾP (NỬA TRÊN MÔ PHỎNG MÀN HÌNH GAME)",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = CyanAccent
                )
                Text(
                    text = "Sự kiện gần nhất: ${telemetry.lastEventLabel}",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                TelemetryBox(
                    modifier = Modifier.weight(1f),
                    title = "Analog Trái",
                    value = "X: ${"%.2f".format(telemetry.leftStick.x)}\nY: ${"%.2f".format(telemetry.leftStick.y)}"
                )
                TelemetryBox(
                    modifier = Modifier.weight(1f),
                    title = "Analog Phải",
                    value = "X: ${"%.2f".format(telemetry.rightStick.x)}\nY: ${"%.2f".format(telemetry.rightStick.y)}"
                )
                TelemetryBox(
                    modifier = Modifier.weight(1f),
                    title = "Phím đang giữ",
                    value = if (telemetry.pressedButtons.isEmpty()) {
                        "—"
                    } else {
                        telemetry.pressedButtons.joinToString(" ") { it.displayLabel }
                    }
                )
            }

            Text(
                text = "Thử bấm đồng thời D-Pad / ABXY / LT-L1-R1-RT / Start / Pause / Menu và xoay 2 cần Analog RGB bên dưới!",
                fontSize = 11.sp,
                color = Color(0xFF64748B)
            )
        }

        // Bottom half renders either Classic full-width controller OR Dual-Screen Wings + Center Secondary Screen!
        if (config.layoutStyle == ControllerLayoutStyle.DUAL_SCREEN) {
            val centerWeight = config.centerWindowFraction.coerceIn(0.36f, 0.56f)
            val wingWeight = ((1f - centerWeight) * 0.5f).coerceAtLeast(0.20f)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) {
                AndroidView(
                    modifier = Modifier
                        .weight(wingWeight)
                        .fillMaxSize(),
                    factory = { ctx ->
                        DualScreenWingView(ctx, DualScreenWingView.WingSide.LEFT).apply {
                            dispatchToSystem = false
                            applyConfig(config)
                            onMenuLongPress = {
                                Toast.makeText(context, "MENU giữ 0.5s: Mở thanh điều khiển nhanh!", Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                    update = { it.applyConfig(config) }
                )
                Box(
                    modifier = Modifier
                        .weight(centerWeight)
                        .fillMaxSize()
                        .background(Color(0xFF0C1220))
                        .border(1.dp, CyanAccent.copy(alpha = 0.35f)),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.padding(12.dp)
                    ) {
                        Text(
                            text = "MÀN HÌNH PHỤ\n(TRONG SUỐT 100%)",
                            color = CyanAccent,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "Chạm trực tiếp vào bản đồ / menu / cảm ứng DS, 3DS, Eden Duo, Wii U",
                            color = Color(0xFF94A3B8),
                            fontSize = 10.sp
                        )
                    }
                }
                AndroidView(
                    modifier = Modifier
                        .weight(wingWeight)
                        .fillMaxSize(),
                    factory = { ctx ->
                        DualScreenWingView(ctx, DualScreenWingView.WingSide.RIGHT).apply {
                            dispatchToSystem = false
                            applyConfig(config)
                            onMenuLongPress = {
                                Toast.makeText(context, "MENU giữ 0.5s: Mở thanh điều khiển nhanh!", Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                    update = { it.applyConfig(config) }
                )
            }
        } else {
            AndroidView(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                factory = { ctx ->
                    GamepadCanvasView(ctx).apply {
                        dispatchToSystem = false // Local test mode inside app
                        applyConfig(config)
                        onMenuLongPress = {
                            Toast.makeText(context, "MENU giữ 0.5s: Mở thanh điều khiển nhanh khi đang chạy nền!", Toast.LENGTH_SHORT).show()
                        }
                    }
                },
                update = { view ->
                    view.applyConfig(config)
                }
            )
        }
    }
}

@Composable
private fun TelemetryBox(modifier: Modifier, title: String, value: String) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(CardDark)
            .border(1.dp, BorderDark, RoundedCornerShape(12.dp))
            .padding(10.dp)
    ) {
        Text(title, fontSize = 11.sp, color = Color(0xFF94A3B8))
        Spacer(Modifier.height(4.dp))
        Text(value, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color.White)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SettingsTab(
    modifier: Modifier,
    config: ControllerConfig,
    shizukuState: ShizukuHidState,
    shizukuDetail: String
) {
    val context = LocalContext.current

    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Icons.Default.Settings, contentDescription = null, tint = CyanAccent)
            Text("Tùy chỉnh Tay cầm ZFold8", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Color.White)
        }

        // Display & Fold Alignment
        Card(
            colors = CardDefaults.cardColors(containerColor = CardDark),
            border = BorderStroke(1.dp, BorderDark),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Màn hình & Nếp gập Z Fold 8", fontWeight = FontWeight.Bold, color = Color.White)

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Hướng khóa màn hình Z Fold 8",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White
                    )
                    Text(
                        text = "Mặc định xoay ngược 180° (Dọc ngược) để cầm tay cầm nửa dưới thoải mái, không bị game tự xoay ngang cả máy",
                        fontSize = 11.sp,
                        color = Color(0xFF94A3B8),
                        lineHeight = 15.sp
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        OrientationLockMode.entries.forEach { mode ->
                            FilterChip(
                                selected = config.orientationMode == mode,
                                onClick = {
                                    PrefsRepository.updateConfig(context) { it.copy(orientationMode = mode) }
                                },
                                label = { Text(mode.titleVi, fontSize = 12.sp) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = Color(0xFF16324A),
                                    selectedLabelColor = CyanAccent
                                )
                            )
                        }
                    }
                }

                ToggleRow(
                    title = "Tự động căn theo nếp gập ngang (Flex Mode)",
                    subtitle = "Chỉ bật nếu bạn muốn gập máy theo phương ngang; khi cầm dọc hãy tắt để chia chuẩn theo tỷ lệ bên dưới",
                    checked = config.autoAlignHinge,
                    onCheckedChange = { checked ->
                        PrefsRepository.updateConfig(context) { it.copy(autoAlignHinge = checked) }
                    }
                )

                Column {
                    Text(
                        text = "Tỷ lệ chiều cao nửa tay cầm: ${(config.bottomHeightFraction * 100).roundToInt()}%",
                        fontSize = 13.sp,
                        color = Color(0xFFCBD5E1)
                    )
                    Slider(
                        value = config.bottomHeightFraction,
                        onValueChange = { v ->
                            PrefsRepository.updateConfig(context) { it.copy(bottomHeightFraction = v) }
                        },
                        valueRange = 0.40f..0.60f,
                        colors = SliderDefaults.colors(thumbColor = CyanAccent, activeTrackColor = CyanAccent)
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Kiểu hiển thị tay cầm", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        ControllerLayoutStyle.entries.forEach { style ->
                            FilterChip(
                                selected = config.layoutStyle == style,
                                onClick = { PrefsRepository.updateConfig(context) { it.copy(layoutStyle = style) } },
                                label = { Text(style.titleVi, fontSize = 12.sp) }
                            )
                        }
                    }
                }

                if (config.layoutStyle == ControllerLayoutStyle.DUAL_SCREEN) {
                    Column {
                        Text(
                            text = "Độ rộng khung Màn hình phụ ở giữa: ${(config.centerWindowFraction * 100).roundToInt()}%",
                            fontSize = 13.sp,
                            color = CyanAccent
                        )
                        Slider(
                            value = config.centerWindowFraction,
                            onValueChange = { v ->
                                PrefsRepository.updateConfig(context) { it.copy(centerWindowFraction = v) }
                            },
                            valueRange = 0.36f..0.56f,
                            colors = SliderDefaults.colors(thumbColor = CyanAccent, activeTrackColor = CyanAccent)
                        )
                    }
                }

                Column {
                    Text(
                        text = "Độ đậm tay cầm khi chơi: ${(config.controllerAlpha * 100).roundToInt()}%",
                        fontSize = 13.sp,
                        color = Color(0xFFCBD5E1)
                    )
                    Slider(
                        value = config.controllerAlpha,
                        onValueChange = { v ->
                            PrefsRepository.updateConfig(context) { it.copy(controllerAlpha = v) }
                        },
                        valueRange = 0.20f..1.0f,
                        colors = SliderDefaults.colors(thumbColor = CyanAccent, activeTrackColor = CyanAccent)
                    )
                }
            }
        }

        // RGB & Visuals
        Card(
            colors = CardDefaults.cardColors(containerColor = CardDark),
            border = BorderStroke(1.dp, BorderDark),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Đèn RGB & Bố cục phím", fontWeight = FontWeight.Bold, color = Color.White)

                Text("Hiệu ứng vòng LED 2 cần Analog", fontSize = 12.sp, color = Color(0xFF94A3B8))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    RgbTheme.entries.forEach { theme ->
                        FilterChip(
                            selected = config.rgbTheme == theme,
                            onClick = { PrefsRepository.updateConfig(context) { it.copy(rgbTheme = theme) } },
                            label = { Text(theme.titleVi, fontSize = 12.sp) }
                        )
                    }
                }

                ToggleRow(
                    title = "RGB xoay động liên tục (Tắt để chơi game siêu mượt)",
                    subtitle = "Khi tắt: vòng RGB vẫn phát sáng đẹp nhưng 0% GPU/CPU nền — tối ưu cho giả lập nặng như Eden",
                    checked = config.animateRgb,
                    onCheckedChange = { checked ->
                        PrefsRepository.updateConfig(context) { it.copy(animateRgb = checked) }
                    }
                )

                Text("Bố cục phím ABXY", fontSize = 12.sp, color = Color(0xFF94A3B8))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AbxyLayout.entries.forEach { layout ->
                        FilterChip(
                            selected = config.abxyLayout == layout,
                            onClick = { PrefsRepository.updateConfig(context) { it.copy(abxyLayout = layout) } },
                            label = { Text(layout.titleVi, fontSize = 12.sp) }
                        )
                    }
                }
            }
        }

        // Haptics & Analog tuning
        Card(
            colors = CardDefaults.cardColors(containerColor = CardDark),
            border = BorderStroke(1.dp, BorderDark),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Rung phản hồi & Độ nhạy Analog", fontWeight = FontWeight.Bold, color = Color.White)

                Text("Cường độ rung khi bấm phím", fontSize = 12.sp, color = Color(0xFF94A3B8))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HapticLevel.entries.forEach { level ->
                        FilterChip(
                            selected = config.hapticLevel == level,
                            onClick = { PrefsRepository.updateConfig(context) { it.copy(hapticLevel = level) } },
                            label = { Text(level.titleVi, fontSize = 12.sp) }
                        )
                    }
                }

                Text("Ánh xạ cần Analog trái khi dùng chế độ Gamepad IME", fontSize = 12.sp, color = Color(0xFF94A3B8))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LeftStickImeMapping.entries.forEach { mapping ->
                        FilterChip(
                            selected = config.leftStickImeMapping == mapping,
                            onClick = { PrefsRepository.updateConfig(context) { it.copy(leftStickImeMapping = mapping) } },
                            label = { Text(mapping.titleVi, fontSize = 12.sp) }
                        )
                    }
                }

                Column {
                    Text(
                        text = "Vùng chết (Deadzone) cần Analog: ${(config.stickDeadzone * 100).roundToInt()}%",
                        fontSize = 13.sp,
                        color = Color(0xFFCBD5E1)
                    )
                    Slider(
                        value = config.stickDeadzone,
                        onValueChange = { v ->
                            PrefsRepository.updateConfig(context) { it.copy(stickDeadzone = v) }
                        },
                        valueRange = 0.04f..0.30f,
                        colors = SliderDefaults.colors(thumbColor = CyanAccent, activeTrackColor = CyanAccent)
                    )
                }
            }
        }

        // Optional Advanced Shizuku HID Card (NOT required for normal usage!)
        Card(
            colors = CardDefaults.cardColors(containerColor = CardDark),
            border = BorderStroke(1.dp, BorderDark),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Nâng cao (Không bắt buộc): Shizuku HID", fontWeight = FontWeight.Bold, color = Color.White)
                PermissionRow(
                    title = "Tay cầm phần cứng ảo (/dev/uhid)",
                    subtitle = shizukuDetail,
                    granted = shizukuState == ShizukuHidState.CONNECTED,
                    actionLabel = when (shizukuState) {
                        ShizukuHidState.CONNECTED -> "Đã kết nối"
                        ShizukuHidState.CONNECTING -> "Đang tạo..."
                        ShizukuHidState.PERMISSION_NEEDED -> "Cấp quyền"
                        ShizukuHidState.ERROR -> "Thử lại"
                        ShizukuHidState.SHIZUKU_NOT_RUNNING -> "Mở Shizuku"
                    },
                    onClick = {
                        if (shizukuState == ShizukuHidState.SHIZUKU_NOT_RUNNING) {
                            val launch = context.packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
                            if (launch != null) {
                                context.startActivity(launch)
                            } else {
                                runCatching {
                                    context.startActivity(
                                        Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=moe.shizuku.privileged.api"))
                                    )
                                }
                            }
                        } else {
                            ShizukuGamepadManager.requestPermissionOrConnect(context)
                        }
                    }
                )
            }
        }
    }
}

@Composable
private fun ToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
            Text(subtitle, fontSize = 11.sp, color = Color(0xFF94A3B8), lineHeight = 15.sp)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.Black,
                checkedTrackColor = CyanAccent
            )
        )
    }
}

private fun openOverlayPermissionSettings(context: Context) {
    val intent = Intent(
        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
        Uri.parse("package:${context.packageName}")
    )
    context.startActivity(intent)
}
