package com.zfold8.controller.shizuku

import android.annotation.SuppressLint
import android.content.Context
import android.content.ContextWrapper
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.input.InputManager
import android.os.Build
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent
import android.view.Surface
import androidx.annotation.Keep
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.lang.reflect.Method
import java.nio.charset.StandardCharsets

/**
 * Runs inside Shizuku's elevated shell process (uid=2000, NO root required).
 * Provides TWO native AYN-Thor-grade capabilities in one lightweight service:
 *  1) Real Linux kernel `/dev/uhid` Hardware Gamepad ("ZFold8 Pro Controller") via `/system/bin/hid`
 *  2) Real INDEPENDENT, NON-MIRRORING Secondary Display (`VIRTUAL_DISPLAY_FLAG_PUBLIC |
 *     VIRTUAL_DISPLAY_FLAG_PRESENTATION | VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY`) rendered straight
 *     into our center TextureView Surface + direct multi-display touch injection (`setDisplayId`)!
 */
@Keep
class VirtualHidUserService : IVirtualHidService.Stub {

    private val baseContext: Context?

    @Keep
    constructor() {
        baseContext = null
    }

    @Keep
    constructor(context: Context) {
        baseContext = context
    }

    // ---- HID Gamepad state ----
    private val lock = Any()
    private var hidProcess: Process? = null
    private var writer: BufferedWriter? = null
    private var lastErrorMsg: String = ""
    private val jsonBuf = StringBuilder(128)

    // ---- Independent Secondary Display state ----
    private val displayLock = Any()
    private var virtualDisplay: VirtualDisplay? = null
    private var virtualDisplayId: Int = -1
    private var lastDisplayErrorMsg: String = ""

    // Cached reflection handles for fast 120Hz touch injection onto secondary display
    private var cachedInputManager: Any? = null
    private var injectInputEventMethod: Method? = null
    private var setDisplayIdMethod: Method? = null

    override fun destroy() {
        stopSecondaryDisplay()
        stopGamepad()
        System.exit(0)
    }

    // ==================== 1. HARDWARE VIRTUAL GAMEPAD (/dev/uhid) ====================

    override fun startGamepad(): Boolean {
        synchronized(lock) {
            if (isAliveLocked()) return true
            stopGamepadLocked()
            lastErrorMsg = ""

            val started = trySpawnHid(listOf("/system/bin/hid", "-")) ||
                trySpawnHid(listOf("sh", "-c", "CLASSPATH=/system/framework/hid.jar app_process /system/bin com.android.commands.hid.Hid -"))

            if (!started) {
                if (lastErrorMsg.isEmpty()) {
                    lastErrorMsg = "Không thể khởi chạy /system/bin/hid qua Shizuku"
                }
                return false
            }

            return try {
                val w = writer ?: return false
                w.write(REGISTER_COMMAND_JSON)
                w.write("\n")
                w.flush()
                Thread.sleep(220L)

                if (!isAliveLocked()) {
                    if (lastErrorMsg.isEmpty()) {
                        lastErrorMsg = "Tiến trình hid đã thoát sớm (kiểm tra quyền /dev/uhid)"
                    }
                    stopGamepadLocked()
                    false
                } else {
                    writeReportLocked(NEUTRAL_REPORT)
                    true
                }
            } catch (t: Throwable) {
                lastErrorMsg = t.message ?: t.javaClass.simpleName
                stopGamepadLocked()
                false
            }
        }
    }

    override fun sendReport(report: ByteArray?) {
        if (report == null || report.isEmpty()) return
        synchronized(lock) {
            if (!isAliveLocked()) return
            try {
                writeReportLocked(report)
            } catch (t: Throwable) {
                lastErrorMsg = t.message ?: "Lỗi ghi báo cáo HID"
                stopGamepadLocked()
            }
        }
    }

    override fun stopGamepad() {
        synchronized(lock) { stopGamepadLocked() }
    }

    override fun isRunning(): Boolean {
        synchronized(lock) { return isAliveLocked() }
    }

    override fun getLastError(): String {
        synchronized(lock) { return lastErrorMsg }
    }

    // ==================== 2. INDEPENDENT SECONDARY DISPLAY (AYN THOR STYLE) ====================

