package com.zfold8.controller.model

import android.content.pm.ActivityInfo
import android.view.KeyEvent

enum class GamepadButton(
    val displayLabel: String,
    val keyCode: Int
) {
    DPAD_UP("↑", KeyEvent.KEYCODE_DPAD_UP),
    DPAD_DOWN("↓", KeyEvent.KEYCODE_DPAD_DOWN),
    DPAD_LEFT("←", KeyEvent.KEYCODE_DPAD_LEFT),
    DPAD_RIGHT("→", KeyEvent.KEYCODE_DPAD_RIGHT),

    A("A", KeyEvent.KEYCODE_BUTTON_A),
    B("B", KeyEvent.KEYCODE_BUTTON_B),
    X("X", KeyEvent.KEYCODE_BUTTON_X),
    Y("Y", KeyEvent.KEYCODE_BUTTON_Y),

    L1("L1", KeyEvent.KEYCODE_BUTTON_L1),
    LT("LT", KeyEvent.KEYCODE_BUTTON_L2),
    R1("R1", KeyEvent.KEYCODE_BUTTON_R1),
    RT("RT", KeyEvent.KEYCODE_BUTTON_R2),

    START("START", KeyEvent.KEYCODE_BUTTON_START),
    PAUSE("PAUSE", KeyEvent.KEYCODE_BUTTON_SELECT),
    MENU("MENU", KeyEvent.KEYCODE_BUTTON_MODE),

    L3("L3", KeyEvent.KEYCODE_BUTTON_THUMBL),
    R3("R3", KeyEvent.KEYCODE_BUTTON_THUMBR)
}

enum class StickId {
    LEFT, RIGHT
}

enum class InputBackendMode(val titleVi: String, val subtitleVi: String) {
    TOUCH_MAPPER(
        "Ánh xạ chạm đa điểm (Khuyên dùng — Không cần ADB/Root)",
        "Điều khiển trực tiếp Eden (lớp phủ ẩn 0%) & mọi game mobile bằng Trợ năng, không cần Wireless Debugging"
    ),
    HYBRID(
        "Tự động (Chạm + Gamepad IME)",
        "Kết hợp ánh xạ chạm đa điểm cho Eden/Game mobile và gửi phím IME"
    ),
    GAMEPAD_IME(
        "Gamepad IME (Bàn phím ảo)",
        "Gửi KeyEvent qua bàn phím ảo cho một số giả lập hỗ trợ bàn phím"
    ),
    HARDWARE_HID(
        "Tay cầm phần cứng Shizuku (Nâng cao)",
        "Tùy chọn nâng cao cần Shizuku / Wireless Debugging để đăng ký tay cầm phần cứng"
    )
}

enum class RgbTheme(val titleVi: String) {
    RAINBOW("RGB Cầu vồng"),
    CYBER_CYAN("Xanh Cyber"),
    NEON_VIOLET("Tím Neon"),
    FIRE_AMBER("Cam Racing"),
    STEALTH("Tối giản")
}

enum class AbxyLayout(val titleVi: String) {
    XBOX("Xbox (A dưới / B phải)"),
    NINTENDO("Nintendo (B dưới / A phải)")
}

enum class LeftStickImeMapping(val titleVi: String) {
    DPAD("D-Pad (↑↓←→)"),
    WASD("Bàn phím WASD")
}

enum class HapticLevel(val titleVi: String, val durationMs: Long, val amplitude: Int) {
    OFF("Tắt", 0L, 0),
    LIGHT("Nhẹ", 8L, 70),
    CRISP("Rõ nét", 14L, 145),
    STRONG("Mạnh", 22L, 230)
}

