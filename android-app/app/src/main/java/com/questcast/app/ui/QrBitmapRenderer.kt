package com.questcast.app.ui

import android.graphics.Bitmap
import com.questcast.app.protocol.QrCodeEncoder
import com.questcast.app.protocol.QrMatrix

object QrBitmapRenderer {
    private const val DEFAULT_DARK_COLOR = 0xFF151B2C.toInt()
    private const val DEFAULT_LIGHT_COLOR = 0xFFFFFFFF.toInt()

    fun render(
        text: String,
        targetSizePx: Int = 512,
        quietZoneModules: Int = 4,
        darkColor: Int = DEFAULT_DARK_COLOR,
        lightColor: Int = DEFAULT_LIGHT_COLOR
    ): Bitmap {
        val matrix = QrCodeEncoder.encode(text)
        return renderMatrix(matrix, targetSizePx, quietZoneModules, darkColor, lightColor)
    }

    fun renderMatrix(
        matrix: QrMatrix,
        targetSizePx: Int = 512,
        quietZoneModules: Int = 4,
        darkColor: Int = DEFAULT_DARK_COLOR,
        lightColor: Int = DEFAULT_LIGHT_COLOR
    ): Bitmap {
        val quiet = quietZoneModules.coerceAtLeast(2)
        val totalModules = matrix.size + quiet * 2
        val scale = (targetSizePx / totalModules).coerceAtLeast(4)
        val width = totalModules * scale
        val pixels = IntArray(width * width) { lightColor }

        for (r in 0 until matrix.size) {
            for (c in 0 until matrix.size) {
                if (!matrix.isDark(r, c)) continue
                val startY = (r + quiet) * scale
                val startX = (c + quiet) * scale
                for (dy in 0 until scale) {
                    val rowOffset = (startY + dy) * width + startX
                    for (dx in 0 until scale) {
                        pixels[rowOffset + dx] = darkColor
                    }
                }
            }
        }

        val bitmap = Bitmap.createBitmap(width, width, Bitmap.Config.ARGB_8888)
        bitmap.setPixels(pixels, 0, width, 0, 0, width, width)
        return bitmap
    }
}
