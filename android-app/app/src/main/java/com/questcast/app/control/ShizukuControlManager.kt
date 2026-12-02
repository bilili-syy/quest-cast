package com.questcast.app.control

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import android.view.Surface
import com.questcast.app.BuildConfig
import com.questcast.app.protocol.CastProtocol
import rikka.shizuku.Shizuku
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

enum class ShizukuStatus {
    NOT_INSTALLED,
    NOT_RUNNING,
    UNAUTHORIZED,
    CONNECTING,
    INJECTION_BLOCKED,
    READY
}

/**
 * Coordinates Shizuku lifecycle, permission prompts, UserService binding, and shell-backed
 * gesture injection + virtual-display operations. Safe on devices where Shizuku is absent
 * (e.g., Quest 3 or non-Shizuku phones) — all Shizuku binder calls are wrapped defensively.
 */
class ShizukuControlManager(
    private val appContext: Context
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val initialized = AtomicBoolean(false)
    private val bindingInProgress = AtomicBoolean(false)

    @Volatile
    private var shellService: IShizukuShellService? = null

    @Volatile
    private var injectionBlocked: Boolean = false

    @Volatile
    var injectionBlockedReason: String = ""
        private set

    @Volatile
    var onStateChanged: (() -> Unit)? = null

    private val userServiceArgs: Shizuku.UserServiceArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(appContext.packageName, ShizukuShellService::class.java.name))
            .daemon(false)
            .processNameSuffix("shizuku_shell")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            bindingInProgress.set(false)
            val svc = if (binder != null && binder.pingBinder()) {
                IShizukuShellService.Stub.asInterface(binder)
            } else {
                null
            }
            shellService = svc
            if (svc != null) {
                injectionBlocked = false
                injectionBlockedReason = ""
            }
            Log.i(TAG, "ShizukuShellService connected: active=${svc != null}")
            notifyStateChanged()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bindingInProgress.set(false)
            shellService = null
            Log.i(TAG, "ShizukuShellService disconnected")
            notifyStateChanged()
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        Log.i(TAG, "Shizuku binder received")
        if (hasPermission()) {
            ensureServiceBound()
        }
        notifyStateChanged()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        Log.i(TAG, "Shizuku binder dead")
        bindingInProgress.set(false)
        shellService = null
        notifyStateChanged()
    }

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == SHIZUKU_PERMISSION_REQUEST_CODE) {
            val granted = grantResult == PackageManager.PERMISSION_GRANTED
            Log.i(TAG, "Shizuku permission result: granted=$granted")
            if (granted) {
                injectionBlocked = false
                injectionBlockedReason = ""
                ensureServiceBound()
            } else {
                shellService = null
            }
            notifyStateChanged()
        }
    }

    val gestureExecutor: DisplayAwareGestureExecutor = object : DisplayAwareGestureExecutor {
        override fun isReady(): Boolean = isReadyForControl()

        override fun performTap(x: Float, y: Float, durationMs: Long, displayId: Int): Boolean {
            val svc = activeServiceOrBind() ?: return false
            return try {
                val ok = svc.injectTap(x.toInt(), y.toInt(), durationMs, displayId)
                if (!ok) recordInjectionFailureFromService(svc)
                ok
            } catch (t: Throwable) {
                handleServiceException(t)
                false
            }
        }

        override fun performLongPress(x: Float, y: Float, durationMs: Long, displayId: Int): Boolean {
            val svc = activeServiceOrBind() ?: return false
            val dur = durationMs.coerceIn(500L, 3000L)
            return try {
                val ok = svc.injectTap(x.toInt(), y.toInt(), dur, displayId)
                if (!ok) recordInjectionFailureFromService(svc)
                ok
            } catch (t: Throwable) {
                handleServiceException(t)
                false
            }
        }

        override fun performSwipe(
            x1: Float,
            y1: Float,
            x2: Float,
            y2: Float,
            durationMs: Long,
            displayId: Int
        ): Boolean {
            val svc = activeServiceOrBind() ?: return false
            return try {
                val ok = svc.injectSwipe(x1.toInt(), y1.toInt(), x2.toInt(), y2.toInt(), durationMs, displayId)
                if (!ok) recordInjectionFailureFromService(svc)
                ok
            } catch (t: Throwable) {
                handleServiceException(t)
                false
            }
        }

        override fun performKeyEvent(keyCode: String, displayId: Int): Boolean {
            val svc = activeServiceOrBind() ?: return false
            val androidKeyCode = mapKeyCode(keyCode) ?: return false
            return try {
                val ok = svc.injectKeyEvent(androidKeyCode, displayId)
                if (!ok) recordInjectionFailureFromService(svc)
                ok
            } catch (t: Throwable) {
                handleServiceException(t)
                false
            }
        }

        override fun performTextInput(text: String, displayId: Int): Boolean {
            if (text.isEmpty()) return true
            val svc = activeServiceOrBind() ?: return false
            // Always use clipboard-save -> KEYCODE_PASTE -> 1s restore for BOTH ASCII and non-ASCII text.
            // Raw KeyCharacterMap KeyEvents get hijacked into Pinyin composition and scrambled by
            // Chinese soft keyboards (WeChat/Sogou/Baidu IME) on Android phones.
            var savedClip: ClipData? = null
            val latch = CountDownLatch(1)
            mainHandler.post {
                try {
                    val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    savedClip = cm?.primaryClip?.let { cloneClipData(it) }
                    cm?.setPrimaryClip(ClipData.newPlainText(TEMP_PASTE_CLIP_LABEL, text))
                } catch (_: Throwable) {
                } finally {
                    latch.countDown()
                }
            }
            try {
                latch.await(500L, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
            }
            val ok = try {
                val injected = svc.injectKeyEvent(KeyEvent.KEYCODE_PASTE, displayId)
                if (!injected) recordInjectionFailureFromService(svc)
                injected
            } catch (t: Throwable) {
                handleServiceException(t)
                false
            }
            val clipToRestore = savedClip
            mainHandler.postDelayed({
                try {
                    val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return@postDelayed
                    val currentLabel = cm.primaryClipDescription?.label?.toString()
                    if (currentLabel == TEMP_PASTE_CLIP_LABEL) {
                        if (clipToRestore != null) {
                            cm.setPrimaryClip(clipToRestore)
                        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            cm.clearPrimaryClip()
                        } else {
                            cm.setPrimaryClip(ClipData.newPlainText("", ""))
                        }
                    }
                } catch (_: Throwable) {
                }
            }, CLIPBOARD_RESTORE_DELAY_MS)
            return ok
        }
    }

    private fun cloneClipData(src: ClipData): ClipData? {
        if (src.itemCount <= 0) return null
        val first = src.getItemAt(0)
        val label = src.description?.label ?: ""
        val mimeTypes = Array(src.description?.mimeTypeCount ?: 0) { idx ->
            src.description.getMimeType(idx)
        }
        val copy = if (mimeTypes.isNotEmpty()) {
            ClipData(label, mimeTypes, first)
        } else {
            ClipData.newPlainText(label, first.coerceToText(appContext))
        }
        for (i in 1 until src.itemCount) {
            copy.addItem(src.getItemAt(i))
        }
        return copy
    }

    private fun recordInjectionFailureFromService(svc: IShizukuShellService) {
        val rawErr = try {
            svc.lastError?.trim().orEmpty()
        } catch (_: Throwable) {
            ""
        }
        val isPermissionError = rawErr.contains("INJECT_EVENTS", ignoreCase = true) ||
            rawErr.contains("SecurityException", ignoreCase = true) ||
            rawErr.contains("Permission denied", ignoreCase = true) ||
            rawErr.contains("permission", ignoreCase = true)
        if (isPermissionError) {
            val reason = buildInjectionBlockedReason(rawErr)
            markInjectionFailed(reason)
        } else {
            Log.w(TAG, "Transient Shizuku injection failure (channel kept active): ${rawErr.ifBlank { "unknown" }}")
        }
    }

    fun markInjectionFailed(reason: String) {
        val cleanReason = reason.trim().ifBlank { buildInjectionBlockedReason("") }
        injectionBlocked = true
        injectionBlockedReason = cleanReason
        Log.w(TAG, "Marking Shizuku input injection unavailable: $cleanReason")
        notifyStateChanged()
    }

    fun clearInjectionBlock() {
        if (injectionBlocked) {
            injectionBlocked = false
            injectionBlockedReason = ""
            notifyStateChanged()
        }
    }

    fun startMonitoring() {
        if (!initialized.compareAndSet(false, true)) return
        try {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionResultListener)
            if (isBinderAlive() && hasPermission()) {
                ensureServiceBound()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Shizuku monitoring init skipped: ${t.message}")
        }
    }

    fun isInstalled(): Boolean {
        return try {
            appContext.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun isBinderAlive(): Boolean {
        return try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
    }

    fun hasPermission(): Boolean {
        return try {
            if (!Shizuku.pingBinder()) return false
            if (Shizuku.isPreV11()) return false
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    fun isReadyForControl(): Boolean {
        if (injectionBlocked) return false
        if (!isBinderAlive() || !hasPermission()) {
            if (shellService != null) {
                shellService = null
            }
            return false
        }
        val svc = shellService
        if (svc == null) {
            ensureServiceBound()
            return false
        }
        return try {
            svc.asBinder().isBinderAlive
        } catch (_: Throwable) {
            shellService = null
            false
        }
    }

    fun getStatus(): ShizukuStatus {
        if (!isBinderAlive()) {
            return if (isInstalled()) ShizukuStatus.NOT_RUNNING else ShizukuStatus.NOT_INSTALLED
        }
        if (!hasPermission()) {
            return ShizukuStatus.UNAUTHORIZED
        }
        if (injectionBlocked) {
            return ShizukuStatus.INJECTION_BLOCKED
        }
        val svc = shellService
        if (svc != null) {
            val alive = try {
                svc.asBinder().isBinderAlive
            } catch (_: Throwable) {
                false
            }
            if (alive) return ShizukuStatus.READY
            shellService = null
        }
        ensureServiceBound()
        return ShizukuStatus.CONNECTING
    }

    fun requestPermission(): Boolean {
        return try {
            if (!isBinderAlive() || Shizuku.isPreV11()) return false
            if (hasPermission()) {
                clearInjectionBlock()
                ensureServiceBound()
                notifyStateChanged()
                return true
            }
            Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Shizuku.requestPermission failed: ${t.message}")
            false
        }
    }

    fun openShizukuApp(): Boolean {
        return try {
            val intent = appContext.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE) ?: return false
            intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            appContext.startActivity(intent)
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun ensureServiceBound() {
        if (!isBinderAlive() || !hasPermission()) return
        if (shellService?.asBinder()?.isBinderAlive == true) return
        if (!bindingInProgress.compareAndSet(false, true)) return
        try {
            Shizuku.bindUserService(userServiceArgs, serviceConnection)
        } catch (t: Throwable) {
            bindingInProgress.set(false)
            Log.w(TAG, "bindUserService failed: ${t.message}")
        }
    }

    fun createVirtualDisplay(name: String, width: Int, height: Int, dpi: Int, surface: Surface): Int {
        val svc = activeServiceOrBind() ?: return -1
        return try {
            svc.createVirtualDisplay(name, width, height, dpi, surface)
        } catch (t: Throwable) {
            handleServiceException(t)
            -1
        }
    }

    fun releaseVirtualDisplay(displayId: Int) {
        if (displayId <= Display.DEFAULT_DISPLAY) return
        val svc = shellService ?: return
        try {
            svc.releaseVirtualDisplay(displayId)
        } catch (t: Throwable) {
            handleServiceException(t)
        }
    }

    fun launchAppOnDisplay(packageName: String, activityClass: String?, displayId: Int): Boolean {
        val svc = activeServiceOrBind() ?: return false
        return try {
            svc.launchAppOnDisplay(packageName, activityClass.orEmpty(), displayId)
        } catch (t: Throwable) {
            handleServiceException(t)
            false
        }
    }

    private fun activeServiceOrBind(): IShizukuShellService? {
        if (injectionBlocked) return null
        if (!isBinderAlive() || !hasPermission()) {
            shellService = null
            return null
        }
        val svc = shellService
        if (svc != null && svc.asBinder().isBinderAlive) {
            return svc
        }
        shellService = null
        ensureServiceBound()
        return null
    }

    private fun handleServiceException(t: Throwable) {
        Log.w(TAG, "ShizukuShellService IPC error: ${t.message}")
        shellService = null
        notifyStateChanged()
    }

    private fun notifyStateChanged() {
        try {
            onStateChanged?.invoke()
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val TAG = "ShizukuControlManager"
        const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
        private const val SHIZUKU_PERMISSION_REQUEST_CODE = 18_765
        private const val TEMP_PASTE_CLIP_LABEL = "QuestLinkCast-TempPaste"
        private const val CLIPBOARD_RESTORE_DELAY_MS = 1_000L

        fun isXiaomiFamily(manufacturer: String? = Build.MANUFACTURER): Boolean {
            val normalized = manufacturer?.trim()?.lowercase(Locale.US).orEmpty()
            return normalized == "xiaomi" || normalized == "redmi" || normalized == "poco"
        }

        internal fun buildInjectionBlockedReason(rawError: String, manufacturer: String? = Build.MANUFACTURER): String {
            return if (isXiaomiFamily(manufacturer)) {
                "系统拦截了稳定模式模拟点击（INJECT_EVENTS），请在小米/HyperOS 开发者选项中开启「USB 调试（安全设置）」"
            } else if (rawError.isNotBlank()) {
                "稳定模式输入注入被系统拒绝（$rawError）"
            } else {
                "稳定模式输入注入被系统拒绝（INJECT_EVENTS）"
            }
        }

        internal fun mapKeyCode(keyCode: String): Int? = when (keyCode.uppercase()) {
            CastProtocol.KeyCode.BACK -> KeyEvent.KEYCODE_BACK
            CastProtocol.KeyCode.HOME -> KeyEvent.KEYCODE_HOME
            CastProtocol.KeyCode.RECENTS -> KeyEvent.KEYCODE_APP_SWITCH
            CastProtocol.KeyCode.ENTER -> KeyEvent.KEYCODE_ENTER
            CastProtocol.KeyCode.ESC -> KeyEvent.KEYCODE_ESCAPE
            CastProtocol.KeyCode.VOLUME_UP -> KeyEvent.KEYCODE_VOLUME_UP
            CastProtocol.KeyCode.VOLUME_DOWN -> KeyEvent.KEYCODE_VOLUME_DOWN
            CastProtocol.KeyCode.DPAD_UP -> KeyEvent.KEYCODE_DPAD_UP
            CastProtocol.KeyCode.DPAD_DOWN -> KeyEvent.KEYCODE_DPAD_DOWN
            CastProtocol.KeyCode.DPAD_LEFT -> KeyEvent.KEYCODE_DPAD_LEFT
            CastProtocol.KeyCode.DPAD_RIGHT -> KeyEvent.KEYCODE_DPAD_RIGHT
            else -> null
        }
    }
}
