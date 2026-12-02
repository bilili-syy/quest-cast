package com.questcast.app.data

import com.questcast.app.protocol.CastProtocol
import org.json.JSONArray
import org.json.JSONObject

data class TrustedDevice(
    val deviceId: String,
    val originalName: String,
    val customName: String = "",
    val deviceType: String = CastProtocol.DeviceType.WEB,
    val lastIp: String = "",
    val fingerprint: String = "",
    val pairedAtMs: Long = 0L,
    val lastSeenMs: Long = 0L,
    val allowControl: Boolean = false,
    val deviceSecretHash: String = ""
) {
    val displayName: String
        get() = customName.trim().ifBlank { originalName.trim().ifBlank { deviceId } }

    fun toJson(): JSONObject = JSONObject().apply {
        put("deviceId", deviceId)
        put("originalName", originalName)
        put("customName", customName)
        put("deviceType", deviceType)
        put("lastIp", lastIp)
        put("fingerprint", fingerprint)
        put("pairedAtMs", pairedAtMs)
        put("lastSeenMs", lastSeenMs)
        put("allowControl", allowControl)
        if (deviceSecretHash.isNotBlank()) put("deviceSecretHash", deviceSecretHash)
    }

    companion object {
        fun fromJson(obj: JSONObject): TrustedDevice? {
            val id = obj.optString("deviceId", "").trim()
            if (id.isEmpty()) return null
            return TrustedDevice(
                deviceId = id,
                originalName = obj.optString("originalName", ""),
                customName = obj.optString("customName", ""),
                deviceType = obj.optString("deviceType", CastProtocol.DeviceType.WEB),
                lastIp = obj.optString("lastIp", ""),
                fingerprint = obj.optString("fingerprint", ""),
                pairedAtMs = obj.optLong("pairedAtMs", 0L),
                lastSeenMs = obj.optLong("lastSeenMs", 0L),
                allowControl = obj.optBoolean("allowControl", false),
                deviceSecretHash = obj.optString("deviceSecretHash", "")
            )
        }
    }
}

class TrustedDevicesStore(
    private val store: KeyValueStore
) {
    private val lock = Any()

    fun listAll(): List<TrustedDevice> = synchronized(lock) {
        loadListLocked().sortedByDescending { maxOf(it.lastSeenMs, it.pairedAtMs) }
    }

    fun findById(deviceId: String): TrustedDevice? = synchronized(lock) {
        val key = deviceId.trim()
        if (key.isEmpty()) return null
        loadListLocked().firstOrNull { it.deviceId == key }
    }

    fun upsert(device: TrustedDevice): TrustedDevice = synchronized(lock) {
        val key = device.deviceId.trim()
        require(key.isNotEmpty()) { "deviceId must not be blank" }
        val list = loadListLocked().toMutableList()
        val existingIdx = list.indexOfFirst { it.deviceId == key }
        val merged = if (existingIdx >= 0) {
            val prev = list[existingIdx]
            device.copy(
                deviceId = key,
                originalName = device.originalName.ifBlank { prev.originalName },
                customName = device.customName.ifBlank { prev.customName },
                deviceType = device.deviceType.ifBlank { prev.deviceType },
                lastIp = device.lastIp.ifBlank { prev.lastIp },
                fingerprint = device.fingerprint.ifBlank { prev.fingerprint },
                pairedAtMs = if (prev.pairedAtMs > 0L) prev.pairedAtMs else device.pairedAtMs,
                lastSeenMs = maxOf(prev.lastSeenMs, device.lastSeenMs),
                deviceSecretHash = device.deviceSecretHash.ifBlank { prev.deviceSecretHash }
            )
        } else {
            device.copy(deviceId = key)
        }
        if (existingIdx >= 0) {
            list[existingIdx] = merged
        } else {
            list.add(merged)
        }
        saveListLocked(list)
        merged
    }

    fun rename(deviceId: String, newName: String): Boolean = synchronized(lock) {
        val key = deviceId.trim()
        val trimmedName = newName.trim()
        if (key.isEmpty() || trimmedName.isEmpty()) return false
        val list = loadListLocked().toMutableList()
        val idx = list.indexOfFirst { it.deviceId == key }
        if (idx < 0) return false
        list[idx] = list[idx].copy(customName = trimmedName)
        saveListLocked(list)
        true
    }

    fun remove(deviceId: String): Boolean = synchronized(lock) {
        val key = deviceId.trim()
        if (key.isEmpty()) return false
        val list = loadListLocked().toMutableList()
        val removed = list.removeAll { it.deviceId == key }
        if (removed) {
            saveListLocked(list)
        }
        removed
    }

    fun clear() = synchronized(lock) {
        store.remove(KEY_TRUSTED_DEVICES_JSON)
    }

    private fun loadListLocked(): List<TrustedDevice> {
        val raw = store.getString(KEY_TRUSTED_DEVICES_JSON, "")
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            val result = ArrayList<TrustedDevice>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                TrustedDevice.fromJson(obj)?.let { result.add(it) }
            }
            result
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun saveListLocked(devices: List<TrustedDevice>) {
        val arr = JSONArray()
        for (d in devices) {
            arr.put(d.toJson())
        }
        store.putString(KEY_TRUSTED_DEVICES_JSON, arr.toString())
    }

    companion object {
        private const val KEY_TRUSTED_DEVICES_JSON = "trusted_devices_json"
    }
}
