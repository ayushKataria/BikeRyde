package com.ayushkataria.bikeryde.media

import kotlin.math.ceil
import kotlin.math.roundToInt

/** A run of consecutive route points ([start]..[end] inclusive) drawn in one [color]. */
internal class ColorChunk(val start: Int, val end: Int, val color: Int)

/** Every route point's color, plus the same colors grouped into as few drawable [chunks] as possible. */
internal class RouteColoring(private val levels: FloatArray, private val colorFor: (Float) -> Int) {

    fun colorAt(pointIndex: Int): Int = colorFor(levels[pointIndex])

    /** Colors are quantized to [COLOR_STEPS] so neighbouring stretches at a similar level merge into
     * one path — a long steady stretch is then a single draw call per video frame, not dozens. */
    val chunks: List<ColorChunk> = run {
        val n = levels.size
        if (n < 2) return@run emptyList()
        val stride = ceil((n - 1) / MAX_CHUNKS.toDouble()).toInt().coerceAtLeast(1)
        val result = mutableListOf<ColorChunk>()
        var runStart = 0
        var runStep = -1
        var start = 0
        while (start < n - 1) {
            val end = minOf(start + stride, n - 1)
            val step = ((levels[start] + levels[end]) / 2f * (COLOR_STEPS - 1)).roundToInt()
            if (runStep != -1 && step != runStep) {
                result += ColorChunk(runStart, start, colorFor(runStep / (COLOR_STEPS - 1f)))
                runStart = start
            }
            runStep = step
            start = end
        }
        result += ColorChunk(runStart, n - 1, colorFor(runStep / (COLOR_STEPS - 1f)))
        result
    }

    private companion object {
        const val COLOR_STEPS = 32
        const val MAX_CHUNKS = 240
    }
}

/**
 * Colors a route by how fast each part was ridden: blue (slow) through green and yellow to red
 * (fast), relative to the ride's own range of speeds. Free of Android types so it can be unit tested.
 */
internal object RouteSpeedColors {

    /** Below this spread (15 km/h) a ride counts as steady, and isn't stretched over the full range. */
    private const val MIN_RANGE_MPS = 15f / 3.6f

    private val speedStops = intArrayOf(0x3FA9F5, 0x4CC38A, 0xF2C14E, 0xF2564B)

    /** Used when speeds weren't recorded: early in the ride = orange, late = blue. */
    private val progressStops = intArrayOf(0xE8622B, 0x2B62E8)

    fun coloringFor(speedsMps: List<Float?>): RouteColoring {
        val speedLevels = levels(speedsMps)
        if (speedLevels != null) return RouteColoring(speedLevels) { blend(speedStops, it) }
        val last = (speedsMps.size - 1).coerceAtLeast(1)
        return RouteColoring(FloatArray(speedsMps.size) { it / last.toFloat() }) { blend(progressStops, it) }
    }

    /** The whole route in one [color]. */
    fun solid(pointCount: Int, color: Int): RouteColoring = RouteColoring(FloatArray(pointCount)) { color }

    /**
     * Each point's speed as 0 (the ride's slow end) to 1 (its fast end), or null if most points have
     * no recorded speed. Uses the 5th and 95th percentiles, so one GPS spike can't wash out the rest.
     */
    fun levels(speedsMps: List<Float?>): FloatArray? {
        val known = speedsMps.filterNotNull().filter { it.isFinite() }
        if (known.isEmpty() || known.size * 2 < speedsMps.size) return null

        val smoothed = smooth(fillGaps(speedsMps, known.first()))
        val sorted = smoothed.sortedArray()
        var low = sorted[((sorted.size - 1) * 0.05f).roundToInt()]
        var high = sorted[((sorted.size - 1) * 0.95f).roundToInt()]
        if (high - low < MIN_RANGE_MPS) {
            val middle = (low + high) / 2f
            low = middle - MIN_RANGE_MPS / 2f
            high = middle + MIN_RANGE_MPS / 2f
        }
        return FloatArray(smoothed.size) { ((smoothed[it] - low) / (high - low)).coerceIn(0f, 1f) }
    }

    private fun fillGaps(speeds: List<Float?>, initial: Float): FloatArray {
        var last = initial
        return FloatArray(speeds.size) { i ->
            speeds[i]?.takeIf { it.isFinite() }?.let { last = it }
            last
        }
    }

    /** Moving average, so GPS speed noise doesn't turn the line into confetti. */
    private fun smooth(values: FloatArray): FloatArray {
        val radius = (values.size / 200).coerceIn(2, 10)
        val prefix = DoubleArray(values.size + 1)
        for (i in values.indices) prefix[i + 1] = prefix[i] + values[i]
        return FloatArray(values.size) { i ->
            val from = (i - radius).coerceAtLeast(0)
            val to = (i + radius).coerceAtMost(values.size - 1)
            ((prefix[to + 1] - prefix[from]) / (to - from + 1)).toFloat()
        }
    }

    /** The opaque ARGB color [t] (0..1) of the way along evenly spaced [stops]. */
    private fun blend(stops: IntArray, t: Float): Int {
        val position = t.coerceIn(0f, 1f) * (stops.size - 1)
        val index = position.toInt().coerceAtMost(stops.size - 2)
        val fraction = position - index
        fun channel(shift: Int): Int {
            val from = stops[index] shr shift and 0xFF
            val to = stops[index + 1] shr shift and 0xFF
            return (from + (to - from) * fraction).roundToInt() shl shift
        }
        return (0xFF shl 24) or channel(16) or channel(8) or channel(0)
    }
}
