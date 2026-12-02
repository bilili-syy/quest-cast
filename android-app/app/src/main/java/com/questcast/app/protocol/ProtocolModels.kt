package com.questcast.app.protocol

import org.json.JSONArray
import org.json.JSONObject

data class DiscoveryPacket(
    val type: String = CastProtocol.DiscoveryType.ANNOUNCE,
    val protocolVersion: Int = CastProtocol.PROTOCOL_VERSION,
    val deviceId: String,
    val deviceName: String,
    val deviceType: String,
    val httpPort: Int = CastProtocol.DEFAULT_HTTP_PORT,
    val capabilities: List<String> = emptyList(),
    val streaming: Boolean = false,
    val controlEnabled: Boolean = false,
    val timestampMs: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("type", type)
        put("protocolVersion", protocolVersion)
        put("deviceId", deviceId)
        put("deviceName", deviceName)
        put("deviceType", deviceType)
        put("httpPort", httpPort)
        put("capabilities", JSONArray(capabilities))
        put("streaming", streaming)
        put("controlEnabled", controlEnabled)
        put("timestampMs", timestampMs)
    }

    fun toJsonString(): String = toJson().toString()

    companion object {
        fun fromJson(json: JSONObject): DiscoveryPacket {
            val caps = mutableListOf<String>()
            val capsArray = json.optJSONArray("capabilities")
            if (capsArray != null) {
                for (i in 0 until capsArray.length()) {
                    caps.add(capsArray.optString(i))
                }
            }
            return DiscoveryPacket(
                type = json.optString("type", CastProtocol.DiscoveryType.ANNOUNCE),
                protocolVersion = json.optInt("protocolVersion", CastProtocol.PROTOCOL_VERSION),
                deviceId = json.optString("deviceId", ""),
                deviceName = json.optString("deviceName", "Unknown Device"),
                deviceType = json.optString("deviceType", CastProtocol.DeviceType.PHONE),
                httpPort = json.optInt("httpPort", CastProtocol.DEFAULT_HTTP_PORT),
                capabilities = caps,
                streaming = json.optBoolean("streaming", false),
                controlEnabled = json.optBoolean("controlEnabled", false),
                timestampMs = json.optLong("timestampMs", System.currentTimeMillis())
            )
        }

        fun fromJsonString(raw: String): DiscoveryPacket = fromJson(JSONObject(raw))
    }
}

data class PairRequest(
    val clientId: String,
    val clientName: String,
    val clientType: String,
    val pin: String = "",
    val wantControl: Boolean = false,
    val mode: String = "",
    val clientPort: Int = CastProtocol.DEFAULT_HTTP_PORT,
    val reciprocalDeviceSecret: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("clientId", clientId)
        put("clientName", clientName)
        put("clientType", clientType)
        put("pin", pin)
        put("wantControl", wantControl)
        if (mode.isNotBlank()) put("mode", mode)
        put("clientPort", clientPort)
        if (reciprocalDeviceSecret.isNotBlank()) put("reciprocalDeviceSecret", reciprocalDeviceSecret)
    }

    companion object {
        fun fromJson(json: JSONObject): PairRequest = PairRequest(
            clientId = json.optString("clientId", ""),
            clientName = json.optString("clientName", "Unknown Client"),
            clientType = json.optString("clientType", CastProtocol.DeviceType.WEB),
            pin = json.optString("pin", ""),
            wantControl = json.optBoolean("wantControl", false),
            mode = json.optString("mode", "").trim(),
            clientPort = json.optInt("clientPort", CastProtocol.DEFAULT_HTTP_PORT).coerceIn(1, 65535),
            reciprocalDeviceSecret = json.optString("reciprocalDeviceSecret", "").trim()
        )

        fun fromJsonString(raw: String): PairRequest = fromJson(JSONObject(raw))
    }
}

