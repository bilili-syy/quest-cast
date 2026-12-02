package com.questcast.app.protocol

import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin offline ISO/IEC 18004 QR Code encoder (Byte Mode, Error Correction Level L,
 * Versions 1 to 6). Has zero Android framework dependencies so it can be unit-tested on JVM.
 */
data class QrMatrix(
    val version: Int,
    val size: Int,
    val modules: BooleanArray
) {
    fun isDark(row: Int, col: Int): Boolean {
        if (row !in 0 until size || col !in 0 until size) return false
        return modules[row * size + col]
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is QrMatrix) return false
        return version == other.version && size == other.size && modules.contentEquals(other.modules)
    }

    override fun hashCode(): Int {
        var result = version
        result = 31 * result + size
        result = 31 * result + modules.contentHashCode()
        return result
    }
}

object QrCodeEncoder {

    private data class VersionMeta(
        val version: Int,
        val size: Int,
        val dataCw: Int,
        val ecCwPerBlock: Int,
        val blocks: Int = 1,
        val alignCenter: Int = -1
    )

    private val VERSIONS = arrayOf(
        VersionMeta(1, 21, 19, 7, blocks = 1, alignCenter = -1),
        VersionMeta(2, 25, 34, 10, blocks = 1, alignCenter = 18),
        VersionMeta(3, 29, 55, 15, blocks = 1, alignCenter = 22),
        VersionMeta(4, 33, 80, 20, blocks = 1, alignCenter = 26),
        VersionMeta(5, 37, 108, 26, blocks = 1, alignCenter = 30),
        VersionMeta(6, 41, 136, 18, blocks = 2, alignCenter = 34)
    )

    private val GF_EXP = IntArray(512)
    private val GF_LOG = IntArray(256)

    init {
        var x = 1
        for (i in 0 until 255) {
            GF_EXP[i] = x
            GF_LOG[x] = i
            x = x shl 1
            if ((x and 0x100) != 0) {
                x = x xor 0x11D
            }
        }
        for (i in 255 until 512) {
            GF_EXP[i] = GF_EXP[i - 255]
        }
    }

    private fun gfMul(a: Int, b: Int): Int {
        if (a == 0 || b == 0) return 0
        return GF_EXP[GF_LOG[a] + GF_LOG[b]]
    }

    private fun rsRemainder(data: IntArray, ecCount: Int): IntArray {
        var gen = intArrayOf(1)
        for (i in 0 until ecCount) {
            val next = IntArray(gen.size + 1)
            val factor = GF_EXP[i]
            for (j in gen.indices) {
                next[j] = next[j] xor gen[j]
                next[j + 1] = next[j + 1] xor gfMul(gen[j], factor)
            }
            gen = next
        }

        val rem = IntArray(ecCount)
        for (byteVal in data) {
            val coef = byteVal xor rem[0]
            for (j in 0 until ecCount - 1) {
                rem[j] = rem[j + 1]
            }
            rem[ecCount - 1] = 0
            if (coef != 0) {
                for (j in 0 until ecCount) {
                    rem[j] = rem[j] xor gfMul(gen[j + 1], coef)
                }
            }
        }
        return rem
    }

