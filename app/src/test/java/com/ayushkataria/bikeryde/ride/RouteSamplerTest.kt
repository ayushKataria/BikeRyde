package com.ayushkataria.bikeryde.ride

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteSamplerTest {

    private fun sample(count: Int, max: Int = 10) = RouteSampler(max).also { sampler ->
        repeat(count) { sampler.add(RidePoint(it.toDouble(), 0.0, null)) }
    }.points.map { it.lat.toInt() }

    @Test
    fun keepsEverythingOfAShortRoute() {
        assertEquals(emptyList<Int>(), sample(0))
        for (count in 1..10) assertEquals((0 until count).toList(), sample(count))
    }

    @Test
    fun keepsAnEvenSelectionWithBothEndsOfALongOne() {
        for (count in 11..500) {
            val kept = sample(count)
            assertTrue("$count: $kept", kept.size in 5..11)
            assertEquals(0, kept.first())
            assertEquals(count - 1, kept.last())
            val steps = kept.zipWithNext { a, b -> b - a }
            assertEquals("$count: $kept", 1, steps.dropLast(1).distinct().size)
            assertTrue("$count: $kept", steps.last() in 1..steps.first())
        }
    }
}
