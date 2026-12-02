package com.questcast.app.protocol

data class ScreenPoint(val x: Float, val y: Float)

data class NormalizedPoint(val nx: Double, val ny: Double)

data class VideoRect(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float
) {
    val right: Float get() = left + width
    val bottom: Float get() = top + height

    fun contains(x: Float, y: Float): Boolean =
        x in left..right && y in top..bottom
}

object CoordinateMapper {

    fun clamp01(value: Double): Double = when {
        value.isNaN() -> 0.0
        value < 0.0 -> 0.0
        value > 1.0 -> 1.0
        else -> value
    }

    /**
     * Computes the aspect-fit rectangle of a video frame inside a container view,
     * accounting for letterboxing (top/bottom bars) or pillarboxing (left/right bars).
     */
    fun computeFitRect(
        viewWidth: Float,
        viewHeight: Float,
        videoWidth: Int,
        videoHeight: Int
    ): VideoRect {
        if (viewWidth <= 0f || viewHeight <= 0f) {
            return VideoRect(0f, 0f, 0f, 0f)
        }
        if (videoWidth <= 0 || videoHeight <= 0) {
            return VideoRect(0f, 0f, viewWidth, viewHeight)
        }

        val viewAspect = viewWidth / viewHeight
        val videoAspect = videoWidth.toFloat() / videoHeight.toFloat()

        return if (videoAspect > viewAspect) {
            // Letterbox (bars on top and bottom)
            val fittedWidth = viewWidth
            val fittedHeight = viewWidth / videoAspect
            val top = (viewHeight - fittedHeight) / 2f
            VideoRect(0f, top, fittedWidth, fittedHeight)
        } else {
            // Pillarbox (bars on left and right)
            val fittedHeight = viewHeight
            val fittedWidth = viewHeight * videoAspect
            val left = (viewWidth - fittedWidth) / 2f
            VideoRect(left, 0f, fittedWidth, fittedHeight)
        }
    }

    /**
     * Maps a touch coordinate in the viewer's SurfaceView to normalized [0, 1] coordinates
     * relative to the fitted video content area.
     */
    fun viewToNormalized(
        viewX: Float,
        viewY: Float,
        viewWidth: Float,
        viewHeight: Float,
        videoWidth: Int,
        videoHeight: Int
    ): NormalizedPoint {
        val rect = computeFitRect(viewWidth, viewHeight, videoWidth, videoHeight)
        if (rect.width <= 0f || rect.height <= 0f) {
            return NormalizedPoint(0.0, 0.0)
        }
        val nx = clamp01(((viewX - rect.left) / rect.width).toDouble())
        val ny = clamp01(((viewY - rect.top) / rect.height).toDouble())
        return NormalizedPoint(nx, ny)
    }

    /**
     * Maps normalized [0, 1] coordinates into physical display pixel coordinates,
     * applying rotation compensation (0, 90, 180, 270 degrees clockwise).
     */
    fun normalizedToDisplay(
        nx: Double,
        ny: Double,
        displayWidth: Int,
        displayHeight: Int,
        rotationDegrees: Int = 0
    ): ScreenPoint {
        if (displayWidth <= 0 || displayHeight <= 0) {
            return ScreenPoint(0f, 0f)
        }
        val cx = clamp01(nx)
        val cy = clamp01(ny)

        val normalizedRot = ((rotationDegrees % 360) + 360) % 360
        val (rx, ry) = when (normalizedRot) {
            90 -> Pair(1.0 - cy, cx)
            180 -> Pair(1.0 - cx, 1.0 - cy)
            270 -> Pair(cy, 1.0 - cx)
            else -> Pair(cx, cy)
        }

        val maxX = (displayWidth - 1).coerceAtLeast(0).toFloat()
        val maxY = (displayHeight - 1).coerceAtLeast(0).toFloat()
        val px = (rx * displayWidth).toFloat().coerceIn(0f, maxX)
        val py = (ry * displayHeight).toFloat().coerceIn(0f, maxY)
        return ScreenPoint(px, py)
    }

    /**
     * Inverse of normalizedToDisplay: maps physical display pixels back to [0, 1]
     * normalized coordinates accounting for rotation.
     */
    fun displayToNormalized(
        x: Float,
        y: Float,
        displayWidth: Int,
        displayHeight: Int,
        rotationDegrees: Int = 0
    ): NormalizedPoint {
        if (displayWidth <= 0 || displayHeight <= 0) {
            return NormalizedPoint(0.0, 0.0)
        }
        val rx = clamp01((x / displayWidth).toDouble())
        val ry = clamp01((y / displayHeight).toDouble())

        val normalizedRot = ((rotationDegrees % 360) + 360) % 360
        val (nx, ny) = when (normalizedRot) {
            90 -> Pair(ry, 1.0 - rx)
            180 -> Pair(1.0 - rx, 1.0 - ry)
            270 -> Pair(1.0 - ry, rx)
            else -> Pair(rx, ry)
        }
        return NormalizedPoint(clamp01(nx), clamp01(ny))
    }
}