    fun encode(text: String): QrMatrix {
        val rawBytes = text.toByteArray(StandardCharsets.UTF_8)
        // Byte mode header is 4 bits mode + 8 bits length = 12 bits (+ 4-bit terminator fits in 2 bytes)
        val meta = VERSIONS.firstOrNull { rawBytes.size + 2 <= it.dataCw } ?: VERSIONS.last()
        val maxPayloadLen = (meta.dataCw - 2).coerceAtLeast(0)
        val payloadLen = minOf(rawBytes.size, maxPayloadLen)

        val bits = ArrayList<Int>(meta.dataCw * 8)
        fun pushBits(value: Int, length: Int) {
            for (i in length - 1 downTo 0) {
                bits.add((value ushr i) and 1)
            }
        }

        pushBits(0b0100, 4) // Byte mode
        pushBits(payloadLen, 8)
        for (i in 0 until payloadLen) {
            pushBits(rawBytes[i].toInt() and 0xFF, 8)
        }
        val terminatorLen = minOf(4, meta.dataCw * 8 - bits.size)
        pushBits(0, terminatorLen)
        while (bits.size % 8 != 0) {
            bits.add(0)
        }

        val dataCw = IntArray(meta.dataCw)
        val populatedBytes = bits.size / 8
        for (i in 0 until populatedBytes) {
            var byteVal = 0
            for (b in 0 until 8) {
                byteVal = (byteVal shl 1) or bits[i * 8 + b]
            }
            dataCw[i] = byteVal
        }
        val padBytes = intArrayOf(0xEC, 0x11)
        var padIdx = 0
        for (i in populatedBytes until meta.dataCw) {
            dataCw[i] = padBytes[padIdx and 1]
            padIdx++
        }

        val blockDataLen = meta.dataCw / meta.blocks
        val dataBlocks = Array(meta.blocks) { b ->
            dataCw.copyOfRange(b * blockDataLen, (b + 1) * blockDataLen)
        }
        val ecBlocks = Array(meta.blocks) { b ->
            rsRemainder(dataBlocks[b], meta.ecCwPerBlock)
        }

        val codewords = IntArray(meta.dataCw + meta.blocks * meta.ecCwPerBlock)
        var cwPos = 0
        for (i in 0 until blockDataLen) {
            for (b in 0 until meta.blocks) {
                codewords[cwPos++] = dataBlocks[b][i]
            }
        }
        for (i in 0 until meta.ecCwPerBlock) {
            for (b in 0 until meta.blocks) {
                codewords[cwPos++] = ecBlocks[b][i]
            }
        }

        val n = meta.size
        val modules = BooleanArray(n * n)
        val isFunc = BooleanArray(n * n)

        fun setMod(r: Int, c: Int, dark: Boolean, func: Boolean) {
            if (r !in 0 until n || c !in 0 until n) return
            val idx = r * n + c
            modules[idx] = dark
            if (func) isFunc[idx] = true
        }

        fun drawFinder(topRow: Int, topCol: Int) {
            for (r in -1..7) {
                for (c in -1..7) {
                    val inside = r in 0..6 && c in 0..6
                    val dark = inside && (
                        r == 0 || r == 6 || c == 0 || c == 6 ||
                            (r in 2..4 && c in 2..4)
                        )
                    setMod(topRow + r, topCol + c, dark, func = true)
                }
            }
        }

        drawFinder(0, 0)
        drawFinder(0, n - 7)
        drawFinder(n - 7, 0)

        // Timing patterns
        for (i in 8 until n - 8) {
            setMod(6, i, i % 2 == 0, func = true)
            setMod(i, 6, i % 2 == 0, func = true)
        }

        // Dark module
        setMod(n - 8, 8, dark = true, func = true)

        // Alignment pattern (Versions 2..6)
        if (meta.alignCenter >= 0) {
            val center = meta.alignCenter
            for (dr in -2..2) {
                for (dc in -2..2) {
                    val dark = maxOf(kotlin.math.abs(dr), kotlin.math.abs(dc)) != 1
                    setMod(center + dr, center + dc, dark, func = true)
                }
            }
        }

        // Reserve format info cells
        for (i in 0..8) {
            if (i != 6) {
                isFunc[8 * n + i] = true
                isFunc[i * n + 8] = true
            }
        }
        for (i in 0 until 8) {
            isFunc[8 * n + (n - 1 - i)] = true
            isFunc[(n - 1 - i) * n + 8] = true
        }

        // Place data bits in standard zig-zag order with Mask 0 ((r + c) % 2 == 0)
        var bitIdx = 0
        val totalBits = codewords.size * 8
        var right = n - 1
        while (right >= 1) {
            if (right == 6) right = 5
            val upward = ((n - 1 - right) shr 1) % 2 == 0
            for (step in 0 until n) {
                val r = if (upward) n - 1 - step else step
                for (dx in 0..1) {
                    val c = right - dx
                    if (isFunc[r * n + c]) continue
                    var bit = 0
                    if (bitIdx < totalBits) {
                        bit = (codewords[bitIdx ushr 3] ushr (7 - (bitIdx and 7))) and 1
                        bitIdx++
                    }
                    if ((r + c) % 2 == 0) bit = bit xor 1
                    setMod(r, c, bit == 1, func = false)
                }
            }
            right -= 2
        }

        // Format info for EC-L (01) + Mask 0 (000) -> BCH + mask 0x5412 = 0x77C4
        val fmtBits = 0x77C4
        for (i in 0..5) setMod(8, i, ((fmtBits ushr (14 - i)) and 1) == 1, func = true)
        setMod(8, 7, ((fmtBits ushr 8) and 1) == 1, func = true)
        setMod(8, 8, ((fmtBits ushr 7) and 1) == 1, func = true)
        setMod(7, 8, ((fmtBits ushr 6) and 1) == 1, func = true)
        for (i in 0..5) setMod(5 - i, 8, ((fmtBits ushr (5 - i)) and 1) == 1, func = true)
        for (i in 0 until 8) setMod(8, n - 1 - i, ((fmtBits ushr i) and 1) == 1, func = true)
        for (i in 0 until 7) setMod(n - 1 - i, 8, ((fmtBits ushr (14 - i)) and 1) == 1, func = true)

        return QrMatrix(version = meta.version, size = n, modules = modules)
    }
}