    @SuppressLint("PrivateApi")
    override fun startSecondaryDisplay(surface: Surface?, width: Int, height: Int, dpi: Int): Int {
        if (surface == null || !surface.isValid || width < 100 || height < 100) {
            lastDisplayErrorMsg = "Surface hoặc kích thước màn phụ không hợp lệ (${width}×${height})"
            return -1
        }
        synchronized(displayLock) {
            stopSecondaryDisplayLocked()
            lastDisplayErrorMsg = ""

            val shellCtx = resolveShellContext()
            if (shellCtx == null) {
                lastDisplayErrorMsg = "Không tạo được Shell Context (com.android.shell)"
                return -1
            }

            val dm = shellCtx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            if (dm == null) {
                lastDisplayErrorMsg = "Không truy cập được DisplayManager"
                return -1
            }

            val safeDpi = dpi.coerceIn(160, 640)
            // Progressive flag sets: ALWAYS include OWN_CONTENT_ONLY (no main-screen mirroring!) + PUBLIC + PRESENTATION
            val flagAttempts = intArrayOf(
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                    FLAG_SUPPORTS_TOUCH or
                    FLAG_DESTROY_CONTENT_ON_REMOVAL or
                    FLAG_TRUSTED,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                    FLAG_SUPPORTS_TOUCH or
                    FLAG_DESTROY_CONTENT_ON_REMOVAL,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
            )

            var created: VirtualDisplay? = null
            var lastErr: Throwable? = null
            for (flags in flagAttempts) {
                try {
                    created = dm.createVirtualDisplay(
                        "AYN Thor Secondary",
                        width,
                        height,
                        safeDpi,
                        surface,
                        flags
                    )
                    if (created != null) break
                } catch (t: Throwable) {
                    lastErr = t
                }
            }

            if (created == null) {
                lastDisplayErrorMsg = lastErr?.message ?: "Không thể tạo VirtualDisplay độc lập"
                return -1
            }

            virtualDisplay = created
            virtualDisplayId = created.display?.displayId ?: -1
            prepareInputInjector(shellCtx)
            return virtualDisplayId
        }
    }

    override fun resizeSecondaryDisplay(width: Int, height: Int, dpi: Int) {
        if (width < 100 || height < 100) return
        synchronized(displayLock) {
            runCatching {
                virtualDisplay?.resize(width, height, dpi.coerceIn(160, 640))
            }
        }
    }

    override fun stopSecondaryDisplay() {
        synchronized(displayLock) { stopSecondaryDisplayLocked() }
    }

    override fun getLastDisplayError(): String {
        synchronized(displayLock) { return lastDisplayErrorMsg }
    }

    override fun injectSecondaryTouch(action: Int, x: Float, y: Float, downTime: Long, eventTime: Long) {
        val displayId = virtualDisplayId
        if (displayId <= 0) return
        val im = cachedInputManager ?: return
        val injectMethod = injectInputEventMethod ?: return
        val setDispMethod = setDisplayIdMethod ?: return

        var ev: MotionEvent? = null
        try {
            ev = MotionEvent.obtain(downTime, eventTime, action, x, y, 0)
            ev.source = InputDevice.SOURCE_TOUCHSCREEN
            setDispMethod.invoke(ev, displayId)
            injectMethod.invoke(im, ev, 0) // 0 = INJECT_INPUT_EVENT_MODE_ASYNC
        } catch (_: Throwable) {
        } finally {
            ev?.recycle()
        }
    }

    private fun stopSecondaryDisplayLocked() {
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        virtualDisplayId = -1
    }

    @SuppressLint("PrivateApi")
    private fun resolveShellContext(): Context? {
        val root: Context = baseContext ?: runCatching {
            val atClass = Class.forName("android.app.ActivityThread")
            val currentAt = atClass.getMethod("currentActivityThread").invoke(null)
            val app = atClass.getMethod("getApplication").invoke(currentAt) as? Context
            app ?: (atClass.getMethod("getSystemContext").invoke(currentAt) as? Context)
        }.getOrNull() ?: return null

        // Creating a real package context for "com.android.shell" satisfies Android 14/15/16 AttributionSource!
        val realShellCtx = runCatching {
            root.createPackageContext("com.android.shell", Context.CONTEXT_IGNORE_SECURITY)
        }.getOrNull()

        return realShellCtx ?: ShellContextWrapper(root)
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun prepareInputInjector(ctx: Context) {
        if (cachedInputManager != null && injectInputEventMethod != null && setDisplayIdMethod != null) return
        runCatching {
            val im = ctx.getSystemService(Context.INPUT_SERVICE) as? InputManager
                ?: InputManager::class.java.getMethod("getInstance").invoke(null)
            cachedInputManager = im
            injectInputEventMethod = InputManager::class.java.getMethod(
                "injectInputEvent",
                InputEvent::class.java,
                Int::class.javaPrimitiveType
            )
            setDisplayIdMethod = MotionEvent::class.java.getMethod(
                "setDisplayId",
                Int::class.javaPrimitiveType
            )
        }
    }

    private class ShellContextWrapper(base: Context) : ContextWrapper(base) {
        override fun getPackageName(): String = "com.android.shell"
        override fun getOpPackageName(): String = "com.android.shell"
        override fun getAttributionTag(): String? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) null else super.getAttributionTag()
    }

