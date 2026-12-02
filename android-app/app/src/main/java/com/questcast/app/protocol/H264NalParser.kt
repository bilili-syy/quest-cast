package com.questcast.app.protocol

/**
 * Pure JVM Annex-B H.264 NAL unit parser.
 * Splits 3-byte (00 00 01) and 4-byte (00 00 00 01) start-code delimited streams
 * into individual NAL units, extracts separate SPS (csd-0) and PPS (csd-1) buffers,
 * detects IDR keyframes, and determines whether codec configuration actually changed.
 */
object H264NalParser {

    const val NAL_TYPE_NON_IDR_SLICE = 1
    const val NAL_TYPE_IDR = 5
    const val NAL_TYPE_SEI = 6
    const val NAL_TYPE_SPS = 7
    const val NAL_TYPE_PPS = 8
    const val NAL_TYPE_AUD = 9

    data class NalUnit(
        val type: Int,
        val dataWithStartCode: ByteArray
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is NalUnit) return false
            return type == other.type && dataWithStartCode.contentEquals(other.dataWithStartCode)
        }

        override fun hashCode(): Int {
            var result = type
            result = 31 * result + dataWithStartCode.contentHashCode()
            return result
        }
    }

    data class ParsedFrame(
        val nalUnits: List<NalUnit>,
        val sps: ByteArray?,
        val pps: ByteArray?,
        val hasIdr: Boolean
    ) {
        val hasConfig: Boolean
            get() = sps != null || pps != null

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ParsedFrame) return false
            return nalUnits == other.nalUnits &&
                bytesEqualOrNull(sps, other.sps) &&
                bytesEqualOrNull(pps, other.pps) &&
                hasIdr == other.hasIdr
        }

        override fun hashCode(): Int {
            var result = nalUnits.hashCode()
            result = 31 * result + (sps?.contentHashCode() ?: 0)
            result = 31 * result + (pps?.contentHashCode() ?: 0)
            result = 31 * result + hasIdr.hashCode()
            return result
        }
    }

    fun parseAnnexB(data: ByteArray): List<NalUnit> {
        if (data.size < 4) return emptyList()
        val starts = ArrayList<Pair<Int, Int>>(4) // (startCodeOffset, startCodeLen)
        var i = 0
        val len = data.size
        while (i + 2 < len) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                if (i + 3 < len && data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()) {
                    starts.add(i to 4)
                    i += 4
                    continue
                } else if (data[i + 2] == 1.toByte()) {
                    starts.add(i to 3)
                    i += 3
                    continue
                }
            }
            i++
        }
        if (starts.isEmpty()) return emptyList()

        val units = ArrayList<NalUnit>(starts.size)
        for (idx in starts.indices) {
            val (startOffset, scLen) = starts[idx]
            val endOffset = if (idx + 1 < starts.size) starts[idx + 1].first else len
            val payloadOffset = startOffset + scLen
            if (payloadOffset >= endOffset) continue
            val nalType = data[payloadOffset].toInt() and 0x1F
            units.add(NalUnit(type = nalType, dataWithStartCode = data.copyOfRange(startOffset, endOffset)))
        }
        return units
    }

    fun parseFrame(data: ByteArray): ParsedFrame {
        val units = parseAnnexB(data)
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        var hasIdr = false
        for (unit in units) {
            when (unit.type) {
                NAL_TYPE_SPS -> sps = unit.dataWithStartCode
                NAL_TYPE_PPS -> pps = unit.dataWithStartCode
                NAL_TYPE_IDR -> hasIdr = true
            }
        }
        return ParsedFrame(nalUnits = units, sps = sps, pps = pps, hasIdr = hasIdr)
    }

    fun extractSpsPps(data: ByteArray): Pair<ByteArray?, ByteArray?> {
        val parsed = parseFrame(data)
        return parsed.sps to parsed.pps
    }

    fun containsIdr(data: ByteArray): Boolean {
        return parseAnnexB(data).any { it.type == NAL_TYPE_IDR }
    }

    /**
     * Returns true ONLY if non-null incoming SPS or PPS differs from the cached config.
     * Identical SPS/PPS (e.g. prepended to periodic keyframes) returns false so the
     * decoder is NOT torn down and recreated unnecessarily.
     */
    fun configChanged(
        oldSps: ByteArray?,
        oldPps: ByteArray?,
        newSps: ByteArray?,
        newPps: ByteArray?
    ): Boolean {
        if (newSps != null && !bytesEqualOrNull(oldSps, newSps)) {
            return true
        }
        if (newPps != null && !bytesEqualOrNull(oldPps, newPps)) {
            return true
        }
        return false
    }

    private fun bytesEqualOrNull(a: ByteArray?, b: ByteArray?): Boolean {
        if (a === b) return true
        if (a == null || b == null) return false
        return a.contentEquals(b)
    }
}
