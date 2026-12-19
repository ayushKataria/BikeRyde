package com.ayushkataria.bikeryde.media

import com.ayushkataria.bikeryde.ride.RideDayType
import com.ayushkataria.bikeryde.ride.RideEventAction
import com.ayushkataria.bikeryde.ride.RidePoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sin

class FlyoverPathTest {

    private val fps = 30

    private fun route(count: Int, size: Double, from: Double = 0.0): List<RidePoint> = List(count) { i ->
        val t = from + i / (count - 1.0)
        RidePoint(32.0 + sin(t * 9) * size / 4, 77.0 + t * size, 10f)
    }

    private fun stop(action: RideEventAction, at: RidePoint?, day: Int = 0) =
        RenderStop(action, 0L, at?.lat, at?.lng, "Stop", dayIndex = day)

    private fun data(vararg days: RenderDay) = RideRenderData(
        title = "Ride", totalDistanceM = 1000.0, totalDurationS = 100, avgSpeedKmh = 10.0, maxSpeedKmh = 20.0,
        days = days.toList(), design = RenderDesign.MAP, flyover = true
    )

    private fun travel(points: List<RidePoint>, vararg stops: RenderStop, index: Int = 0) =
        RenderDay(index, RideDayType.TRAVEL, "Day", points, stops.toList())

    private fun hills(x: Double, y: Double) = 1500 + 1500 * sin(x * 3) * sin(y * 4)

    private fun path(data: RideRenderData) = FlyoverPath(data, FlyoverArea.around(data.allPoints), ::hills)

    @Test
    fun areaHoldsTheRouteWithRoomAroundIt() {
        for (size in listOf(0.002, 0.05, 1.0, 20.0)) {
            val points = route(200, size)
            val area = FlyoverArea.around(points)
            assertTrue(area.columns in 2..FlyoverArea.MAX_TILES && area.rows in 2..FlyoverArea.MAX_TILES)
            for (point in points) {
                assertTrue(area.x(point.lng) in 4.0..area.width - 4)
                assertTrue(-area.y(point.lat) in 4.0..area.height - 4)
            }
        }
    }

    @Test
    fun heightMapReturnsWhatWasStored() {
        val heights = HeightMap(FlyoverArea.around(route(10, 0.05)))
        for (row in 0 until heights.height) for (column in 0 until heights.width) heights[column, row] = column * 3.0
        assertEquals(300.0, heights[100, 7], 0.1)
        val pixel = heights.area.tileSize / HeightMap.PER_TILE
        assertEquals(301.5, heights.at(101 * pixel, -20 * pixel), 0.1)
    }

    @Test
    fun rideTakesTheChosenTimeAndEndsWithAPullBack() {
        val path = path(data(travel(route(500, 1.0))))
        val frames = path.frames(fps, 10)
        assertEquals(fps * (10 + FlyoverPath.PULL_BACK_SECONDS + FlyoverPath.HOLD_SECONDS), frames.size)
        assertEquals(0.0, frames.first().position, 0.0)
        assertEquals(FlyoverPath.SAMPLES - 1.0, frames[fps * 10 - 1].position, 0.0)
        assertEquals(0.0, frames[fps * 10 - 1].pullBack, 0.0)
        assertEquals(1.0, frames.last().pullBack, 0.0)
        assertTrue(frames.zipWithNext().all { (a, b) -> b.position >= a.position })
        assertEquals(499, path.pointIndexAt(frames.last().position))
    }

    @Test
    fun wholeRouteIsAboveTheStatsAtTheEnd() {
        val northSouth = List(300) { RidePoint(30 + it / 100.0, 77 + sin(it / 20.0) / 10, 10f) }
        for (points in listOf(route(300, 0.002), route(300, 1.0), route(300, 15.0), northSouth)) {
            val data = data(travel(points))
            val path = path(data)
            val camera = FlyoverCamera(path.frames(fps, 10).last(), 1080 / 1920.0)
            for (i in 0 until FlyoverPath.SAMPLES) {
                val at = camera.project(path.xs[i], path.ys[i], path.zs[i])
                assertNotNull(at)
                assertTrue("x ${at!![0]}", at[0] in 0.02..0.98)
                assertTrue("y ${at[1]}", at[1] in 0.08..0.7)
            }
        }
    }

    @Test
    fun slowsDownAtAStop() {
        val points = route(500, 1.0)
        val path = path(data(travel(points, stop(RideEventAction.PAUSE, points[250]))))
        val stop = path.stops.single().position
        val positions = path.frames(fps, 10).map { it.position }
        fun speedAt(position: Double) = positions.indexOfFirst { it >= position }.let { positions[it + 1] - positions[it] }
        assertTrue(speedAt(stop) < speedAt(stop / 2) * 0.4)
    }

    @Test
    fun restDayHoldsWhereTheRiderIs() {
        val points = route(400, 1.0)
        val rest = RenderDay(1, RideDayType.NOT_TRAVEL, "Rest", emptyList(), emptyList())
        val path = path(data(travel(points.take(200)), rest, travel(points.drop(200), index = 2)))
        val frames = path.frames(fps, 10)
        val held = frames.filter { it.dayIndex == 1 }
        assertEquals(fps * VideoTimeline.REST_DAY_HOLD_SECONDS, held.size)
        assertEquals(1, held.map { it.position }.distinct().size)
        assertEquals(1f, held.last().daySegmentProgress, 0f)
        assertEquals(listOf(0, 1, 2), frames.map { it.dayIndex }.distinct())
    }

    @Test
    fun stopsAreFoundInOrderOnALoop() {
        val there = route(200, 1.0)
        val points = there + there.reversed()
        val path = path(
            data(
                travel(
                    points,
                    stop(RideEventAction.START, points.first()),
                    stop(RideEventAction.PAUSE, there[100]),
                    stop(RideEventAction.PAUSE, null),
                    stop(RideEventAction.END, points.first())
                )
            )
        )
        assertEquals(3, path.stops.size)
        assertEquals(0.0, path.stops[0].position, 0.0)
        assertEquals(0.25, path.stops[1].position / FlyoverPath.SAMPLES, 0.03)
        assertEquals(FlyoverPath.SAMPLES - 1.0, path.stops[2].position, 0.01)
    }

    @Test
    fun cameraStaysAboveGroundAndMovesSmoothly() {
        val there = route(400, 1.0)
        val data = data(travel(there + there.reversed()))
        val area = FlyoverArea.around(data.allPoints)
        val frames = path(data).frames(fps, 10)
        for (frame in frames) assertTrue(frame.eye[2] > area.z(hills(frame.eye[0], frame.eye[1])))
        val steps = frames.zipWithNext { a, b -> hypot(b.eye[0] - a.eye[0], b.eye[1] - a.eye[1]) }
        val jumps = steps.zipWithNext { a, b -> abs(b - a) }
        assertTrue("jump ${jumps.max()}", jumps.max() < 0.03)
    }

    @Test
    fun copesWithARideThatWentNowhere() {
        val points = List(20) { RidePoint(32.0, 77.0, 0f) }
        val frames = path(data(travel(points))).frames(fps, 8)
        assertTrue(frames.all { frame -> (frame.eye + frame.target).all { it.isFinite() } })
    }
}
