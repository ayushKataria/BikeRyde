package com.ayushkataria.bikeryde.media

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ayushkataria.bikeryde.ride.RideDayType
import com.ayushkataria.bikeryde.ride.RideEventAction
import com.ayushkataria.bikeryde.ride.RidePoint
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.sin

/** Uses made-up ground and maps, so it needs no connection. */
@RunWith(AndroidJUnit4::class)
class FlyoverRenderTest {

    private val width = 540
    private val height = 960
    private val points = List(300) { i -> RidePoint(32.0 + i / 600.0, 77.0 + sin(i / 40.0) / 10, i % 30f) }

    private fun data(showStops: Boolean = true) = RideRenderData(
        title = "Dec 1, 2026",
        totalDistanceM = 60_000.0,
        totalDurationS = 3_600,
        avgSpeedKmh = 45.6,
        maxSpeedKmh = 123.4,
        days = listOf(
            RenderDay(
                0, RideDayType.TRAVEL, "Day 1", points,
                listOf(
                    RenderStop(RideEventAction.START, 0, points.first().lat, points.first().lng, "Start"),
                    RenderStop(RideEventAction.END, 1, points.last().lat, points.last().lng, "End")
                )
            )
        ),
        design = RenderDesign.MAP,
        showStops = showStops,
        flyover = true
    )

    private fun scene(groundColor: Int): FlyoverScene {
        val area = FlyoverArea.around(points)
        val heights = HeightMap(area)
        for (row in 0 until heights.height) for (column in 0 until heights.width) {
            heights[column, row] = 1000 + 300 * sin(column / 90.0) * sin(row / 70.0)
        }
        fun map() = Bitmap.createBitmap(16, 16, Bitmap.Config.RGB_565).apply { eraseColor(groundColor) }
        val blocks = (0..area.columns / FlyoverScene.BLOCK).flatMap { c -> (0..area.rows / FlyoverScene.BLOCK).map { r -> c to r } }
        return FlyoverScene(area, heights, blocks.associateWith { map() }, mapOf((area.columns / 2 to area.rows / 2) to map()))
    }

    private fun Bitmap.count(matches: (Int) -> Boolean): Int {
        val pixels = IntArray(width * (height * 7 / 10))
        getPixels(pixels, 0, width, 0, 0, width, height * 7 / 10)
        return pixels.count(matches)
    }

    private fun isRoute(color: Int) = Color.red(color) > 200 && Color.green(color) in 60..160 && Color.blue(color) < 90

    @Test
    fun drawsTheGroundAndTheRouteSoFar() {
        FlyoverRender(scene(Color.rgb(0, 200, 0)), data(showStops = false), width, height, null).use { render ->
            val frames = render.frames(10, 8)
            fun shot(index: Int) = render.draw(frames[index]).let { render.readFrame() }

            val start = shot(0)
            assertTrue("ground", start.count { Color.green(it) > Color.red(it) + 10 } > width * height / 5)
            val end = shot(frames.lastIndex)
            assertTrue("route", end.count(::isRoute) > 800)
            // The final view is centered on the route, with north up.
            val half = end.width / 2
            val rows = (0 until height * 7 / 10).filter { y -> (half - 150 until half + 150).any { x -> isRoute(end.getPixel(x, y)) } }
            assertTrue("rows $rows", rows.first() in height / 12..height / 3 && rows.last() in height / 2..height * 7 / 10)
        }
    }

    @Test
    fun oneRenderAfterAnotherWorks() {
        val scene = scene(Color.DKGRAY)
        val shots = List(3) {
            FlyoverRender(scene, data(), width, height, null).use { render ->
                render.draw(render.frames(10, 8).last())
                render.readFrame()
            }
        }
        assertTrue(shots[0].sameAs(shots[2]))
    }

    /** MapLibre turns the map by a degree if its camera isn't told not to. */
    @Test
    fun mapImagesAreNotRotated() = runBlocking {
        val line = """{"type": "LineString", "coordinates": [[70.0, 20.0], [90.0, 20.0]]}"""
        val style = """{"version": 8, "sources": {"line": {"type": "geojson", "data": $line}}, "layers": [
            {"id": "back", "type": "background", "paint": {"background-color": "#000000"}},
            {"id": "line", "type": "line", "source": "line", "paint": {"line-color": "#ffffff", "line-width": 4}}]}"""
        val camera = MapCamera(MapCamera.worldX(80.0), MapCamera.worldY(20.0), 6.0, 512, 512)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val image = MapBackdropLoader.image(context, style, camera, 1f)
        fun lineAt(x: Int) = (0 until image.height).filter { Color.red(image.getPixel(x, it)) > 128 }.average()
        assertEquals(256.0, lineAt(5), 1.0)
        assertEquals(256.0, lineAt(506), 1.0)
    }
}
