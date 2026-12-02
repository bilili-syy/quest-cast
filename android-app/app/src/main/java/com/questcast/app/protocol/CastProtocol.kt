package com.questcast.app.protocol

object CastProtocol {
    const val DEFAULT_HTTP_PORT = 18765
    const val DEFAULT_DISCOVERY_PORT = 18766
    const val PROTOCOL_VERSION = 1

    const val DISCOVERY_INTERVAL_MS = 2_000L
    const val PEER_STALE_TIMEOUT_MS = 8_000L

    // Binary frame protocol ("QCF1", 24-byte Big-Endian fixed header)
    const val FRAME_MAGIC = "QCF1"
    val FRAME_MAGIC_BYTES = byteArrayOf(0x51, 0x43, 0x46, 0x31)
    const val FRAME_HEADER_SIZE = 24

    const val FRAME_TYPE_VIDEO: Byte = 1
    const val FRAME_TYPE_AUDIO: Byte = 2

    const val CODEC_H264: Byte = 1
    const val CODEC_JPEG: Byte = 2
    const val CODEC_PCM_S16LE: Byte = 3

    const val FLAG_KEYFRAME: Int = 0x01
    const val FLAG_CODEC_CONFIG: Int = 0x02

    const val ROTATION_0: Int = 0
    const val ROTATION_90: Int = 1
    const val ROTATION_180: Int = 2
    const val ROTATION_270: Int = 3

    const val HEADER_TOKEN = "X-Cast-Token"
    const val HEADER_FILE_NAME = "X-File-Name"
    const val HEADER_SOURCE_DEVICE = "X-Source-Device"

    const val AUDIO_SAMPLE_RATE = 48_000
    const val AUDIO_CHANNELS = 2
    const val AUDIO_FRAME_BYTES = 3_840

    object DisplayMode {
        const val MIRROR = "MIRROR"
        const val VIRTUAL_SINGLE_APP = "VIRTUAL_SINGLE_APP"
    }

    object ControlChannel {
        const val SHIZUKU = "shizuku"
        const val ACCESSIBILITY = "accessibility"
        const val NONE = "none"
    }

    object DeviceType {
        const val QUEST = "QUEST"
        const val PHONE = "PHONE"
        const val TV = "TV"
        const val PC = "PC"
        const val WEB = "WEB"
    }

    object Capability {
        const val CAST_SEND = "CAST_SEND"
        const val CAST_RECEIVE = "CAST_RECEIVE"
        const val REMOTE_CONTROL = "REMOTE_CONTROL"
        const val APP_HANDOFF = "APP_HANDOFF"
    }

    object DiscoveryType {
        const val ANNOUNCE = "ANNOUNCE"
        const val PROBE = "PROBE"
    }

    object MsgType {
        const val HELLO = "HELLO"
        const val AUTH = "AUTH"
        const val AUTH_OK = "AUTH_OK"
        const val AUTH_FAIL = "AUTH_FAIL"
        const val STREAM_START = "STREAM_START"
        const val STREAM_STOP = "STREAM_STOP"
        const val REQUEST_KEYFRAME = "REQUEST_KEYFRAME"
        const val STREAM_METRICS = "STREAM_METRICS"
        const val STREAM_ADJUST = "STREAM_ADJUST"
        const val CONTROL_INPUT = "CONTROL_INPUT"
        const val HANDOFF_LAUNCH_APP = "HANDOFF_LAUNCH_APP"
        const val HANDOFF_OPEN_URL = "HANDOFF_OPEN_URL"
        const val HANDOFF_CLIPBOARD = "HANDOFF_CLIPBOARD"
        const val HANDOFF_FILE_RECEIVED = "HANDOFF_FILE_RECEIVED"
        const val APPS_LIST = "APPS_LIST"
        const val STATUS_UPDATE = "STATUS_UPDATE"
        const val PING = "PING"
        const val PONG = "PONG"
        const val ERROR = "ERROR"
    }

    object StreamRole {
        const val VIEWER = "VIEWER"
        const val PUBLISHER = "PUBLISHER"
    }

    object StreamCodecName {
        const val H264 = "H264"
        const val JPEG = "JPEG"
    }

    object ControlAction {
        const val TAP = "TAP"
        const val LONG_PRESS = "LONG_PRESS"
        const val SWIPE = "SWIPE"
        const val POINTER_MOVE = "POINTER_MOVE"
        const val POINTER_DOWN = "POINTER_DOWN"
        const val POINTER_UP = "POINTER_UP"
        const val SCROLL = "SCROLL"
        const val KEY_EVENT = "KEY_EVENT"
        const val TEXT_INPUT = "TEXT_INPUT"
    }

    object KeyCode {
        const val BACK = "BACK"
        const val HOME = "HOME"
        const val RECENTS = "RECENTS"
        const val ENTER = "ENTER"
        const val ESC = "ESC"
        const val VOLUME_UP = "VOLUME_UP"
        const val VOLUME_DOWN = "VOLUME_DOWN"
        const val DPAD_UP = "DPAD_UP"
        const val DPAD_DOWN = "DPAD_DOWN"
        const val DPAD_LEFT = "DPAD_LEFT"
        const val DPAD_RIGHT = "DPAD_RIGHT"
    }

    object MouseButton {
        const val LEFT = "LEFT"
        const val RIGHT = "RIGHT"
        const val MIDDLE = "MIDDLE"
    }
}
