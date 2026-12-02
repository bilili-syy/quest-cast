package com.questcast.app.handoff

import android.app.ActivityManager
import android.app.ActivityOptions
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.webkit.MimeTypeMap
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.FileProvider
import com.questcast.app.R
import com.questcast.app.control.CastAccessibilityService
import com.questcast.app.protocol.CastProtocol
import com.questcast.app.protocol.FileTransferEntry
import com.questcast.app.protocol.HandoffClipboardPayload
import com.questcast.app.protocol.HandoffLaunchAppPayload
import com.questcast.app.protocol.HandoffOpenUrlPayload
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

data class AppLaunchOutcome(
    val launched: Boolean,
    val requestedDisplayMode: String = CastProtocol.DisplayMode.MIRROR,
    val effectiveDisplayMode: String = CastProtocol.DisplayMode.MIRROR,
    val note: String = ""
)

data class OpenUrlOutcome(
    val ok: Boolean,
    val note: String = ""
)

interface HandoffActionExecutor {
    fun launchApp(payload: HandoffLaunchAppPayload): Boolean

    fun launchAppWithOutcome(payload: HandoffLaunchAppPayload): AppLaunchOutcome {
        val requested = VirtualDisplayLaunchPolicy.normalizeMode(payload.displayMode)
        val ok = launchApp(payload)
        return AppLaunchOutcome(
            launched = ok,
            requestedDisplayMode = requested,
            effectiveDisplayMode = CastProtocol.DisplayMode.MIRROR,
            note = if (requested == CastProtocol.DisplayMode.VIRTUAL_SINGLE_APP) {
                "当前设备暂无可用独立虚拟屏，已自动降级为全屏镜像模式"
            } else {
                ""
            }
        )
    }

    fun openUrl(payload: HandoffOpenUrlPayload): Boolean

    fun openUrlWithOutcome(payload: HandoffOpenUrlPayload): OpenUrlOutcome {
        return OpenUrlOutcome(ok = openUrl(payload))
    }

    fun writeClipboard(payload: HandoffClipboardPayload): Boolean
    fun readClipboard(): String
}

data class SingleAppLaunchResult(
    val ok: Boolean,
    val errorMessage: String = ""
)

