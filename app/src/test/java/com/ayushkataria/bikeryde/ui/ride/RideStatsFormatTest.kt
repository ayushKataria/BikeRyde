package com.ayushkataria.bikeryde.ui.ride

import org.junit.Assert.assertEquals
import org.junit.Test

class RideStatsFormatTest {

    @Test
    fun shortDistanceDropsDecimalsWhenLong() {
        assertEquals("0.0", RideStatsFormat.shortDistance(0.0))
        assertEquals("12.4", RideStatsFormat.shortDistance(12_390.0))
        assertEquals("99.9", RideStatsFormat.shortDistance(99_940.0))
        assertEquals("100", RideStatsFormat.shortDistance(99_960.0))
        assertEquals("3641", RideStatsFormat.shortDistance(3_640_830.0))
    }

    @Test
    fun shortDurationLeavesOutSecondsAndEmptyHours() {
        assertEquals("0m", RideStatsFormat.shortDuration(59))
        assertEquals("18m", RideStatsFormat.shortDuration(18 * 60 + 5))
        assertEquals("2h 0m", RideStatsFormat.shortDuration(7_200))
        assertEquals("47h 6m", RideStatsFormat.shortDuration(47 * 3600 + 6 * 60 + 21))
    }
}