enum class OrientationLockMode(val titleVi: String, val shortVi: String, val activityOrientation: Int) {
    REVERSE_PORTRAIT("Dọc ngược 180°", "Ngược 180°", ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT),
    PORTRAIT("Dọc xuôi 0°", "Dọc 0°", ActivityInfo.SCREEN_ORIENTATION_PORTRAIT),
    SENSOR_PORTRAIT("Tự xoay dọc (0°/180°)", "Tự dọc", ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT),
    OFF("Không khóa", "Tự do", ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED)
}

enum class ControllerLayoutStyle(val titleVi: String, val shortVi: String) {
    CLASSIC("Tay cầm đầy đủ (Nửa dưới)", "Đầy đủ"),
    DUAL_SCREEN("Màn hình phụ ở giữa (DS/3DS/Eden Duo)", "Màn phụ")
}

data class StickState(
    val x: Float = 0f, // -1f .. +1f
    val y: Float = 0f  // -1f .. +1f (down is positive)
) {
    val magnitude: Float get() = kotlin.math.hypot(x.toDouble(), y.toDouble()).toFloat().coerceIn(0f, 1f)
}

data class ControllerTelemetry(
    val pressedButtons: Set<GamepadButton> = emptySet(),
    val leftStick: StickState = StickState(),
    val rightStick: StickState = StickState(),
    val ltValue: Float = 0f,
    val rtValue: Float = 0f,
    val lastEventLabel: String = "Sẵn sàng"
)

data class FoldMetrics(
    val screenWidthPx: Int = 0,
    val screenHeightPx: Int = 0,
    val hasHorizontalHinge: Boolean = false,
    val hingeTopPx: Int = 0,
    val hingeBottomPx: Int = 0,
    val isHalfOpened: Boolean = false
)

/**
 * Normalized (0f..1f) touch coordinate inside the TOP HALF (game display area) of the screen.
 */
data class TouchTarget(
    val id: String,          // GamepadButton.name or "L_STICK" / "R_STICK"
    val label: String,
    val normX: Float,        // 0f..1f across top-half width
    val normY: Float,        // 0f..1f across top-half height
    val isStick: Boolean = false,
    val stickRadiusNorm: Float = 0.14f, // drag radius relative to top-half min dimension
    val enabled: Boolean = true
)

data class TouchMappingProfile(
    val id: String,
    val name: String,
    val targets: List<TouchTarget>
)

data class VirtualDisplayStatus(
    val active: Boolean = false,
    val displayId: Int = -1,
    val widthPx: Int = 0,
    val heightPx: Int = 0,
    val message: String = "Bật \"Mô phỏng màn hình phụ\" trong Tùy chọn nhà phát triển để tạo màn hình thứ 2 độc lập cho Peanut Native / Eden Duo"
)

data class ControllerConfig(
    val inputMode: InputBackendMode = InputBackendMode.TOUCH_MAPPER,
    val layoutStyle: ControllerLayoutStyle = ControllerLayoutStyle.CLASSIC,
    val passThroughSkin: Boolean = false,    // When ON: controller is visual skin only (0ms native touch directly into Peanut Native buttons underneath!)
    val centerWindowFraction: Float = 0.46f, // 0.36f .. 0.56f center secondary display width in DUAL_SCREEN mode
    val controllerAlpha: Float = 1.0f,       // 0.20f .. 1.0f normal controller opacity
    val rgbTheme: RgbTheme = RgbTheme.RAINBOW,
    val animateRgb: Boolean = false, // Static vivid RGB by default = 0% idle GPU overhead during gaming!
    val abxyLayout: AbxyLayout = AbxyLayout.NINTENDO,
    val leftStickImeMapping: LeftStickImeMapping = LeftStickImeMapping.DPAD,
    val hapticLevel: HapticLevel = HapticLevel.CRISP,
    val orientationMode: OrientationLockMode = OrientationLockMode.REVERSE_PORTRAIT,
    val autoAlignHinge: Boolean = false,
    val bottomHeightFraction: Float = 0.50f, // 0.40f .. 0.60f
    val stickDeadzone: Float = 0.12f,
    val activeProfileId: String = "eden"
)