class AppHandoffManager(
    private val context: Context,
    @Volatile var onAutoStartCastRequested: ((packageName: String) -> Unit)? = null,
    @Volatile var onHandoffReceived: ((summary: String) -> Unit)? = null,
    @Volatile var shizukuAvailableProvider: () -> Boolean = { false },
    @Volatile var shizukuSingleAppLauncher: ((packageName: String, activityClass: String?) -> SingleAppLaunchResult)? = null
) : HandoffActionExecutor {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val notificationIdGen = AtomicInteger(21_000)

    override fun launchApp(payload: HandoffLaunchAppPayload): Boolean {
        return launchAppWithOutcome(payload).launched
    }

    override fun launchAppWithOutcome(payload: HandoffLaunchAppPayload): AppLaunchOutcome {
        val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val displayIds = displayManager?.displays?.map { it.displayId } ?: emptyList()
        val decision = VirtualDisplayLaunchPolicy.resolve(
            requestedDisplayMode = payload.displayMode,
            availableDisplayIds = displayIds,
            defaultDisplayId = Display.DEFAULT_DISPLAY,
            shizukuAvailable = shizukuAvailableProvider()
        )

        return try {
            val pm = context.packageManager
            val launchIntent = pm.getLaunchIntentForPackage(payload.packageName)
                ?: pm.getLeanbackLaunchIntentForPackage(payload.packageName)
                ?: return AppLaunchOutcome(
                    launched = false,
                    requestedDisplayMode = decision.requestedDisplayMode,
                    effectiveDisplayMode = decision.effectiveDisplayMode,
                    note = "未找到可启动应用"
                )

            val label = payload.appName.ifBlank { payload.packageName }

            // True Single-App Virtual Display via Shizuku shell:
            // Creates an isolated virtual display, launches target app on it with `am start --display`,
            // captures ONLY that display, and leaves the phone's physical screen completely untouched.
            if (decision.useShizukuVirtualDisplay) {
                val componentClass = launchIntent.component?.className
                val result = shizukuSingleAppLauncher?.invoke(payload.packageName, componentClass)
                    ?: SingleAppLaunchResult(ok = false, errorMessage = "稳定控制模式服务未就绪")
                if (result.ok) {
                    onHandoffReceived?.invoke("已在单应用独立窗口启动：$label（手机主屏不受影响）")
                    return AppLaunchOutcome(
                        launched = true,
                        requestedDisplayMode = CastProtocol.DisplayMode.VIRTUAL_SINGLE_APP,
                        effectiveDisplayMode = CastProtocol.DisplayMode.VIRTUAL_SINGLE_APP,
                        note = "单应用独立窗口已启动，手机主屏可照常使用"
                    )
                }
                val errNote = result.errorMessage.ifBlank {
                    "创建单应用独立虚拟屏失败，请确认 Shizuku 稳定控制模式正常运行"
                }
                onHandoffReceived?.invoke("单应用独立窗口启动失败：$errNote")
                return AppLaunchOutcome(
                    launched = false,
                    requestedDisplayMode = CastProtocol.DisplayMode.VIRTUAL_SINGLE_APP,
                    effectiveDisplayMode = CastProtocol.DisplayMode.MIRROR,
                    note = errNote
                )
            }

            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)

            if (!canStartActivityDirectly()) {
                postTapToOpenNotification(
                    title = "点击打开应用：$label",
                    body = "收到来自局域网设备的流转请求，点击立即打开",
                    targetIntent = launchIntent
                )
                onHandoffReceived?.invoke("后台受限，已发送通知请点击打开：$label")
                return AppLaunchOutcome(
                    launched = false,
                    requestedDisplayMode = decision.requestedDisplayMode,
                    effectiveDisplayMode = decision.effectiveDisplayMode,
                    note = BACKGROUND_LAUNCH_RESTRICTED_MESSAGE
                )
            }

            val launchContext: Context = CastAccessibilityService.getActiveInstance() ?: context
            val targetDisplayId = decision.targetDisplayId
            if (targetDisplayId != null) {
                val options = ActivityOptions.makeBasic()
                    .setLaunchDisplayId(targetDisplayId)
                    .toBundle()
                launchContext.startActivity(launchIntent, options)
            } else {
                launchContext.startActivity(launchIntent)
            }

            val modeSuffix = if (decision.effectiveDisplayMode == CastProtocol.DisplayMode.VIRTUAL_SINGLE_APP) {
                "（单应用虚拟屏）"
            } else if (decision.fallbackUsed) {
                "（已降级为全屏镜像）"
            } else {
                ""
            }
            onHandoffReceived?.invoke("已启动应用：$label$modeSuffix")
            if (payload.autoStartCast) {
                onAutoStartCastRequested?.invoke(payload.packageName)
            }
            AppLaunchOutcome(
                launched = true,
                requestedDisplayMode = decision.requestedDisplayMode,
                effectiveDisplayMode = decision.effectiveDisplayMode,
                note = decision.note
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to launch app ${payload.packageName}", e)
            AppLaunchOutcome(
                launched = false,
                requestedDisplayMode = decision.requestedDisplayMode,
                effectiveDisplayMode = decision.effectiveDisplayMode,
                note = e.message ?: "启动失败"
            )
        }
    }

    override fun openUrl(payload: HandoffOpenUrlPayload): Boolean {
        return openUrlWithOutcome(payload).ok
    }

    override fun openUrlWithOutcome(payload: HandoffOpenUrlPayload): OpenUrlOutcome {
        return try {
            val uri = Uri.parse(payload.url)
            val scheme = uri.scheme?.lowercase()
            if (scheme != "http" && scheme != "https") {
                return OpenUrlOutcome(ok = false, note = "仅允许打开 http:// 或 https:// 链接")
            }
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (!canStartActivityDirectly()) {
                val title = payload.title.ifBlank { "点击打开流转链接" }
                postTapToOpenNotification(
                    title = title,
                    body = payload.url,
                    targetIntent = intent
                )
                onHandoffReceived?.invoke("后台受限，已发送通知请点击打开链接：${payload.url}")
                return OpenUrlOutcome(ok = false, note = BACKGROUND_LAUNCH_RESTRICTED_MESSAGE)
            }
            val launchContext: Context = CastAccessibilityService.getActiveInstance() ?: context
            launchContext.startActivity(intent)
            onHandoffReceived?.invoke("已打开链接：${payload.url}")
            OpenUrlOutcome(ok = true)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open URL ${payload.url}", e)
            OpenUrlOutcome(ok = false, note = e.message ?: "打开链接失败")
        }
    }

    private fun canStartActivityDirectly(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return true
        // Android explicitly exempts apps with an active bound AccessibilityService from BAL restrictions.
        if (CastAccessibilityService.isRunning()) return true
        try {
            if (Settings.canDrawOverlays(context)) return true
        } catch (_: Exception) {
        }
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
            val myPid = Process.myPid()
            val proc = am.runningAppProcesses?.firstOrNull { it.pid == myPid } ?: return false
            proc.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        } catch (_: Exception) {
            false
        }
    }

    fun postEnableAccessibilityNotification(requesterName: String): Boolean {
        val label = requesterName.trim().ifBlank { "局域网设备" }
        val notificationsAllowed = try {
            NotificationManagerCompat.from(context).areNotificationsEnabled()
        } catch (_: Exception) {
            false
        }
        if (!notificationsAllowed) {
            Log.w(TAG, "Notifications are disabled; cannot show accessibility re-enable prompt for $label")
            onHandoffReceived?.invoke("收到「$label」的恢复控制请求，但系统通知权限未开启，请手动打开无障碍服务")
            return false
        }
        val settingsIntent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return false
            val channel = NotificationChannel(
                CONTROL_ALERT_CHANNEL_ID,
                "远程控制服务恢复提醒",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "当对方设备请求恢复远程控制时，点击通知即可直达本机无障碍设置"
            }
            nm.createNotificationChannel(channel)

            val pi = PendingIntent.getActivity(
                context,
                ACCESSIBILITY_REQUEST_NOTIFICATION_ID,
                settingsIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )

            val title = context.getString(R.string.notify_enable_control_title, label)
            val body = context.getString(R.string.notify_enable_control_body)
            val notification = NotificationCompat.Builder(context, CONTROL_ALERT_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_cast_notify)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()

            nm.notify(ACCESSIBILITY_REQUEST_NOTIFICATION_ID, notification)
            onHandoffReceived?.invoke("收到「$label」的恢复控制请求，已弹出通知")
            true
        } catch (e: Exception) {
            Log.w(TAG, "Failed to post accessibility re-enable notification: ${e.message}")
            false
        }
    }

    private fun postTapToOpenNotification(title: String, body: String, targetIntent: Intent) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channel = NotificationChannel(
                HANDOFF_CHANNEL_ID,
                "流转快捷打开提醒",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "当应用处于后台受系统限制无法自动弹窗时，提供一键点击打开入口"
            }
            nm.createNotificationChannel(channel)

            val reqCode = notificationIdGen.incrementAndGet()
            val pi = PendingIntent.getActivity(
                context,
                reqCode,
                targetIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )

            val notification = NotificationCompat.Builder(context, HANDOFF_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_cast_notify)
                .setContentTitle(title)
                .setContentText(body)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()

            nm.notify(reqCode, notification)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to post handoff tap-to-open notification: ${e.message}")
        }
    }

    override fun writeClipboard(payload: HandoffClipboardPayload): Boolean {
        return try {
            mainHandler.post {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("QuestLinkCast", payload.text))
            }
            val src = if (payload.sourceDevice.isNotBlank()) " (${payload.sourceDevice})" else ""
            onHandoffReceived?.invoke("已同步剪贴板$src：${payload.text.take(40)}")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to write clipboard", e)
            false
        }
    }

    override fun readClipboard(): String {
        return try {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val clip = cm?.primaryClip
            if (clip != null && clip.itemCount > 0) {
                clip.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
            } else {
                ""
            }
        } catch (_: Exception) {
            ""
        }
    }

    fun installApk(file: File): Boolean {
        return try {
            if (!file.exists()) return false
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(intent)
            onHandoffReceived?.invoke("已拉起 APK 安装器：${file.name}")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to install APK ${file.name}", e)
            false
        }
    }

    fun openFile(file: File): Boolean {
        if (file.name.lowercase(Locale.US).endsWith(".apk")) {
            return installApk(file)
        }
        return try {
            if (!file.exists()) return false
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val ext = file.extension.lowercase(Locale.US)
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open file ${file.name}", e)
            false
        }
    }

    @Throws(IOException::class)
    fun uploadFileToPeer(
        ip: String,
        port: Int,
        token: String,
        fileName: String,
        inputStream: InputStream,
        totalBytes: Long,
        sourceDevice: String,
        onProgress: (bytesSent: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): FileTransferEntry {
        val encodedName = URLEncoder.encode(fileName, "UTF-8").replace("+", "%20")
        val encodedSource = URLEncoder.encode(sourceDevice, "UTF-8").replace("+", "%20")

        val conn = (URL("http://$ip:$port/api/files/upload").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 10_000
            readTimeout = 120_000
            doOutput = true
            setRequestProperty("Content-Type", "application/octet-stream")
            setRequestProperty(CastProtocol.HEADER_TOKEN, token)
            setRequestProperty(CastProtocol.HEADER_FILE_NAME, encodedName)
            setRequestProperty(CastProtocol.HEADER_SOURCE_DEVICE, encodedSource)
            if (totalBytes >= 0L) {
                setFixedLengthStreamingMode(totalBytes)
            } else {
                setChunkedStreamingMode(65_536)
            }
        }

        try {
            conn.outputStream.use { out ->
                val buf = ByteArray(65_536)
                var sent = 0L
                var lastReportMs = 0L
                while (true) {
                    val n = inputStream.read(buf)
                    if (n == -1) break
                    out.write(buf, 0, n)
                    sent += n
                    val now = System.currentTimeMillis()
                    if (now - lastReportMs >= 80L || sent == totalBytes) {
                        lastReportMs = now
                        onProgress(sent, totalBytes)
                    }
                }
                out.flush()
                onProgress(sent, totalBytes)
            }

            val code = conn.responseCode
            val respStream = if (code in 200..299) conn.inputStream else conn.errorStream
            val raw = respStream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IOException("HTTP $code: $raw")
            }
            val json = JSONObject(raw)
            if (!json.optBoolean("ok", false)) {
                throw IOException(json.optString("error", "Upload rejected"))
            }
            val fileObj = json.getJSONObject("file")
            return FileTransferEntry.fromJson(fileObj)
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private const val TAG = "AppHandoffManager"
        private const val HANDOFF_CHANNEL_ID = "questlinkcast_handoff_action"
        private const val CONTROL_ALERT_CHANNEL_ID = "questlinkcast_control_alert"
        private const val ACCESSIBILITY_REQUEST_NOTIFICATION_ID = 20_901
        const val BACKGROUND_LAUNCH_RESTRICTED_MESSAGE = "应用在后台受系统限制，已发送系统通知请点击打开"
    }
}