data class DeviceAuthRequest(
    val deviceId: String,
    val deviceSecret: String,
    val clientId: String = deviceId,
    val clientName: String = "",
    val clientType: String = CastProtocol.DeviceType.PHONE
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("deviceId", deviceId)
        put("clientId", clientId.ifBlank { deviceId })
        put("deviceSecret", deviceSecret)
        if (clientName.isNotBlank()) put("clientName", clientName)
        if (clientType.isNotBlank()) put("clientType", clientType)
    }

    companion object {
        fun fromJson(json: JSONObject): DeviceAuthRequest {
            val devId = json.optString("deviceId", "").trim()
                .ifBlank { json.optString("clientId", "").trim() }
            return DeviceAuthRequest(
                deviceId = devId,
                deviceSecret = json.optString("deviceSecret", "").trim(),
                clientId = json.optString("clientId", devId).trim().ifBlank { devId },
                clientName = json.optString("clientName", "").trim(),
                clientType = json.optString("clientType", CastProtocol.DeviceType.WEB).trim()
            )
        }

        fun fromJsonString(raw: String): DeviceAuthRequest = fromJson(JSONObject(raw))
    }
}

data class PairResponse(
    val ok: Boolean,
    val sessionToken: String? = null,
    val expiresAtMs: Long = 0L,
    val permissions: List<String> = emptyList(),
    val error: String? = null,
    val retryAfterMs: Long = 0L,
    val deviceSecret: String? = null,
    val deviceId: String? = null,
    val deviceName: String? = null,
    val deviceType: String? = null,
    val code: String? = null
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("ok", ok)
        if (sessionToken != null) put("sessionToken", sessionToken)
        if (expiresAtMs > 0L) put("expiresAtMs", expiresAtMs)
        put("permissions", JSONArray(permissions))
        if (error != null) put("error", error)
        if (retryAfterMs > 0L) put("retryAfterMs", retryAfterMs)
        if (deviceSecret != null) put("deviceSecret", deviceSecret)
        if (deviceId != null) put("deviceId", deviceId)
        if (deviceName != null) put("deviceName", deviceName)
        if (deviceType != null) put("deviceType", deviceType)
        if (code != null) put("code", code)
    }

    companion object {
        private fun optNullableString(json: JSONObject, key: String): String? {
            return if (json.has(key) && !json.isNull(key)) {
                json.optString(key).takeIf { it.isNotEmpty() }
            } else null
        }

        fun fromJson(json: JSONObject): PairResponse {
            val perms = mutableListOf<String>()
            val permsArray = json.optJSONArray("permissions")
            if (permsArray != null) {
                for (i in 0 until permsArray.length()) {
                    perms.add(permsArray.optString(i))
                }
            }
            return PairResponse(
                ok = json.optBoolean("ok", false),
                sessionToken = optNullableString(json, "sessionToken"),
                expiresAtMs = json.optLong("expiresAtMs", 0L),
                permissions = perms,
                error = optNullableString(json, "error"),
                retryAfterMs = json.optLong("retryAfterMs", 0L),
                deviceSecret = optNullableString(json, "deviceSecret"),
                deviceId = optNullableString(json, "deviceId"),
                deviceName = optNullableString(json, "deviceName"),
                deviceType = optNullableString(json, "deviceType"),
                code = optNullableString(json, "code")
            )
        }

        fun fromJsonString(raw: String): PairResponse = fromJson(JSONObject(raw))
    }
}

data class WsEnvelope(
    val type: String,
    val requestId: String? = null,
    val token: String? = null,
    val payload: JSONObject = JSONObject()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("type", type)
        if (!requestId.isNullOrEmpty()) put("requestId", requestId)
        if (!token.isNullOrEmpty()) put("token", token)
        put("payload", payload)
    }

    fun toJsonString(): String = toJson().toString()

    companion object {
        fun fromJson(json: JSONObject): WsEnvelope {
            val reqId = if (json.has("requestId") && !json.isNull("requestId")) {
                json.optString("requestId")
            } else null
            val tok = if (json.has("token") && !json.isNull("token")) {
                json.optString("token")
            } else null
            val payloadObj = json.optJSONObject("payload") ?: JSONObject()
            return WsEnvelope(
                type = json.optString("type", ""),
                requestId = reqId,
                token = tok,
                payload = payloadObj
            )
        }

        fun fromJsonString(raw: String): WsEnvelope = fromJson(JSONObject(raw))
    }
}

