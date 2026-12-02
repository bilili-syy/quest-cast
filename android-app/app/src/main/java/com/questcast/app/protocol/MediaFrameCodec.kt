package com.questcast.app.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder

data class MediaFrameHeader(
    val frameType: Byte,
    val codec: Byte,
    val flags: Int,
    val rotationEnum: Int,
    val timestampUs: Long,
    val width: Int,
    val height: Int,
    val payloadLen: Int
) {
    val isKeyframe: Boolean
        get() = MediaFrameCodec.isKeyframe(flags)

    val isCodecConfig: Boolean
        get() = MediaFrameCodec.isCodecConfig(flags)

    val rotationDegrees: Int
        get() = MediaFrameCodec.rotationEnumToDegrees(rotationEnum)
}

data class MediaFrame(
    val header: MediaFrameHeader,
    val payload: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MediaFrame) return false
        return header == other.header && payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = header.hashCode()
        result = 31 * result + payload.contentHashCode()
        return result
    }
}

object MediaFrameCodec {

    fun encode(
        frameType: Byte,
        codec: Byte,
        flags: Int,
        rotationEnum: Int,
        timestampUs: Long,
        width: Int,
        height: Int,
        payload: ByteArray,
        payloadOffset: Int = 0,
        payloadLength: Int = payload.size - payloadOffset
    ): ByteArray {
        require(payloadOffset >= 0 && payloadLength >= 0 && payloadOffset + payloadLength <= payload.size) {
            "Invalid payload slice: offset=$payloadOffset, length=$payloadLength, size=${payload.size}"
        }
        require(width in 0..0xFFFF) { "Width out of uint16 range: $width" }
        require(height in 0..0xFFFF) { "Height out of uint16 range: $height" }
        require(rotationEnum in 0..3) { "Invalid rotation enum: $rotationEnum" }

        val out = ByteArray(CastProtocol.FRAME_HEADER_SIZE + payloadLength)
        val buf = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN)

        buf.put(CastProtocol.FRAME_MAGIC_BYTES) // 0..3
        buf.put(frameType)                      // 4
        buf.put(codec)                          // 5
        buf.put((flags and 0xFF).toByte())      // 6
        buf.put((rotationEnum and 0xFF).toByte()) // 7
        buf.putLong(timestampUs)                // 8..15
        buf.putShort((width and 0xFFFF).toShort())  // 16..17
        buf.putShort((height and 0xFFFF).toShort()) // 18..19
        buf.putInt(payloadLength)               // 20..23

        if (payloadLength > 0) {
            System.arraycopy(payload, payloadOffset, out, CastProtocol.FRAME_HEADER_SIZE, payloadLength)
        }
        return out
    }

    fun decodeHeader(bytes: ByteArray): MediaFrameHeader {
        require(bytes.size >= CastProtocol.FRAME_HEADER_SIZE) {
            "Frame too short: ${bytes.size} bytes (minimum ${CastProtocol.FRAME_HEADER_SIZE})"
        }
        for (i in 0 until 4) {
            if (bytes[i] != CastProtocol.FRAME_MAGIC_BYTES[i]) {
                throw IllegalArgumentException("Invalid frame magic header")
            }
        }
        val buf = ByteBuffer.wrap(bytes, 4, CastProtocol.FRAME_HEADER_SIZE - 4)
            .order(ByteOrder.BIG_ENDIAN)

        val frameType = buf.get()
        val codec = buf.get()
        val flags = buf.get().toInt() and 0xFF
        val rotationEnum = buf.get().toInt() and 0xFF
        val timestampUs = buf.long
        val width = buf.short.toInt() and 0xFFFF
        val height = buf.short.toInt() and 0xFFFF
        val payloadLenUnsigned = buf.int.toLong() and 0xFFFFFFFFL

        require(payloadLenUnsigned <= Int.MAX_VALUE) {
            "Payload length exceeds supported limit: $payloadLenUnsigned"
        }

        return MediaFrameHeader(
            frameType = frameType,
            codec = codec,
            flags = flags,
            rotationEnum = rotationEnum,
            timestampUs = timestampUs,
            width = width,
            height = height,
            payloadLen = payloadLenUnsigned.toInt()
        )
    }

    fun decode(bytes: ByteArray): MediaFrame {
        val header = decodeHeader(bytes)
        val actualPayloadLen = bytes.size - CastProtocol.FRAME_HEADER_SIZE
        require(actualPayloadLen == header.payloadLen) {
            "Payload length mismatch: header=${header.payloadLen}, actual=$actualPayloadLen"
        }
        val payload = ByteArray(header.payloadLen)
        if (header.payloadLen > 0) {
            System.arraycopy(bytes, CastProtocol.FRAME_HEADER_SIZE, payload, 0, header.payloadLen)
        }
        return MediaFrame(header = header, payload = payload)
    }

    fun isKeyframe(flags: Int): Boolean = (flags and CastProtocol.FLAG_KEYFRAME) != 0

    fun isCodecConfig(flags: Int): Boolean = (flags and CastProtocol.FLAG_CODEC_CONFIG) != 0

    fun degreesToRotationEnum(degrees: Int): Int {
        val normalized = ((degrees % 360) + 360) % 360
        return when (normalized) {
            90 -> CastProtocol.ROTATION_90
            180 -> CastProtocol.ROTATION_180
            270 -> CastProtocol.ROTATION_270
            else -> CastProtocol.ROTATION_0
        }
    }

    fun rotationEnumToDegrees(rotationEnum: Int): Int = when (rotationEnum) {
        CastProtocol.ROTATION_90 -> 90
        CastProtocol.ROTATION_180 -> 180
        CastProtocol.ROTATION_270 -> 270
        else -> 0
    }
}
