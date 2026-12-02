package com.questcast.app.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaFrameCodecTest {

    @Test
    fun encodeAndDecodeRoundTripBigEndianMatchesProtocolSpec() {
        val payload = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1F)
        val tsUs = 1_732_690_000_123_456L

        val encoded = MediaFrameCodec.encode(
            frameType = CastProtocol.FRAME_TYPE_VIDEO,
            codec = CastProtocol.CODEC_H264,
            flags = CastProtocol.FLAG_KEYFRAME or CastProtocol.FLAG_CODEC_CONFIG,
            rotationEnum = CastProtocol.ROTATION_90,
            timestampUs = tsUs,
            width = 1920,
            height = 1080,
            payload = payload
        )

        assertEquals(24 + payload.size, encoded.size)
        // Magic "QCF1"
        assertEquals(0x51.toByte(), encoded[0])
        assertEquals(0x43.toByte(), encoded[1])
        assertEquals(0x46.toByte(), encoded[2])
        assertEquals(0x31.toByte(), encoded[3])
        // Width 1920 = 0x0780 big-endian at offsets 16..17
        assertEquals(0x07.toByte(), encoded[16])
        assertEquals(0x80.toByte(), encoded[17])
        // Height 1080 = 0x0438 big-endian at offsets 18..19
        assertEquals(0x04.toByte(), encoded[18])
        assertEquals(0x38.toByte(), encoded[19])
        // Payload length 8 at offsets 20..23
        assertEquals(0x00.toByte(), encoded[20])
        assertEquals(0x00.toByte(), encoded[21])
        assertEquals(0x00.toByte(), encoded[22])
        assertEquals(0x08.toByte(), encoded[23])

        val decoded = MediaFrameCodec.decode(encoded)
        assertEquals(CastProtocol.FRAME_TYPE_VIDEO, decoded.header.frameType)
        assertEquals(CastProtocol.CODEC_H264, decoded.header.codec)
        assertTrue(decoded.header.isKeyframe)
        assertTrue(decoded.header.isCodecConfig)
        assertEquals(90, decoded.header.rotationDegrees)
        assertEquals(tsUs, decoded.header.timestampUs)
        assertEquals(1920, decoded.header.width)
        assertEquals(1080, decoded.header.height)
        assertEquals(payload.size, decoded.header.payloadLen)
        assertArrayEquals(payload, decoded.payload)
    }

    @Test(expected = IllegalArgumentException::class)
    fun decodeRejectsInvalidMagic() {
        val bad = ByteArray(24)
        bad[0] = 'X'.code.toByte()
        MediaFrameCodec.decode(bad)
    }

    @Test(expected = IllegalArgumentException::class)
    fun decodeRejectsShortBuffer() {
        MediaFrameCodec.decode(ByteArray(12))
    }

    @Test(expected = IllegalArgumentException::class)
    fun decodeRejectsPayloadLengthMismatch() {
        val valid = MediaFrameCodec.encode(
            frameType = CastProtocol.FRAME_TYPE_VIDEO,
            codec = CastProtocol.CODEC_JPEG,
            flags = CastProtocol.FLAG_KEYFRAME,
            rotationEnum = CastProtocol.ROTATION_0,
            timestampUs = 100L,
            width = 640,
            height = 360,
            payload = byteArrayOf(1, 2, 3, 4)
        )
        // Truncate 1 byte
        MediaFrameCodec.decode(valid.copyOf(valid.size - 1))
    }

    @Test
    fun flagAndRotationHelpersWorkCorrectly() {
        assertTrue(MediaFrameCodec.isKeyframe(CastProtocol.FLAG_KEYFRAME))
        assertFalse(MediaFrameCodec.isCodecConfig(CastProtocol.FLAG_KEYFRAME))
        assertTrue(MediaFrameCodec.isCodecConfig(CastProtocol.FLAG_CODEC_CONFIG))
        assertEquals(CastProtocol.ROTATION_0, MediaFrameCodec.degreesToRotationEnum(0))
        assertEquals(CastProtocol.ROTATION_90, MediaFrameCodec.degreesToRotationEnum(90))
        assertEquals(CastProtocol.ROTATION_180, MediaFrameCodec.degreesToRotationEnum(180))
        assertEquals(CastProtocol.ROTATION_270, MediaFrameCodec.degreesToRotationEnum(270))
        assertEquals(CastProtocol.ROTATION_270, MediaFrameCodec.degreesToRotationEnum(-90))
        assertEquals(270, MediaFrameCodec.rotationEnumToDegrees(CastProtocol.ROTATION_270))
    }
}