data class StreamStartPayload(
    val role: String = CastProtocol.StreamRole.VIEWER,
    val codec: String = CastProtocol.StreamCodecName.H264,
    val width: Int = 1280,
    val height: Int = 720,
    val fps: Int = 30,
    val bitrateKbps: Int = 4000,
    val audio: Boolean = false,
    val displayMode: String = "MIRROR",
    val sourceDeviceName: String = "",
    val encoderName: String = "",
    val controlEnabled: Boolean = false,
    val accessibilityActive: Boolean = false,
    val controlChannel: String = CastProtocol.ControlChannel.NONE
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("role", role)
        put("codec", codec)
        put("width", width)
        put("height", height)
        put("fps", fps)
        put("bitrateKbps", bitrateKbps)
        put("audio", audio)
        put("displayMode", displayMode)
        if (sourceDeviceName.isNotBlank()) put("sourceDeviceName", sourceDeviceName)
        if (encoderName.isNotBlank()) put("encoderName", encoderName)
        put("controlEnabled", controlEnabled)
        put("accessibilityActive", accessibilityActive)
        put("controlChannel", controlChannel)
    }

    companion object {
        fun fromJson(json: JSONObject): StreamStartPayload {
            val accActive = json.optBoolean("accessibilityActive", false)
            val channel = json.optString("controlChannel", "").trim().ifBlank {
                if (accActive) CastProtocol.ControlChannel.ACCESSIBILITY else CastProtocol.ControlChannel.NONE
            }
            return StreamStartPayload(
                role = json.optString("role", CastProtocol.StreamRole.VIEWER),
                codec = json.optString("codec", CastProtocol.StreamCodecName.H264),
                width = json.optInt("width", 1280),
                height = json.optInt("height", 720),
                fps = json.optInt("fps", 30),
                bitrateKbps = json.optInt("bitrateKbps", 4000),
                audio = json.optBoolean("audio", false),
                displayMode = json.optString("displayMode", "MIRROR"),
                sourceDeviceName = json.optString("sourceDeviceName", ""),
                encoderName = json.optString("encoderName", ""),
                controlEnabled = json.optBoolean("controlEnabled", false),
                accessibilityActive = accActive,
                controlChannel = channel
            )
        }
    }
}

data class ControlInputPayload(
    val action: String,
    val nx: Double = 0.0,
    val ny: Double = 0.0,
    val nx2: Double = 0.0,
    val ny2: Double = 0.0,
    val durationMs: Long = 100L,
    val button: String = CastProtocol.MouseButton.LEFT,
    val deltaX: Double = 0.0,
    val deltaY: Double = 0.0,
    val keyCode: String = "",
    val text: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("action", action)
        put("nx", nx)
        put("ny", ny)
        put("nx2", nx2)
        put("ny2", ny2)
        put("durationMs", durationMs)
        put("button", button)
        put("deltaX", deltaX)
        put("deltaY", deltaY)
        put("keyCode", keyCode)
        put("text", text)
    }

    companion object {
        fun fromJson(json: JSONObject): ControlInputPayload = ControlInputPayload(
            action = json.optString("action", ""),
            nx = json.optDouble("nx", 0.0),
            ny = json.optDouble("ny", 0.0),
            nx2 = json.optDouble("nx2", 0.0),
            ny2 = json.optDouble("ny2", 0.0),
            durationMs = json.optLong("durationMs", 100L),
            button = json.optString("button", CastProtocol.MouseButton.LEFT),
            deltaX = json.optDouble("deltaX", 0.0),
            deltaY = json.optDouble("deltaY", 0.0),
            keyCode = json.optString("keyCode", ""),
            text = json.optString("text", "")
        )
    }
}

data class HandoffLaunchAppPayload(
    val packageName: String,
    val appName: String = "",
    val autoStartCast: Boolean = true,
    val displayMode: String = "MIRROR"
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("packageName", packageName)
        put("appName", appName)
        put("autoStartCast", autoStartCast)
        put("displayMode", displayMode)
    }

    companion object {
        fun fromJson(json: JSONObject): HandoffLaunchAppPayload = HandoffLaunchAppPayload(
            packageName = json.optString("packageName", ""),
            appName = json.optString("appName", ""),
            autoStartCast = json.optBoolean("autoStartCast", true),
            displayMode = json.optString("displayMode", "MIRROR")
        )
    }
}

