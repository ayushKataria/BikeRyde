package com.ayushkataria.bikeryde.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteSpeedColorsTest {

    private fun assertCovers(chunks: List<ColorChunk>, pointCount: Int) {
        assertEquals(0, chunks.first().start)
        assertEquals(pointCount - 1, chunks.last().end)
        chunks.zipWithNext { a, b -> assertEquals(a.end, b.start) }
        assertTrue(chunks.all { it.start < it.end })
    }

    @Test
    fun fasterMeansAHigherLevel() {
        val levels = RouteSpeedColors.levels(List(300) { if (it < 150) 3f else 25f })!!
        assertTrue(levels.first() < 0.1f)
        assertTrue(levels.last() > 0.9f)
    }

    @Test
    fun steadyRideStaysInTheMiddleAsOneChunk() {
        val speeds = List(300) { 15f }
        RouteSpeedColors.levels(speeds)!!.forEach { assertEquals(0.5f, it, 0.01f) }
        assertEquals(1, RouteSpeedColors.coloringFor(speeds).chunks.size)
    }

    @Test
    fun oneGpsSpikeDoesNotFlattenTheRest() {
        val levels = RouteSpeedColors.levels(List(400) { if (it == 200) 500f else if (it < 200) 3f else 25f })!!
        assertTrue(levels[390] > 0.9f)
    }

    @Test
    fun gapsAreFilledButMostlyMissingSpeedsFallBackToProgress() {
        assertNotNull(RouteSpeedColors.levels(List(100) { if (it % 3 == 0) null else it / 4f }))
        assertNull(RouteSpeedColors.levels(List(100) { if (it % 3 == 0) 10f else null }))

        val fallback = RouteSpeedColors.coloringFor(List<Float?>(100) { null })
        assertEquals(0xFFE8622B.toInt(), fallback.colorAt(0))
        assertEquals(0xFF2B62E8.toInt(), fallback.colorAt(99))
    }

    @Test
    fun chunksCoverTheWholeRouteWithoutGaps() {
        for (count in listOf(2, 3, 50, 5000)) {
            val chunks = RouteSpeedColors.coloringFor(List(count) { (it * 37 % 30).toFloat() }).chunks
            assertCovers(chunks, count)
            assertTrue(chunks.size <= 240)
            chunks.zipWithNext { a, b -> assertNotEquals(a.color, b.color) }
        }
    }

    @Test
    fun routesTooShortToDrawHaveNoChunks() {
        assertTrue(RouteSpeedColors.coloringFor(emptyList()).chunks.isEmpty())
        assertTrue(RouteSpeedColors.coloringFor(listOf(5f)).chunks.isEmpty())
    }
}
