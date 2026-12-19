package com.ayushkataria.bikeryde.media

import com.ayushkataria.bikeryde.ride.RidePoint
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * The piece of the world a 3D flyover shows: [columns] x [rows] map tiles at [zoom], from tile
 * ([firstColumn], [firstRow]).
 *
 * Positions in it are in "units", with x to the east, y to the north (so negative: the origin is the
 * north-west corner) and z up. A unit is how far the camera stays behind the rider, which grows with
 * the ride. That way a lap around town and a trip across a country are the same scene, only with
 * another map on it. Free of Android types so it can be unit tested.
 */
internal class FlyoverArea private constructor(
    val zoom: Int,
    val firstColumn: Int,
    val firstRow: Int,
    val columns: Int,
    val rows: Int,
    val unitMeters: Double,
    /** The ride's own extent, in units. */
    val span: Double,
    earthMeters: Double
) {
    private val tiles = 2.0.pow(zoom)

    /** The size of a map tile, in units. */
    val tileSize: Double = earthMeters / tiles / unitMeters
    val width: Double = columns * tileSize
    val height: Double = rows * tileSize

    /**
     * Hills are drawn higher than they are, the more so the further away the camera is. Not up close:
     * there it would turn the buildings that are in the elevation data into hills.
     */
    private val exaggeration = (1.4 * (unitMeters / 5200).pow(0.35)).coerceIn(1.0, 5.0)

    fun x(lng: Double): Double = (MapCamera.worldX(lng) * tiles - firstColumn) * tileSize
    fun y(lat: Double): Double = (firstRow - MapCamera.worldY(lat) * tiles) * tileSize

    fun z(elevationMeters: Double): Double = elevationMeters * exaggeration / unitMeters
    fun elevation(z: Double): Double = z * unitMeters / exaggeration

    /** The tiles close to the route, which the camera sees from nearby. */
    fun tilesAlong(xs: DoubleArray, ys: DoubleArray): Set<Pair<Int, Int>> {
        val found = LinkedHashSet<Pair<Int, Int>>()
        for (i in xs.indices) {
            val fromColumn = floor((xs[i] - DETAIL_DISTANCE) / tileSize).toInt().coerceIn(0, columns - 1)
            val toColumn = floor((xs[i] + DETAIL_DISTANCE) / tileSize).toInt().coerceIn(0, columns - 1)
            val fromRow = floor((-ys[i] - DETAIL_DISTANCE) / tileSize).toInt().coerceIn(0, rows - 1)
            val toRow = floor((-ys[i] + DETAIL_DISTANCE) / tileSize).toInt().coerceIn(0, rows - 1)
            for (column in fromColumn..toColumn) for (row in fromRow..toRow) found += column to row
        }
        return found
    }

    companion object {
        /** Keeps the height map within the 4096 pixels that every supported phone can handle. */
        const val MAX_TILES = 16

        private const val EARTH_METERS = 40_075_017.0
        private const val MIN_UNIT_METERS = 700.0
        private const val UNITS_AROUND = 5.5
        private const val DETAIL_DISTANCE = 1.1

        /** Elevation data gets no finer than this. */
        private const val MAX_ZOOM = 15

        fun around(points: List<RidePoint>): FlyoverArea {
            val west = MapCamera.worldX(points.minOf { it.lng })
            val east = MapCamera.worldX(points.maxOf { it.lng })
            val north = MapCamera.worldY(points.maxOf { it.lat })
            val south = MapCamera.worldY(points.minOf { it.lat })
            val middleLat = (points.minOf { it.lat } + points.maxOf { it.lat }) / 2
            val earth = EARTH_METERS * cos(middleLat * PI / 180)
            // The frame is upright, so an east-west ride needs more distance to fit.
            val spanMeters = max(south - north, (east - west) * 16 / 9) * earth
            val unit = max(spanMeters * 0.19, MIN_UNIT_METERS)
            val zoom = log2(earth / (unit * 1.8)).roundToInt().coerceIn(2, MAX_ZOOM)
            val tiles = 2.0.pow(zoom)
            val around = UNITS_AROUND * unit / earth

            // Starts and ends on even tiles, since the coarser data further out comes in tiles twice the size.
            fun first(edge: Double) = (floor((edge - around) * tiles / 2).toInt() * 2).coerceAtLeast(0)
            fun last(edge: Double) = (ceil((edge + around) * tiles / 2).toInt() * 2).coerceAtMost(tiles.toInt())
            fun count(first: Int, last: Int) = (last - first).coerceAtMost(MAX_TILES)
            val firstColumn = first(west)
            val firstRow = first(north)
            return FlyoverArea(
                zoom = zoom,
                firstColumn = firstColumn,
                firstRow = firstRow,
                columns = count(firstColumn, last(east)),
                rows = count(firstRow, last(south)),
                unitMeters = unit,
                span = spanMeters / unit,
                earthMeters = earth
            )
        }
    }
}

/**
 * Elevations of a [FlyoverArea], [PER_TILE] x [PER_TILE] to a tile. Packed into shorts, since a
 * large area has 16 million of them.
 */
internal class HeightMap(val area: FlyoverArea) {
    val width = area.columns * PER_TILE
    val height = area.rows * PER_TILE
    private val packed = ShortArray(width * height)

    operator fun get(column: Int, row: Int): Double =
        (packed[row * width + column].toInt() and 0xFFFF) / PACKING - PACKED_OFFSET

    operator fun set(column: Int, row: Int, meters: Double) {
        // The sea floor is in the data too, but water is drawn flat.
        packed[row * width + column] =
            ((meters.coerceIn(0.0, 8860.0) + PACKED_OFFSET) * PACKING).roundToInt().toShort()
    }

    /** The elevation in meters at a position in the area. */
    fun at(x: Double, y: Double): Double {
        val column = (x / area.tileSize * PER_TILE - 0.5).coerceIn(0.0, width - 1.0)
        val row = (-y / area.tileSize * PER_TILE - 0.5).coerceIn(0.0, height - 1.0)
        val c = column.toInt().coerceAtMost(width - 2)
        val r = row.toInt().coerceAtMost(height - 2)
        val fc = column - c
        val fr = row - r
        return (this[c, r] * (1 - fc) + this[c + 1, r] * fc) * (1 - fr) +
            (this[c, r + 1] * (1 - fc) + this[c + 1, r + 1] * fc) * fr
    }

    companion object {
        const val PER_TILE = 256
        private const val PACKING = 7.0
        private const val PACKED_OFFSET = 10.0
    }
}
