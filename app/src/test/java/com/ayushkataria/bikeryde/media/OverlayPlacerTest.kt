package com.ayushkataria.bikeryde.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayPlacerTest {

    private val cols = 27
    private val rows = 48

    private fun cells(value: (x: Float, y: Float) -> Float) = FloatArray(cols * rows) {
        value((it % cols + 0.5f) / cols, (it / cols + 0.5f) / rows)
    }

    private fun grid(
        brightness: Float = 0.4f,
        subject: (Float, Float) -> Float = { _, _ -> 0f },
        detail: (Float, Float) -> Float
    ) = PhotoGrid(cols, rows, cells(detail), cells { _, _ -> brightness }, cells(subject))

    private fun place(
        grid: PhotoGrid?,
        position: OverlayPosition = OverlayPosition.AUTO,
        hasCaptions: Boolean = false,
        routeAspect: Float = 1f
    ) = OverlayPlacer.place(grid, routeAspect, 16f / 9f, position, hasCaptions)

    private val OverlayPlacement.top get() = minOf(stats.top, route.top)
    private val OverlayPlacement.bottom get() = maxOf(stats.bottom, route.bottom)

    @Test
    fun calmTopIsChosen() {
        val result = place(grid { _, y -> if (y < 0.55f) 0.02f else 0.9f })
        assertTrue(result.bottom <= 0.6f)
        assertTrue("stats go above the route by default", result.stats.bottom < result.route.top)
    }

    @Test
    fun calmBottomIsChosen() {
        val result = place(grid { _, y -> if (y > 0.45f) 0.02f else 0.9f })
        assertTrue(result.top >= 0.4f)
    }

    @Test
    fun statsGoBelowTheRouteWhenThatIsCalmer() {
        val result = place(grid { _, y -> if (y in 0.4f..0.6f) 0f else 0.9f }, OverlayPosition.TOP)
        assertTrue(result.stats.top > result.route.bottom)
    }

    @Test
    fun subjectIsAvoidedEvenWhenItIsTheCalmestArea() {
        val inSubject = { _: Float, y: Float -> y < 0.45f }
        val result = place(
            grid(subject = { x, y -> if (inSubject(x, y)) 1f else 0f }) { x, y -> if (inSubject(x, y)) 0f else 0.5f }
        )
        assertTrue(result.top >= 0.43f)
    }

    @Test
    fun manualPositionsStayInOrderWhateverThePhoto() {
        val calmTop = grid { _, y -> if (y < 0.5f) 0f else 1f }
        val top = place(calmTop, OverlayPosition.TOP)
        val middle = place(calmTop, OverlayPosition.MIDDLE)
        val bottom = place(calmTop, OverlayPosition.BOTTOM)
        assertTrue(top.top < middle.top && middle.top < bottom.top)
        assertTrue(bottom.bottom > 0.8f)
    }

    @Test
    fun severalPhotosShareASpotThatIsCalmInAll() {
        val busyTop = grid { _, y -> if (y < 0.4f) 1f else 0f }
        val calmEverywhere = grid { _, _ -> 0f }
        val result = place(PhotoGrid.worstOf(listOf(calmEverywhere, busyTop)))
        assertTrue(result.top >= 0.38f)
    }

    @Test
    fun resultIsAlwaysInsideTheFrameAndClearOfCaptions() {
        val photos = listOf(null, grid { _, _ -> 1f }, grid { x, y -> (x * 7 + y * 13) % 1f })
        for (photo in photos) for (position in OverlayPosition.entries) for (aspect in listOf(0.001f, 0.5f, 1f, 1000f)) {
            val result = place(photo, position, hasCaptions = true, routeAspect = aspect)
            for (rect in listOf(result.stats, result.route)) {
                assertTrue(rect.left >= 0f && rect.right <= 1f && rect.top >= 0f)
                assertTrue("caption band is kept free: $rect", rect.bottom <= 0.801f)
                assertTrue(rect.left < rect.right && rect.top < rect.bottom)
            }
        }
    }

    @Test
    fun darkTextOnlyWhenEveryPhotoIsBright() {
        val bright = grid(brightness = 0.95f) { _, _ -> 0f }
        val dark = grid(brightness = 0.2f) { _, _ -> 0f }
        assertTrue(place(bright).darkText)
        assertFalse(place(PhotoGrid.worstOf(listOf(bright, dark))).darkText)
    }

    @Test
    fun placementSurvivesFlattening() {
        val placement = place(null)
        assertEquals(placement, OverlayPlacement.fromFloatArray(placement.toFloatArray()))
        assertEquals(null, OverlayPlacement.fromFloatArray(null))
    }
}
