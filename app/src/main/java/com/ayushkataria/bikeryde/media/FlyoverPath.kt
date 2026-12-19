package com.ayushkataria.bikeryde.media

import com.ayushkataria.bikeryde.ride.RideDayType
import com.ayushkataria.bikeryde.ride.RideEventAction
import com.ayushkataria.bikeryde.ride.RidePoint
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/** Where the camera is, what it looks at (both in a [FlyoverArea]'s units) and how far the ride is. */
internal class FlyoverFrame(
    /** The rider's place on the route, in [FlyoverPath] samples. */
    val position: Double,
    val eye: DoubleArray,
    val target: DoubleArray,
    val dayIndex: Int,
    val daySegmentProgress: Float,
    /** 0 while riding, up to 1 once the camera has pulled back to show the whole route. */
    val pullBack: Double
)

/**
 * The route through a [FlyoverArea], and the camera's flight along it: behind and above the rider,
 * at an even pace that slows down at stops, pausing on rest days, and at the end pulling back until
 * the whole route is in view. Free of Android types so it can be unit tested.
 */
internal class FlyoverPath(
    private val data: RideRenderData,
    private val area: FlyoverArea,
    private val elevationAt: (x: Double, y: Double) -> Double
) {
    /** A named stop, [position] samples along the route. */
    class Stop(val position: Double, val dayIndex: Int, val action: RideEventAction, val label: String?)

    private val points: List<RidePoint> = data.allPoints

    /** The distance covered at each of [points], in units. */
    private val covered = DoubleArray(points.size)
    private val step: Double

    /** The route, resampled to evenly spaced positions. */
    val xs = DoubleArray(SAMPLES)
    val ys = DoubleArray(SAMPLES)
    val zs = DoubleArray(SAMPLES)

    /** For each sample, the index of the ride's GPS point it follows. */
    private val pointIndices = IntArray(SAMPLES)

    init {
        val px = DoubleArray(points.size) { area.x(points[it].lng) }
        val py = DoubleArray(points.size) { area.y(points[it].lat) }
        for (i in 1 until points.size) covered[i] = covered[i - 1] + hypot(px[i] - px[i - 1], py[i] - py[i - 1])
        step = (covered.last() / (SAMPLES - 1)).coerceAtLeast(1e-9)
        var next = 1
        for (k in 0 until SAMPLES) {
            val distance = k * step
            while (next < points.lastIndex && covered[next] < distance) next++
            val length = covered[next] - covered[next - 1]
            val t = if (length > 0) ((distance - covered[next - 1]) / length).coerceIn(0.0, 1.0) else 1.0
            xs[k] = px[next - 1] + (px[next] - px[next - 1]) * t
            ys[k] = py[next - 1] + (py[next] - py[next - 1]) * t
            pointIndices[k] = if (t >= 1) next else next - 1
        }
        pointIndices[SAMPLES - 1] = points.lastIndex
        for (k in 0 until SAMPLES) zs[k] = area.z(elevationAt(xs[k], ys[k])) + ROUTE_HEIGHT
    }

    private fun sampleAt(pointIndex: Int): Double = (covered[pointIndex] / step).coerceIn(0.0, SAMPLES - 1.0)

    fun pointIndexAt(position: Double): Int = pointIndices[position.toInt().coerceIn(0, SAMPLES - 1)]

    /** The ride's days as the first and last of their points; null for a day without any. */
    private val dayRanges: List<IntRange?> = run {
        var first = 0
        data.days.map { day ->
            if (day.points.isEmpty()) null else (first until first + day.points.size).also { first += day.points.size }
        }
    }

    val stops: List<Stop> = data.days.flatMapIndexed { d, day ->
        val range = dayRanges[d]
        var from = range?.first ?: 0
        day.stops.mapNotNull { stop ->
            val lat = stop.lat ?: return@mapNotNull null
            val lng = stop.lng ?: return@mapNotNull null
            val index = when {
                range == null -> return@mapNotNull null
                stop.action == RideEventAction.START -> range.first
                stop.action == RideEventAction.END -> range.last
                else -> nearestPoint(area.x(lng), area.y(lat), from..range.last)
            }
            from = index
            Stop(sampleAt(index), day.dayIndex, stop.action, stop.displayName)
        }
    }

    /** The first place where the route comes about as close to the stop as it ever does. */
    private fun nearestPoint(x: Double, y: Double, range: IntRange): Int {
        fun distance(i: Int) = hypot(area.x(points[i].lng) - x, area.y(points[i].lat) - y)
        val closest = range.minOf { distance(it) }
        return range.first { distance(it) <= closest + 0.01 }
    }

    /** The moment, from 0 to 1 of the riding time, at which each sample is reached. */
    private val times: DoubleArray = run {
        val slowWidth = min(0.03, 0.25 / stops.size.coerceAtLeast(1))
        val times = DoubleArray(SAMPLES)
        for (k in 1 until SAMPLES) {
            val u = k / (SAMPLES - 1.0)
            var speed = 1.0
            for (stop in stops) {
                val away = (u - stop.position / (SAMPLES - 1)) / slowWidth
                if (abs(away) < 4) speed *= 1 - 0.75 * exp(-away * away)
            }
            speed = speed.coerceAtLeast(0.1)
            speed *= (0.12 + u / 0.06).coerceAtMost(1.0) * (0.12 + (1 - u) / 0.06).coerceAtMost(1.0)
            times[k] = times[k - 1] + 1 / speed
        }
        val total = times.last()
        DoubleArray(SAMPLES) { times[it] / total }
    }

    private fun positionAt(time: Double): Double {
        val found = times.binarySearch(time)
        if (found >= 0) return found.toDouble()
        val next = (-found - 1).coerceIn(1, SAMPLES - 1)
        return next - 1 + ((time - times[next - 1]) / (times[next] - times[next - 1])).coerceIn(0.0, 1.0)
    }

    private class Moment(val position: Double, val dayIndex: Int, val dayProgress: Float)

    /** The ride itself: every travel day for as long as its share of the route takes, every rest day held for a bit. */
    private fun moments(rideFrames: Int, restFrames: Int): List<Moment> {
        val result = mutableListOf<Moment>()
        var frame = 0
        var position = 0.0
        val lastTravelDay = dayRanges.indexOfLast { it != null }
        data.days.forEachIndexed { d, day ->
            val range = dayRanges[d]
            if (range != null) {
                val from = times[sampleAt(range.first).toInt()]
                val to = if (d == lastTravelDay) 1.0 else times[sampleAt(range.last).toInt()]
                while (frame < rideFrames) {
                    val time = frame / (rideFrames - 1.0)
                    if (time > to) break
                    position = positionAt(time)
                    result += Moment(position, day.dayIndex, ((time - from) / (to - from).coerceAtLeast(1e-9)).coerceIn(0.0, 1.0).toFloat())
                    frame++
                }
            } else if (day.dayType == RideDayType.NOT_TRAVEL) {
                for (i in 0 until restFrames) result += Moment(position, day.dayIndex, (i + 1f) / restFrames)
            }
        }
        return result
    }

    /** The camera for every frame of a video in which the ride itself takes [rideSeconds]. */
    fun frames(fps: Int, rideSeconds: Int): List<FlyoverFrame> {
        val moments = moments(fps * rideSeconds, fps * VideoTimeline.REST_DAY_HOLD_SECONDS)
        val ending = fps * PULL_BACK_SECONDS + fps * HOLD_SECONDS
        val total = moments.size + ending
        val positions = DoubleArray(total) { moments.getOrElse(it) { _ -> moments.last() }.position }

        // The camera follows a smoothed copy of the route, or every hairpin would throw it around.
        val unitsPerSecond = covered.last() / rideSeconds
        val sigma = min(max(0.5, unitsPerSecond * 0.25) / step, SAMPLES / 4.0)
        val cx = smooth(xs, sigma)
        val cy = smooth(ys, sigma)
        val cz = smooth(zs, sigma)

        val ahead = max(0.5, unitsPerSecond * 0.25) / step
        val headings = DoubleArray(total)
        for (f in 0 until total) {
            val dx = at(cx, positions[f] + ahead) - at(cx, positions[f] - ahead)
            val dy = at(cy, positions[f] + ahead) - at(cy, positions[f] - ahead)
            val previous = if (f > 0) headings[f - 1] else PI / 2
            // Too close to call, as at the tip of an out-and-back ride: keep going the same way.
            val wanted = if (hypot(dx, dy) < 0.02) previous else previous + shortestTurn(atan2(dy, dx) - previous)
            headings[f] = if (f == 0) wanted else previous + (wanted - previous).coerceIn(-MAX_TURN / fps, MAX_TURN / fps)
        }
        val heading = smooth(headings, 0.6 * fps)

        val eyeX = DoubleArray(total) { at(cx, positions[it]) - cos(heading[it]) }
        val eyeY = DoubleArray(total) { at(cy, positions[it]) - sin(heading[it]) }
        val eyeZ = DoubleArray(total) { f ->
            val tx = at(cx, positions[f])
            val ty = at(cy, positions[f])
            val tz = at(cz, positions[f])
            var z = tz + CAMERA_HEIGHT
            for (i in 0..7) {
                // Above the ground, and high enough to see over any hill between here and the rider.
                val t = i / 10.0
                val ground = area.z(elevationAt(eyeX[f] + (tx - eyeX[f]) * t, eyeY[f] + (ty - eyeY[f]) * t))
                z = max(z, if (i == 0) ground + 0.25 else (ground + 0.05 - tz * t) / (1 - t))
            }
            min(z, tz + 2.5)
        }
        val eyeHeight = smooth(highestAround(eyeZ, (0.5 * fps).toInt()), 0.5 * fps)

        // At the end: from the south, so that north is up like on the map design.
        val middleX = (xs.min() + xs.max()) / 2
        val middleY = (ys.min() + ys.max()) / 2
        val middleZ = zs.average()
        val distance = max(area.span, 3.0)

        return List(total) { f ->
            val moment = moments.getOrElse(f) { moments.last() }
            val t = ((f - moments.size + 1) / (fps * PULL_BACK_SECONDS.toDouble())).coerceIn(0.0, 1.0)
            val k = t * t * t * (t * (6 * t - 15) + 10)
            fun mix(from: Double, to: Double) = from + (to - from) * k
            FlyoverFrame(
                position = moment.position,
                eye = doubleArrayOf(
                    mix(eyeX[f], middleX),
                    mix(eyeY[f], middleY - distance * 1.25),
                    mix(eyeHeight[f], middleZ + distance * 1.75) + sin(k * PI) * 0.48
                ),
                target = doubleArrayOf(
                    mix(at(cx, moment.position) + cos(heading[f]) * 0.17, middleX),
                    mix(at(cy, moment.position) + sin(heading[f]) * 0.17, middleY - distance * 0.30),
                    mix(at(cz, moment.position), middleZ)
                ),
                dayIndex = moment.dayIndex,
                daySegmentProgress = moment.dayProgress,
                pullBack = k
            )
        }
    }

    companion object {
        const val SAMPLES = 6000
        const val PULL_BACK_SECONDS = 3
        const val HOLD_SECONDS = 1

        private const val ROUTE_HEIGHT = 0.0027
        private const val CAMERA_HEIGHT = 0.635

        /** Radians per second. */
        private const val MAX_TURN = 0.9

        /** The value of [values] at a fractional [position], held at either end. */
        fun at(values: DoubleArray, position: Double): Double {
            val p = position.coerceIn(0.0, values.size - 1.0)
            val i = p.toInt().coerceAtMost(values.size - 2)
            return values[i] + (values[i + 1] - values[i]) * (p - i)
        }

        private fun shortestTurn(angle: Double): Double = angle - 2 * PI * floor(angle / (2 * PI) + 0.5)

        /** A Gaussian blur, in which the first and last value continue past the ends. */
        fun smooth(values: DoubleArray, sigma: Double): DoubleArray {
            val radius = ceil(sigma * 3).toInt()
            if (radius < 1) return values.copyOf()
            val weights = DoubleArray(radius + 1) { exp(-0.5 * (it / sigma) * (it / sigma)) }
            val total = weights.sum() * 2 - weights[0]
            return DoubleArray(values.size) { i ->
                var sum = values[i] * weights[0]
                for (r in 1..radius) {
                    sum += weights[r] * (values[(i - r).coerceAtLeast(0)] + values[(i + r).coerceAtMost(values.size - 1)])
                }
                sum / total
            }
        }

        private fun highestAround(values: DoubleArray, radius: Int) = DoubleArray(values.size) { i ->
            var highest = values[i]
            for (j in max(0, i - radius)..min(values.size - 1, i + radius)) highest = max(highest, values[j])
            highest
        }
    }
}

