package com.ayushkataria.bikeryde.media

import com.ayushkataria.bikeryde.ride.RidePoint
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sinh
import kotlin.math.tan

/**
 * What part of the world a map image shows, and where a coordinate lands on it. Uses the same Web
 * Mercator projection as the map itself, so a route drawn with [x] and [y] sits on its roads.
 *
 * [centerX] and [centerY] are in world units: 0..1 from west to east and from north to south.
 * Lengths are in "logical" pixels, the map library's unit; an export has several real ones for each.
 * Free of Android types so it can be unit tested.
 */
data class MapCamera(
    val centerX: Double,
    val centerY: Double,
    val zoom: Double,
    val width: Int,
    val height: Int
) {
    private val worldSize: Double get() = TILE_SIZE * 2.0.pow(zoom)

    val centerLat: Double get() = latAt(centerY)
    val centerLng: Double get() = lngAt(centerX)

    fun lng(x: Double): Double = lngAt(centerX + (x - width / 2.0) / worldSize)
    fun lat(y: Double): Double = latAt(centerY + (y - height / 2.0) / worldSize)

    fun x(lng: Double): Double = width / 2.0 + (worldX(lng) - centerX) * worldSize
    fun y(lat: Double): Double = height / 2.0 + (worldY(lat) - centerY) * worldSize

    companion object {
        private const val TILE_SIZE = 512.0

        /** Street level. Closer than this a very short ride would be an unrecognizable patch of road. */
        private const val MAX_ZOOM = 15.0

        fun worldX(lng: Double): Double = (lng + 180.0) / 360.0

        private fun lngAt(worldX: Double): Double = worldX * 360.0 - 180.0

        private fun latAt(worldY: Double): Double = Math.toDegrees(atan(sinh(PI * (1 - 2 * worldY))))

        fun worldY(lat: Double): Double {
            val radians = Math.toRadians(lat.coerceIn(-85.0, 85.0))
            return (1 - ln(tan(PI / 4 + radians / 2)) / PI) / 2
        }

        /**
         * The closest view of a [width]x[height] map with all of [points] (at least one) inside the
         * given area of it, centered there.
         */
        fun fit(
            points: List<RidePoint>,
            width: Int,
            height: Int,
            left: Double,
            top: Double,
            right: Double,
            bottom: Double
        ): MapCamera {
            val west = worldX(points.minOf { it.lng })
            val east = worldX(points.maxOf { it.lng })
            val north = worldY(points.maxOf { it.lat })
            val south = worldY(points.minOf { it.lat })
            val scale = min(
                (right - left) / (east - west).coerceAtLeast(1e-12),
                (bottom - top) / (south - north).coerceAtLeast(1e-12)
            )
            val zoom = log2(scale / TILE_SIZE).coerceIn(0.0, MAX_ZOOM)
            val worldSize = TILE_SIZE * 2.0.pow(zoom)
            return MapCamera(
                centerX = (west + east) / 2 - ((left + right) / 2 - width / 2.0) / worldSize,
                centerY = (north + south) / 2 - ((top + bottom) / 2 - height / 2.0) / worldSize,
                zoom = zoom,
                width = width,
                height = height
            )
        }
    }
}
