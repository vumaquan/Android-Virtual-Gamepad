# Android Virtual Gamepad (ZFold8 GamePad)

A lightweight, high-performance virtual handheld controller for **Samsung Galaxy Z Fold** and foldable Android devices that turns the bottom half of the unfolded screen into a full-featured RGB gamepad while keeping the top half for games, emulators, or a split-screen launcher.

> **Download APK:** Grab the latest signed release APK from the **[Releases](https://github.com/vumaquan/Android-Virtual-Gamepad/releases)** tab (`ZFold8GamePad-v2.7.0.apk`, ~2.2 MB).

---

## Features

- **Full Handheld Controls**:
  - 8-way D-Pad (with crisp 60° cardinal zones & 30° diagonal corners)
  - ABXY face cluster (switchable Nintendo / Xbox layout)
  - Dual RGB-illuminated Analog Joysticks (`L` / `R`) + dedicated **`L3` / `R3`** buttons (plus double-tap on sticks)
  - Shoulder & Trigger controls: **`LT (ZL)`**, **`L1 (L)`**, **`R1 (R)`**, **`RT (ZR)`**
  - **`PAUSE (-)`**, **`START (+)`**, and **`MENU`** (short tap = Menu/Home, 0.5s long-press = floating Quick Control Bar)
- **Two Controller Layouts**:
  1. **Classic Full-Width Handheld**: Matte obsidian gamepad across the bottom half, paired with a lightweight **Top-Half Landscape Game & App Launcher** (`TopLauncherActivity`) + **Split-Screen Dock** (`DockActivity`) that auto-snaps pixel-perfect to One UI's split divider.
  2. **Dual-Screen Wings (`Có Màn hình phụ`)**: Two independent Left & Right overlay windows leaving the **center 100% open & natively touch-through** — engineered for **Peanuts Native (`Companion beside the game`)**, **Eden Duo**, **Nintendo 3DS (Azahar/Citra)**, **DS (MelonDS/DraStic)**, and **Wii U (Cemu)**.
- **Multiple Input Backends (No Root Required)**:
  - **Hardware Virtual Gamepad via Shizuku (`/dev/uhid`)**: Registers a real system HID controller (`ZFold8 Pro Controller`) with full 360° dual analog axes, 8-way hat D-pad, and analog triggers — natively recognized by **Peanuts Native**, **Eden**, **PPSSPP**, **NetherSX2**, **RetroArch**, **Dolphin**, and controller-enabled Android games.
  - **Low-Latency Multi-Touch Mapper (`AccessibilityService`)**: 16ms adaptive multi-touch gesture engine with full-screen drag-and-drop Touch Map Editor (auto-translucent controller while editing + 5 built-in profiles: *Eden/Peanut, Racing, Action/ARPG, FPS, MOBA*).
  - **Pass-Through Skin Mode (`Skin xuyên chạm 0ms`)**: Renders the RGB controller as a visual skin (`FLAG_NOT_TOUCHABLE`) so touches pass straight through at 0ms latency to an app's own native touch overlay underneath.
  - **Gamepad IME (`InputMethodService`)**: Standard Android `KeyEvent` fallback for keyboard-compatible emulators.
- **Ultra-Lightweight Performance for Heavy Emulation**:
  - Entire static controller chassis, wells, and vivid RGB halos are pre-rendered once into a cached `Bitmap` (`0%` idle GPU/CPU redraws, zero `onDraw()` allocations).
  - Zero-allocation bitmask input routing during gameplay.
- **Ergonomics & Quick Controls**:
  - Draggable 1-tap **`⌄ Ẩn` / `🎮 Hiện`** edge toggle button (keeps Shizuku HID connection alive while hidden).
  - Orientation lock modes: **Reverse Portrait 180°** (default), Portrait 0°, Sensor Portrait, or Unlocked.
  - Customizable RGB themes, haptic click strength, controller opacity, center secondary window width, and analog stick deadzone.

---

## Quick Setup for Peanuts Native Dual-Screen Companion

1. Start **Shizuku** (via Wireless Debugging or USB) and grant permission to **ZFold8 GamePad**.
2. In **ZFold8 GamePad**, select **`Có Màn hình phụ`** → tap **`BẬT TAY CẦM PHẦN CỨNG + KHUNG GIỮA TRỐNG 100%`**.
3. In **Peanuts Native**:
   - Enable **Settings → Screens → `Companion beside the game`**.
   - Install the game's `.dsmod` companion under the game's **Companion** section.
4. Launch your game — Peanuts Native automatically renders the 16:9 game on top and the interactive touchable Companion right in the open center gap between the Left & Right controller wings (use Peanuts Native's in-game **`Arrange screens`** to fine-tune the fit).

---

## Building from Source

### Requirements
- JDK 17+ (e.g., Android Studio JBR)
- Android SDK Platform 34 (`compileSdk = 34`, `minSdk = 28`)

### Build Commands
```bash
# Debug APK
./gradlew assembleDebug

# Minified Release APK (uses debug keystore automatically unless keystore.properties is provided)
./gradlew assembleRelease
```

Optional release signing via `keystore.properties` (gitignored):
```properties
storeFile=your-release.jks
storePassword=***
keyAlias=***
keyPassword=***
```

---

## License

MIT License — see [LICENSE](LICENSE).