/** A column-major view and projection matrix for a [FlyoverFrame]. */
internal class FlyoverCamera(frame: FlyoverFrame, aspect: Double) {
    val matrix: FloatArray

    init {
        val eye = frame.eye
        val f = normalized(DoubleArray(3) { frame.target[it] - eye[it] })
        val s = normalized(doubleArrayOf(f[1], -f[0], 0.0))
        val u = doubleArrayOf(
            s[1] * f[2] - s[2] * f[1],
            s[2] * f[0] - s[0] * f[2],
            s[0] * f[1] - s[1] * f[0]
        )
        val focal = 1 / tan(FIELD_OF_VIEW / 2)
        val rows = arrayOf(
            DoubleArray(3) { s[it] * focal / aspect },
            DoubleArray(3) { u[it] * focal },
            DoubleArray(3) { f[it] * (FAR + NEAR) / (FAR - NEAR) },
            f
        )
        matrix = FloatArray(16)
        for (row in 0..3) {
            for (column in 0..2) matrix[column * 4 + row] = rows[row][column].toFloat()
            val moved = -(0..2).sumOf { rows[row][it] * eye[it] }
            matrix[12 + row] = (if (row == 2) moved - 2 * FAR * NEAR / (FAR - NEAR) else moved).toFloat()
        }
    }

    /** Where a position lands in the frame, from 0 to 1 and from the top left, with its distance; null if behind the camera. */
    fun project(x: Double, y: Double, z: Double): DoubleArray? {
        fun row(r: Int) = matrix[r] * x + matrix[4 + r] * y + matrix[8 + r] * z + matrix[12 + r]
        val w = row(3)
        if (w <= NEAR) return null
        return doubleArrayOf(0.5 + row(0) / w / 2, 0.5 - row(1) / w / 2, w)
    }

    private fun normalized(v: DoubleArray): DoubleArray {
        val length = sqrt(v.sumOf { it * it }).coerceAtLeast(1e-9)
        return DoubleArray(3) { v[it] / length }
    }

    private companion object {
        const val FIELD_OF_VIEW = 48 * PI / 180
        const val NEAR = 0.03
        const val FAR = 60.0
    }
}
