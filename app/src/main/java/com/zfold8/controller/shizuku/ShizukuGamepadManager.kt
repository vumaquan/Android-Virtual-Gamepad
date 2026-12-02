package com.zfold8.controller.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.InputDevice
import android.view.Surface
import com.zfold8.controller.BuildConfig
import com.zfold8.controller.model.GamepadButton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import rikka.shizuku.Shizuku
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

enum class ShizukuHidState(val labelVi: String) {
    SHIZUKU_NOT_RUNNING("Chưa bật Shizuku"),
    PERMISSION_NEEDED("Cần cấp quyền Shizuku"),
    CONNECTING("Đang kết nối Shizuku..."),
    CONNECTED("Đã kết nối Shizuku ✓"),
    ERROR("Lỗi Shizuku")
}

/**
 * Unified Shizuku manager powering BOTH:
 *  1) Hardware Virtual Gamepad (/dev/uhid "ZFold8 Pro Controller")
 *  2) Independent, Non-Mirroring, Touchable Secondary Display ("AYN Thor Secondary")
 *     via com.android.shell VirtualDisplay + multi-display touch injection!
 */
object ShizukuGamepadManager {

    const val REQUEST_CODE_SHIZUKU = 8089
    const val VIRTUAL_DEVICE_NAME = "ZFold8 Pro Controller"

    private val _state = MutableStateFlow(ShizukuHidState.SHIZUKU_NOT_RUNNING)
    val state: StateFlow<ShizukuHidState> = _state.asStateFlow()