data class HandoffOpenUrlPayload(
    val url: String,
    val title: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("url", url)
        put("title", title)
    }

    companion object {
        fun fromJson(json: JSONObject): HandoffOpenUrlPayload = HandoffOpenUrlPayload(
            url = json.optString("url", ""),
            title = json.optString("title", "")
        )
    }
}

data class HandoffClipboardPayload(
    val text: String,
    val sourceDevice: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("text", text)
        put("sourceDevice", sourceDevice)
    }

    companion object {
        fun fromJson(json: JSONObject): HandoffClipboardPayload = HandoffClipboardPayload(
            text = json.optString("text", ""),
            sourceDevice = json.optString("sourceDevice", "")
        )
    }
}

data class AppEntry(
    val packageName: String,
    val appName: String
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("packageName", packageName)
        put("appName", appName)
    }

    companion object {
        fun fromJson(json: JSONObject): AppEntry = AppEntry(
            packageName = json.optString("packageName", ""),
            appName = json.optString("appName", "")
        )

        fun listFromJsonArray(array: JSONArray): List<AppEntry> {
            val result = ArrayList<AppEntry>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                result.add(fromJson(obj))
            }
            return result
        }

        fun listToJsonArray(apps: List<AppEntry>): JSONArray {
            val arr = JSONArray()
            for (app in apps) {
                arr.put(app.toJson())
            }
            return arr
        }
    }
}

data class StreamMetricsPayload(
    val fps: Int = 0,
    val rttMs: Int = 0,
    val droppedFrames: Int = 0,
    val queueDepth: Int = 0
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("fps", fps)
        put("rttMs", rttMs)
        put("droppedFrames", droppedFrames)
        put("queueDepth", queueDepth)
    }

    companion object {
        fun fromJson(json: JSONObject): StreamMetricsPayload = StreamMetricsPayload(
            fps = json.optInt("fps", 0),
            rttMs = json.optInt("rttMs", 0),
            droppedFrames = json.optInt("droppedFrames", 0),
            queueDepth = json.optInt("queueDepth", 0)
        )
    }
}

data class StreamAdjustPayload(
    val targetBitrateKbps: Int,
    val reason: String = "STABLE"
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("targetBitrateKbps", targetBitrateKbps)
        put("reason", reason)
    }

    companion object {
        fun fromJson(json: JSONObject): StreamAdjustPayload = StreamAdjustPayload(
            targetBitrateKbps = json.optInt("targetBitrateKbps", 4000),
            reason = json.optString("reason", "STABLE")
        )
    }
}

data class FileTransferEntry(
    val fileId: String,
    val fileName: String,
    val sizeBytes: Long,
    val sha256: String,
    val isApk: Boolean,
    val sourceDevice: String = "",
    val receivedAtMs: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("fileId", fileId)
        put("fileName", fileName)
        put("sizeBytes", sizeBytes)
        put("sha256", sha256)
        put("isApk", isApk)
        put("sourceDevice", sourceDevice)
        put("receivedAtMs", receivedAtMs)
    }

    companion object {
        fun fromJson(json: JSONObject): FileTransferEntry = FileTransferEntry(
            fileId = json.optString("fileId", ""),
            fileName = json.optString("fileName", ""),
            sizeBytes = json.optLong("sizeBytes", 0L),
            sha256 = json.optString("sha256", ""),
            isApk = json.optBoolean("isApk", false),
            sourceDevice = json.optString("sourceDevice", ""),
            receivedAtMs = json.optLong("receivedAtMs", 0L)
        )

        fun listFromJsonArray(array: JSONArray): List<FileTransferEntry> {
            val result = ArrayList<FileTransferEntry>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                result.add(fromJson(obj))
            }
            return result
        }

        fun listToJsonArray(files: List<FileTransferEntry>): JSONArray {
            val arr = JSONArray()
            for (file in files) {
                arr.put(file.toJson())
            }
            return arr
        }
    }
}
