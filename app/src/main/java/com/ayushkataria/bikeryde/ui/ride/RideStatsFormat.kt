package com.ayushkataria.bikeryde.ui.ride

import java.util.Locale

/** Shared duration/distance formatting for anywhere a ride's stats are displayed. */
object RideStatsFormat {

    fun duration(totalSeconds: Long): String {
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
    }

    fun distance(distanceM: Double): String =
        String.format(Locale.US, "%.2f km", distanceM / 1000.0)

    /** Kilometers without their unit, for where there is little room: "8.8", "3641". */
    fun shortDistance(distanceM: Double): String {
        val km = distanceM / 1000.0
        return String.format(Locale.US, if (km < 99.95) "%.1f" else "%.0f", km)
    }

    /** "18m", "2h 30m": without seconds, for where there is little room. */
    fun shortDuration(totalSeconds: Long): String {
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        return if (hours > 0) "${hours}h ${minutes}m" else "${minutes}m"
    }
}
