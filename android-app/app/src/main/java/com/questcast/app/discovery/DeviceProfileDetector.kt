package com.questcast.app.discovery

import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import com.questcast.app.protocol.CastProtocol
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Locale
import java.util.UUID

data class LocalDeviceProfile(
    val deviceId: String,
    val deviceName: String,
    val deviceType: String,
    val ipAddress: String
)

object DeviceProfileDetector {
    private const val PREFS_NAME = "questlinkcast_profile"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_DEVICE_NAME = "device_name"

    fun detectDeviceType(context: Context): String {
        val fingerprint = listOf(
            Build.MANUFACTURER,
            Build.BRAND,
            Build.MODEL,
            Build.DEVICE,
            Build.PRODUCT
        ).joinToString(" ").lowercase(Locale.US)

        if (fingerprint.contains("oculus") ||
            fingerprint.contains("meta") ||
            fingerprint.contains("quest") ||
            fingerprint.contains("eureka") ||
            fingerprint.contains("panther")
        ) {
            return CastProtocol.DeviceType.QUEST
        }

        val uiModeManager = context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        val isTvUiMode = uiModeManager?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
        val hasLeanback = context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
        val hasTouch = context.packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)
        if (isTvUiMode || (hasLeanback && !hasTouch)) {
            return CastProtocol.DeviceType.TV
        }

        return CastProtocol.DeviceType.PHONE
    }

    fun getOrCreateDeviceId(context: Context, deviceType: String): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_DEVICE_ID, null)
        if (!existing.isNullOrBlank()) return existing

        val prefix = deviceType.lowercase(Locale.US)
        val suffix = UUID.randomUUID().toString().replace("-", "").take(8)
        val generated = "$prefix-$suffix"
        prefs.edit().putString(KEY_DEVICE_ID, generated).apply()
        return generated
    }

    fun getDeviceName(context: Context, deviceType: String): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val custom = prefs.getString(KEY_DEVICE_NAME, null)
        if (!custom.isNullOrBlank()) return custom

        val model = Build.MODEL?.trim().orEmpty()
        val manufacturer = Build.MANUFACTURER?.trim().orEmpty()
        return when {
            deviceType == CastProtocol.DeviceType.QUEST && model.isNotEmpty() ->
                if (model.contains("Quest", ignoreCase = true)) model else "Meta $model"
            model.isNotEmpty() && manufacturer.isNotEmpty() &&
                !model.startsWith(manufacturer, ignoreCase = true) -> "$manufacturer $model"
            model.isNotEmpty() -> model
            else -> "QuestLinkCast-$deviceType"
        }
    }

    fun setCustomDeviceName(context: Context, name: String) {
        val trimmed = name.trim()
        if (trimmed.isNotEmpty()) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_DEVICE_NAME, trimmed)
                .apply()
        }
    }

    fun resolveLocalProfile(context: Context): LocalDeviceProfile {
        val type = detectDeviceType(context)
        val id = getOrCreateDeviceId(context, type)
        val name = getDeviceName(context, type)
        val ip = resolveLanIpv4Address()
        return LocalDeviceProfile(
            deviceId = id,
            deviceName = name,
            deviceType = type,
            ipAddress = ip
        )
    }

    fun resolveLanIpv4Address(): String {
        var fallback: String? = null
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return "127.0.0.1"
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                val ifaceName = iface.name.lowercase(Locale.US)
                if (ifaceName.startsWith("rmnet") ||
                    ifaceName.startsWith("ccmni") ||
                    ifaceName.startsWith("tun") ||
                    ifaceName.startsWith("ppp") ||
                    ifaceName.startsWith("dummy")
                ) {
                    continue
                }
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (ifaceName.startsWith("wlan") || ifaceName.startsWith("eth") || ifaceName.startsWith("en")) {
                            return ip
                        }
                        if (fallback == null) {
                            fallback = ip
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Fall through to fallback
        }
        return fallback ?: "127.0.0.1"
    }

    fun resolveAllLocalIpAddresses(): Set<String> {
        val result = LinkedHashSet<String>()
        result.add("127.0.0.1")
        result.add("localhost")
        result.add("::1")
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return result
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isVirtual) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    val host = addr.hostAddress?.substringBefore('%')?.lowercase(Locale.US) ?: continue
                    if (host.isNotBlank()) {
                        result.add(host)
                    }
                }
            }
        } catch (_: Exception) {
        }
        return result
    }

    fun resolveBroadcastAddresses(): List<InetAddress> {
        val result = LinkedHashSet<InetAddress>()
        try {
            result.add(InetAddress.getByName("255.255.255.255"))
        } catch (_: Exception) {
        }
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return result.toList()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                for (ifaceAddr in iface.interfaceAddresses) {
                    val broadcast = ifaceAddr.broadcast
                    if (broadcast is Inet4Address) {
                        result.add(broadcast)
                    }
                }
            }
        } catch (_: Exception) {
        }
        return result.toList()
    }
}
