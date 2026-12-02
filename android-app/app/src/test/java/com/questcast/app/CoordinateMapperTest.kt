package com.questcast.app.protocol

import org.junit.Assert.assertEquals
import org.junit.Test

class CoordinateMapperTest {

    @Test
    fun letterboxAndPillarboxAspectFitMapping() {
        // 16:9 video (1280x720) inside portrait view (1000x2000) => letterbox top/bottom
        val letterbox = CoordinateMapper.computeFitRect(1000f, 2000f, 1280, 720)
        assertEquals(0f, letterbox.left, 0.5f)
        assertEquals(1000f, letterbox.width, 0.5f)
        assertEquals(562.5f, letterbox.height, 0.5f)
        assertEquals((2000f - 562.5f) / 2f, letterbox.top, 0.5f)

        // Touch in exact center of view => (0.5, 0.5)
        val center = CoordinateMapper.viewToNormalized(500f, 1000f, 1000f, 2000f, 1280, 720)
        assertEquals(0.5, center.nx, 0.001)
        assertEquals(0.5, center.ny, 0.001)

        // Touch in top black bar => clamped to ny = 0.0
        val topBar = CoordinateMapper.viewToNormalized(500f, 10f, 1000f, 2000f, 1280, 720)
        assertEquals(0.5, topBar.nx, 0.001)
        assertEquals(0.0, topBar.ny, 0.001)

        // Portrait video (720x1280) inside wide view (2000x1000) => pillarbox left/right
        val pillarbox = CoordinateMapper.computeFitRect(2000f, 1000f, 720, 1280)
        assertEquals(0f, pillarbox.top, 0.5f)
        assertEquals(1000f, pillarbox.height, 0.5f)
        assertEquals(562.5f, pillarbox.width, 0.5f)
        assertEquals((2000f - 562.5f) / 2f, pillarbox.left, 0.5f)
    }

    @Test
    fun rotationCompensation0_90_180_270() {
        // Point (0.2, 0.1) on 1000x1000 display
        val r0 = CoordinateMapper.normalizedToDisplay(0.2, 0.1, 1000, 1000, 0)
        assertEquals(200f, r0.x, 1f)
        assertEquals(100f, r0.y, 1f)

        val r90 = CoordinateMapper.normalizedToDisplay(0.2, 0.1, 1000, 1000, 90)
        assertEquals(900f, r90.x, 1f)
        assertEquals(200f, r90.y, 1f)

        val r180 = CoordinateMapper.normalizedToDisplay(0.2, 0.1, 1000, 1000, 180)
        assertEquals(800f, r180.x, 1f)
        assertEquals(900f, r180.y, 1f)

        val r270 = CoordinateMapper.normalizedToDisplay(0.2, 0.1, 1000, 1000, 270)
        assertEquals(100f, r270.x, 1f)
        assertEquals(800f, r270.y, 1f)

        // Inverse round-trip for 90 deg
        val inv90 = CoordinateMapper.displayToNormalized(r90.x, r90.y, 1000, 1000, 90)
        assertEquals(0.2, inv90.nx, 0.01)
        assertEquals(0.1, inv90.ny, 0.01)
    }

    @Test
    fun clampsOutOfRangeAndNaN() {
        val p = CoordinateMapper.normalizedToDisplay(-5.0, 99.0, 1080, 1920, 0)
        assertEquals(0f, p.x, 0.01f)
        assertEquals(1919f, p.y, 0.01f)

        val nanPoint = CoordinateMapper.normalizedToDisplay(Double.NaN, Double.NaN, 1080, 1920, 0)
        assertEquals(0f, nanPoint.x, 0.01f)
        assertEquals(0f, nanPoint.y, 0.01f)
    }

    @Test
    fun portraitContentInside16x9ContainerAnd90_270RotationRoundTrips() {
        // Portrait video (720x1280, 9:16) inside 16:9 container (1920x1080) => pillarboxed in center
        val fit = CoordinateMapper.computeFitRect(1920f, 1080f, 720, 1280)
        assertEquals(0f, fit.top, 0.5f)
        assertEquals(1080f, fit.height, 0.5f)
        assertEquals(607.5f, fit.width, 0.5f)
        assertEquals((1920f - 607.5f) / 2f, fit.left, 0.5f)

        // Touch in left black pillarbox clamps to nx = 0.0
        val leftBar = CoordinateMapper.viewToNormalized(100f, 540f, 1920f, 1080f, 720, 1280)
        assertEquals(0.0, leftBar.nx, 0.001)
        assertEquals(0.5, leftBar.ny, 0.001)

        // Touch at top-left / bottom-right corners of fitted portrait video area
        val topLeft = CoordinateMapper.viewToNormalized(fit.left, fit.top, 1920f, 1080f, 720, 1280)
        assertEquals(0.0, topLeft.nx, 0.001)
        assertEquals(0.0, topLeft.ny, 0.001)
        val bottomRight = CoordinateMapper.viewToNormalized(fit.right, fit.bottom, 1920f, 1080f, 720, 1280)
        assertEquals(1.0, bottomRight.nx, 0.001)
        assertEquals(1.0, bottomRight.ny, 0.001)

        // 90° and 270° round-trip verification on non-square display (1080x1920)
        val testPoints = listOf(0.15 to 0.25, 0.5 to 0.5, 0.8 to 0.35, 0.25 to 0.85)
        for (rot in listOf(90, 270)) {
            for ((nx, ny) in testPoints) {
                val px = CoordinateMapper.normalizedToDisplay(nx, ny, 1080, 1920, rot)
                val back = CoordinateMapper.displayToNormalized(px.x, px.y, 1080, 1920, rot)
                assertEquals("rot=$rot nx mismatch", nx, back.nx, 0.01)
                assertEquals("rot=$rot ny mismatch", ny, back.ny, 0.01)
            }
        }
    }
}
