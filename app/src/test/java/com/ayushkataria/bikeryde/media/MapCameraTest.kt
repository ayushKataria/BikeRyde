package com.ayushkataria.bikeryde.media

import com.ayushkataria.bikeryde.ride.RidePoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MapCameraTest {

    private fun fit(vararg points: Pair<Double, Double>) = MapCamera.fit(
        points.map { (lat, lng) -> RidePoint(lat, lng, null) },
        width = 400, height = 600, left = 40.0, top = 100.0, right = 360.0, bottom = 500.0
    )

    @Test
    fun wideRouteFillsTheAreaSideToSideAndIsCentered() {
        val camera = fit(28.6 to 77.0, 28.6 to 78.0)
        assertEquals(40.0, camera.x(77.0), 1e-6)
        assertEquals(360.0, camera.x(78.0), 1e-6)
        assertEquals(300.0, camera.y(28.6), 1e-6)
    }

    @Test
    fun tallRouteFillsTheAreaTopToBottom() {
        val camera = fit(10.0 to 77.0, 30.0 to 77.5)
        assertEquals(100.0, camera.y(30.0), 1e-6)
        assertEquals(500.0, camera.y(10.0), 1e-6)
        assertEquals(200.0, camera.x(77.25), 1e-6)
    }

    @Test
    fun centerIsTheMiddleOfTheImage() {
        val camera = fit(32.2 to 77.1, 34.1 to 77.6)
        assertEquals(200.0, camera.x(camera.centerLng), 1e-6)
        assertEquals(300.0, camera.y(camera.centerLat), 1e-6)
    }

    @Test
    fun coordinatesSurviveTheTripToPixelsAndBack() {
        val camera = fit(32.2 to 77.1, 34.1 to 77.6)
        assertEquals(33.3, camera.lat(camera.y(33.3)), 1e-9)
        assertEquals(77.4, camera.lng(camera.x(77.4)), 1e-9)
    }

    @Test
    fun matchesTheStandardMapTileGrid() {
        // Tile 2/2/1 starts at 0 degrees east and ends at the equator.
        assertEquals(0.5, MapCamera.worldX(0.0), 1e-12)
        assertEquals(0.5, MapCamera.worldY(0.0), 1e-12)
        // The north edge of tile row 1 at zoom 2.
        assertEquals(0.25, MapCamera.worldY(66.51326044311186), 1e-9)
    }

    @Test
    fun aRideThatBarelyMovedStaysAtStreetLevel() {
        val camera = fit(28.6 to 77.0, 28.6 to 77.0)
        assertEquals(15.0, camera.zoom, 0.0)
        assertEquals(200.0, camera.x(77.0), 1e-6)
    }

    @Test
    fun aRideAcrossTheWorldStillFits() {
        val camera = fit(-54.8 to -68.3, 71.1 to 170.0)
        assertTrue(camera.zoom >= 0.0)
        assertTrue(camera.y(71.1) < camera.y(-54.8))
    }
}