    private val _detailMessage = MutableStateFlow("Bật Shizuku (Wireless Debugging / USB) để tạo Màn hình phụ độc lập & Tay cầm phần cứng cho Peanut Native / Eden")
    val detailMessage: StateFlow<String> = _detailMessage.asStateFlow()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "zfold8-shizuku-io").apply { isDaemon = true }
    }

    @Volatile
    private var remoteService: IVirtualHidService? = null

    @Volatile
    private var isBound = false

    @Volatile
    private var listenersRegistered = false

    @Volatile
    private var autoStartGamepadOnBind = false

    @Volatile
    private var onServiceReadyCallback: ((IVirtualHidService) -> Unit)? = null

    // Shared mutable controller state (zero allocations on update)
    private val reportLock = Any()
    private var currentButtonMask = 0
    private var leftX = 0f
    private var leftY = 0f
    private var rightX = 0f
    private var rightY = 0f
    private val reportBytes = ByteArray(10)
    private val sendQueued = AtomicBoolean(false)

    private val userServiceArgs: Shizuku.UserServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(BuildConfig.APPLICATION_ID, VirtualHidUserService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("virtual_hid")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener { refreshStatus() }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        remoteService = null
        isBound = false
        _state.value = ShizukuHidState.SHIZUKU_NOT_RUNNING
        _detailMessage.value = "Shizuku đã dừng. Hãy mở Shizuku để kích hoạt lại."
    }

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == REQUEST_CODE_SHIZUKU) {
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                connectAndStart(startGamepad = true)
            } else {
                _state.value = ShizukuHidState.PERMISSION_NEEDED
                _detailMessage.value = "Bạn chưa cấp quyền Shizuku cho ZFold8 GamePad."
            }
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (binder == null || !binder.pingBinder()) {
                _state.value = ShizukuHidState.ERROR
                _detailMessage.value = "Không nhận được Binder từ Shizuku UserService."
                return
            }
            val svc = IVirtualHidService.Stub.asInterface(binder)
            remoteService = svc
            isBound = true

            ioExecutor.execute {
                var ok = true
                if (autoStartGamepadOnBind) {
                    ok = runCatching { svc.startGamepad() }.getOrDefault(false)
                }
                if (ok) {
                    val hasPad = isVirtualDeviceRegisteredInAndroid()
                    _state.value = ShizukuHidState.CONNECTED
                    _detailMessage.value = if (hasPad) {
                        "Đã tạo tay cầm phần cứng \"$VIRTUAL_DEVICE_NAME\" ✓ & sẵn sàng Màn hình phụ độc lập!"
                    } else {
                        "Đã kết nối Shizuku ✓ — Sẵn sàng tạo Màn hình phụ độc lập & Tay cầm phần cứng"
                    }
                    val cb = onServiceReadyCallback
                    onServiceReadyCallback = null
                    if (cb != null) {
                        mainHandler.post { cb(svc) }
                    }
                } else {
                    val err = runCatching { svc.lastError }.getOrNull().orEmpty()
                    _state.value = ShizukuHidState.ERROR
                    _detailMessage.value = err.ifEmpty { "Không thể mở /dev/uhid trên thiết bị này" }
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            remoteService = null
            isBound = false
            refreshStatus()
        }
    }

    fun initListeners() {
        if (listenersRegistered) return
        synchronized(this) {
            if (listenersRegistered) return
            runCatching {
                Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
                Shizuku.addBinderDeadListener(binderDeadListener)
                Shizuku.addRequestPermissionResultListener(permissionResultListener)
                listenersRegistered = true
            }
        }
        refreshStatus()
    }

    fun refreshStatus() {
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!alive) {
            _state.value = ShizukuHidState.SHIZUKU_NOT_RUNNING
            _detailMessage.value = "Cài & bật Shizuku (Wireless Debugging / USB) để tạo Màn hình phụ độc lập (không phản chiếu) & Tay cầm thật cho Peanut Native"
            return
        }
        val granted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

        if (!granted) {
            _state.value = ShizukuHidState.PERMISSION_NEEDED
            _detailMessage.value = "Shizuku đang chạy! Nhấn để cấp quyền cho ZFold8 GamePad."
            return
        }

        if (remoteService != null && isBound) {
            _state.value = ShizukuHidState.CONNECTED
            _detailMessage.value = if (isVirtualDeviceRegisteredInAndroid()) {
                "Đã kết nối Shizuku & Tay cầm \"$VIRTUAL_DEVICE_NAME\" ✓"
            } else {
                "Đã kết nối Shizuku ✓ — Sẵn sàng Màn hình phụ độc lập"
            }
        } else if (_state.value != ShizukuHidState.CONNECTING) {
            connectAndStart(startGamepad = true)
        }
    }

    fun requestPermissionOrConnect(context: Context, onReady: ((IVirtualHidService) -> Unit)? = null): Boolean {
        initListeners()
        if (onReady != null) onServiceReadyCallback = onReady
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!alive) {
            _state.value = ShizukuHidState.SHIZUKU_NOT_RUNNING
            return false
        }
        val granted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

        if (!granted) {
            runCatching { Shizuku.requestPermission(REQUEST_CODE_SHIZUKU) }
            return true
        }
        connectAndStart(startGamepad = true)
        return true
    }

    fun connectAndStart(startGamepad: Boolean = true, onReady: ((IVirtualHidService) -> Unit)? = null) {
        if (onReady != null) onServiceReadyCallback = onReady
        autoStartGamepadOnBind = startGamepad

        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!alive) {
            _state.value = ShizukuHidState.SHIZUKU_NOT_RUNNING
            return
        }
        val granted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (!granted) {
            _state.value = ShizukuHidState.PERMISSION_NEEDED
            return
        }

        val existing = remoteService
        if (existing != null && isBound) {
            ioExecutor.execute {
                if (startGamepad && runCatching { !existing.isRunning }.getOrDefault(true)) {
                    runCatching { existing.startGamepad() }
                }
                _state.value = ShizukuHidState.CONNECTED
                val cb = onServiceReadyCallback
                onServiceReadyCallback = null
                if (cb != null) mainHandler.post { cb(existing) }
            }
            return
        }

        _state.value = ShizukuHidState.CONNECTING
        _detailMessage.value = "Đang kết nối Shizuku UserService..."
        runCatching {
            Shizuku.bindUserService(userServiceArgs, serviceConnection)
        }.onFailure { t ->
            _state.value = ShizukuHidState.ERROR
            _detailMessage.value = t.message ?: "Lỗi bindUserService Shizuku"
        }
    }

    // ---- Independent Secondary Display controls via Shizuku ----

    fun startSecondaryDisplay(
        surface: Surface,
        width: Int,
        height: Int,
        dpi: Int,
        onResult: (displayId: Int, error: String) -> Unit
    ) {
        connectAndStart(startGamepad = true) { svc ->
            ioExecutor.execute {
                val id = runCatching { svc.startSecondaryDisplay(surface, width, height, dpi) }.getOrDefault(-1)
                val err = if (id <= 0) runCatching { svc.lastDisplayError }.getOrNull().orEmpty() else ""
                mainHandler.post { onResult(id, err) }
            }
        }
    }

    fun resizeSecondaryDisplay(width: Int, height: Int, dpi: Int) {
        val svc = remoteService ?: return
        ioExecutor.execute {
            runCatching { svc.resizeSecondaryDisplay(width, height, dpi) }
        }
    }

    fun stopSecondaryDisplay() {
        val svc = remoteService ?: return
        ioExecutor.execute {
            runCatching { svc.stopSecondaryDisplay() }
        }
    }

    fun injectSecondaryTouch(action: Int, x: Float, y: Float, downTime: Long, eventTime: Long) {
        val svc = remoteService ?: return
        ioExecutor.execute {
            runCatching { svc.injectSecondaryTouch(action, x, y, downTime, eventTime) }
        }
    }

    fun stopAndDisconnect() {
        val svc = remoteService
        if (svc != null) {
            ioExecutor.execute {
                runCatching { svc.stopSecondaryDisplay() }
                runCatching { svc.stopGamepad() }
            }
        }
        if (isBound) {
            runCatching { Shizuku.unbindUserService(userServiceArgs, serviceConnection, true) }
            isBound = false
            remoteService = null
        }
        refreshStatus()
    }

    // ---- Hardware Gamepad HID report streaming ----

    fun updateStateAndSend(buttonMask: Int, lx: Float, ly: Float, rx: Float, ry: Float) {
        if (remoteService == null) return
        synchronized(reportLock) {
            currentButtonMask = buttonMask
            leftX = lx
            leftY = ly
            rightX = rx
            rightY = ry
        }
        if (sendQueued.compareAndSet(false, true)) {
            ioExecutor.execute(sendTask)
        }
    }

    private val sendTask = Runnable {
        sendQueued.set(false)
        val svc = remoteService ?: return@Runnable
        val packet = ByteArray(10)
        synchronized(reportLock) {
            buildHidReportLocked()
            System.arraycopy(reportBytes, 0, packet, 0, 10)
        }
        runCatching { svc.sendReport(packet) }
    }

    private fun buildHidReportLocked() {
        val mask = currentButtonMask
        var hidButtons = 0
        if (isPressed(mask, GamepadButton.A)) hidButtons = hidButtons or (1 shl 0)
        if (isPressed(mask, GamepadButton.B)) hidButtons = hidButtons or (1 shl 1)
        if (isPressed(mask, GamepadButton.X)) hidButtons = hidButtons or (1 shl 3)
        if (isPressed(mask, GamepadButton.Y)) hidButtons = hidButtons or (1 shl 4)
        if (isPressed(mask, GamepadButton.L1)) hidButtons = hidButtons or (1 shl 6)
        if (isPressed(mask, GamepadButton.R1)) hidButtons = hidButtons or (1 shl 7)
        if (isPressed(mask, GamepadButton.LT)) hidButtons = hidButtons or (1 shl 8)
        if (isPressed(mask, GamepadButton.RT)) hidButtons = hidButtons or (1 shl 9)
        if (isPressed(mask, GamepadButton.PAUSE)) hidButtons = hidButtons or (1 shl 10)
        if (isPressed(mask, GamepadButton.START)) hidButtons = hidButtons or (1 shl 11)
        if (isPressed(mask, GamepadButton.MENU)) hidButtons = hidButtons or (1 shl 12)
        if (isPressed(mask, GamepadButton.L3)) hidButtons = hidButtons or (1 shl 13)
        if (isPressed(mask, GamepadButton.R3)) hidButtons = hidButtons or (1 shl 14)

        val up = isPressed(mask, GamepadButton.DPAD_UP)
        val down = isPressed(mask, GamepadButton.DPAD_DOWN)
        val left = isPressed(mask, GamepadButton.DPAD_LEFT)
        val right = isPressed(mask, GamepadButton.DPAD_RIGHT)
        val hat = when {
            up && right -> 1
            down && right -> 3
            down && left -> 5
            up && left -> 7
            up -> 0
            right -> 2
            down -> 4
            left -> 6
            else -> 8
        }

        reportBytes[0] = 1
        reportBytes[1] = (hidButtons and 0xFF).toByte()
        reportBytes[2] = ((hidButtons ushr 8) and 0xFF).toByte()
        reportBytes[3] = (hat and 0x0F).toByte()
        reportBytes[4] = axisToByte(leftX)
        reportBytes[5] = axisToByte(leftY)
        reportBytes[6] = axisToByte(rightX)
        reportBytes[7] = axisToByte(rightY)
        reportBytes[8] = if (isPressed(mask, GamepadButton.LT)) 0xFF.toByte() else 0
        reportBytes[9] = if (isPressed(mask, GamepadButton.RT)) 0xFF.toByte() else 0
    }

    private fun isPressed(mask: Int, btn: GamepadButton): Boolean = (mask and (1 shl btn.ordinal)) != 0

    private fun axisToByte(v: Float): Byte {
        return ((v.coerceIn(-1f, 1f) + 1f) * 127.5f).roundToInt().coerceIn(0, 255).toByte()
    }

    fun isVirtualDeviceRegisteredInAndroid(): Boolean {
        return runCatching {
            InputDevice.getDeviceIds().any { id ->
                val dev = InputDevice.getDevice(id)
                dev != null && dev.name.contains(VIRTUAL_DEVICE_NAME, ignoreCase = true)
            }
        }.getOrDefault(false)
    }

    fun isShizukuInstalled(context: Context): Boolean {
        return runCatching {
            context.packageManager.getPackageInfo("moe.shizuku.privileged.api", 0)
            true
        }.getOrDefault(false)
    }
}