    // ---- HID helper methods ----

    private fun trySpawnHid(cmd: List<String>): Boolean {
        return try {
            val pb = ProcessBuilder(cmd)
            pb.redirectErrorStream(true)
            val proc = pb.start()
            hidProcess = proc
            writer = BufferedWriter(OutputStreamWriter(proc.outputStream, StandardCharsets.UTF_8), 512)

            Thread({
                try {
                    BufferedReader(InputStreamReader(proc.inputStream, StandardCharsets.UTF_8)).use { br ->
                        var line: String?
                        while (br.readLine().also { line = it } != null) {
                            val trimmed = line?.trim().orEmpty()
                            if (trimmed.isNotEmpty()) {
                                synchronized(lock) { lastErrorMsg = trimmed }
                            }
                        }
                    }
                } catch (_: Throwable) {
                }
            }, "zfold8-hid-err").apply {
                isDaemon = true
                start()
            }
            true
        } catch (t: Throwable) {
            lastErrorMsg = t.message ?: t.javaClass.simpleName
            false
        }
    }

    private fun writeReportLocked(report: ByteArray) {
        val w = writer ?: return
        jsonBuf.setLength(0)
        jsonBuf.append("{\"id\":1,\"command\":\"report\",\"report\":[")
        for (i in report.indices) {
            if (i > 0) jsonBuf.append(',')
            jsonBuf.append(report[i].toInt() and 0xFF)
        }
        jsonBuf.append("]}\n")
        w.write(jsonBuf.toString())
        w.flush()
    }

    private fun isAliveLocked(): Boolean {
        val p = hidProcess ?: return false
        return try { p.isAlive } catch (_: Throwable) { false }
    }

    private fun stopGamepadLocked() {
        runCatching { writer?.close() }
        writer = null
        runCatching { hidProcess?.destroy() }
        hidProcess = null
    }

    companion object {
        // Hidden Android DisplayManager flags for independent touchable secondary displays
        private const val FLAG_SUPPORTS_TOUCH = 1 shl 6
        private const val FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 shl 8
        private const val FLAG_TRUSTED = 1 shl 10

        private val NEUTRAL_REPORT = byteArrayOf(
            1, 0, 0, 8, (-128).toByte(), (-128).toByte(), (-128).toByte(), (-128).toByte(), 0, 0
        )

        private val HID_DESCRIPTOR_BYTES = intArrayOf(
            0x05, 0x01, 0x09, 0x05, 0xA1, 0x01, 0x85, 0x01,
            0x05, 0x09, 0x19, 0x01, 0x29, 0x10, 0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95, 0x10, 0x81, 0x02,
            0x05, 0x01, 0x09, 0x39, 0x15, 0x00, 0x25, 0x07, 0x35, 0x00, 0x46, 0x3B, 0x01,
            0x65, 0x14, 0x75, 0x04, 0x95, 0x01, 0x81, 0x42,
            0x65, 0x00, 0x75, 0x04, 0x95, 0x01, 0x81, 0x03,
            0x05, 0x01, 0x09, 0x30, 0x09, 0x31, 0x09, 0x32, 0x09, 0x35,
            0x15, 0x00, 0x26, 0xFF, 0x00, 0x75, 0x08, 0x95, 0x04, 0x81, 0x02,
            0x05, 0x02, 0x09, 0xC5, 0x09, 0xC4,
            0x15, 0x00, 0x26, 0xFF, 0x00, 0x75, 0x08, 0x95, 0x02, 0x81, 0x02,
            0xC0
        )

        private val REGISTER_COMMAND_JSON: String = buildString {
            append("{\"id\":1,\"command\":\"register\",\"name\":\"ZFold8 Pro Controller\",")
            append("\"vid\":6353,\"pid\":39321,\"bus\":\"usb\",\"descriptor\":[")
            HID_DESCRIPTOR_BYTES.forEachIndexed { idx, b ->
                if (idx > 0) append(',')
                append(b)
            }
            append("]}")
        }
    }
}
