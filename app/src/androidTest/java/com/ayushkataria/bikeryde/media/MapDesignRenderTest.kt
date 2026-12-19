package com.ayushkataria.bikeryde.media

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ayushkataria.bikeryde.ride.RideDayType
import com.ayushkataria.bikeryde.ride.RideEventAction
import com.ayushkataria.bikeryde.ride.RidePoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.roundToInt

/** Draws on a plain stand-in for the map, so it needs no connection. */
@RunWith(AndroidJUnit4::class)
class MapDesignRenderTest {

    private val width = 540
    private val height = 960

    /** East, then south: one corner, so a mirrored or stretched route would be noticed. */
    private val points = List(200) { i ->
        RidePoint(32.0 - (i - 100).coerceAtLeast(0) / 200.0, 77.0 + i.coerceAtMost(100) / 250.0, i % 30f)
    }

    private fun data(showStops: Boolean = true, speedColors: Boolean = false, caption: String? = null): RideRenderData {
        val stops = List(8) { i ->
            val at = points[i * 199 / 7]
            val action = if (i == 0) RideEventAction.START else if (i == 7) RideEventAction.END else RideEventAction.PAUSE
            RenderStop(action, i.toLong(), at.lat, at.lng, "A fairly long stop name $i")
        }
        val camera = MapDesignRender.cameraFor(points)
        val map = Bitmap.createBitmap(camera.width, camera.height, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        return RideRenderData(
            title = "Dec 1, 2026 – Dec 12, 2026",
            totalDistanceM = 1_234_560.0,
            totalDurationS = 360_000,
            avgSpeedKmh = 45.6,
            maxSpeedKmh = 123.4,
            days = listOf(RenderDay(0, RideDayType.TRAVEL, "Day 1", points, stops, caption = caption)),
            design = RenderDesign.MAP,
            showStops = showStops,
            speedColors = speedColors,
            map = MapBackdrop(camera, map)
        )
    }

    private fun draw(data: RideRenderData, vararg progress: Float): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val render = RouteFrameDrawer.prepare(width, height, data, BackgroundImageCache())
        progress.forEach { render.draw(Canvas(bitmap), it) }
        return bitmap
    }

    private fun Bitmap.pixels(fromY: Int, toY: Int) =
        IntArray(width * (toY - fromY)).also { getPixels(it, 0, width, 0, fromY, width, toY - fromY) }

    @Test
    fun stopLabelsAndCaptionsStayOutOfTheStatsAndTitle() {
        val plain = draw(data(showStops = false), 1f)
        val labelled = draw(data(caption = "Day 1 - A caption"), 1f)
        val statsTop = (height * 0.70f).toInt()
        assertTrue(plain.pixels(statsTop, height).contentEquals(labelled.pixels(statsTop, height)))
        val titleBottom = (height * 0.07f).toInt()
        assertTrue(plain.pixels(0, titleBottom).contentEquals(labelled.pixels(0, titleBottom)))
    }

    @Test
    fun theRouteIsDrawnWhereTheMapShowsIt() {
        val bitmap = draw(data(showStops = false), 1f)
        val camera = MapDesignRender.cameraFor(points)
        val scale = width / camera.width.toDouble()
        for (i in listOf(30, 60, 100, 130, 170)) {
            val pixel = bitmap.getPixel(
                (camera.x(points[i].lng) * scale).roundToInt(),
                (camera.y(points[i].lat) * scale).roundToInt()
            )
            assertTrue("point $i", Color.red(pixel) > 240 && Color.blue(pixel) < 90)
        }
    }

    @Test
    fun aVideoEndsOnTheSameRouteAsAnImage() {
        val image = draw(data(showStops = false), 1f)
        val video = draw(data(showStops = false), *FloatArray(60) { (it + 1) / 60f })
        // The route is drawn in other stretches, so only edge pixels may differ, and barely.
        val a = image.pixels(0, height)
        val b = video.pixels(0, height)
        val different = a.indices.count { i ->
            listOf(16, 8, 0).any { shift -> kotlin.math.abs((a[i] shr shift and 0xFF) - (b[i] shr shift and 0xFF)) > 24 }
        }
        assertTrue("$different pixels differ", different < a.size / 1000)
    }

    @Test
    fun speedColorsChangeOnlyTheRoute() {
        val orange = draw(data(showStops = false), 1f)
        val colored = draw(data(showStops = false, speedColors = true), 1f)
        assertTrue(!orange.sameAs(colored))
        val statsTop = (height * 0.70f).toInt()
        assertTrue(orange.pixels(statsTop, height).contentEquals(colored.pixels(statsTop, height)))
    }

    @Test
    fun elevationTakesThePlaceOfMaxSpeedAndFollowsTheRider() {
        val data = data(showStops = false).copy(showElevation = true, elevations = points.indices.map { 100f + it })
        fun lastColumn(bitmap: Bitmap) =
            Bitmap.createBitmap(bitmap, width * 2 / 3, (height * 0.84f).toInt(), width / 3, (height * 0.085f).toInt())
        val end = draw(data, 1f)
        val speed = draw(data(showStops = false), 1f)
        assertTrue(!lastColumn(end).sameAs(lastColumn(speed)))
        assertTrue(!lastColumn(end).sameAs(lastColumn(draw(data, 0.5f))))
        val middle = (height * 0.70f).toInt() to (height * 0.83f).toInt()
        assertTrue(end.pixels(middle.first, middle.second).contentEquals(speed.pixels(middle.first, middle.second)))
    }

    @Test
    fun aRideWithoutARouteStillShowsItsStats() {
        val data = data()
        val bitmap = draw(data.copy(days = data.days.map { it.copy(points = emptyList()) }, map = null), 1f)
        val statsTop = (height * 0.70f).toInt()
        assertEquals(true, bitmap.pixels(statsTop, height).any { it == Color.WHITE })
    }
}
