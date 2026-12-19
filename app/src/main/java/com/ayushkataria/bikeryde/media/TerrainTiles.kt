package com.ayushkataria.bikeryde.media

import android.content.Context
import android.graphics.BitmapFactory
import com.ayushkataria.bikeryde.ride.RidePoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.math.floor
import kotlin.math.pow

/**
 * Ground elevations from the Terrain Tiles on AWS, the same ones that shade the hills of the map.
 * They never change, so each is downloaded once and then kept in the app's cache folder.
 */
internal object TerrainTiles {
    const val SIZE = 256
    private const val MAX_CACHE_BYTES = 80L * 1024 * 1024

    /** For elevations along a route: the finest zoom that needs at most this many tiles is used. */
    private const val MAX_ROUTE_ZOOM = 13
    private const val MAX_ROUTE_TILES = 24

    private val client by lazy {
        OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).callTimeout(30, TimeUnit.SECONDS).build()
    }
    private val downloads = Semaphore(5)

    /** Hands each of the [tiles] (column to row, at [zoom]) to [use] as [SIZE] x [SIZE] elevations in meters. */
    suspend fun forEach(
        context: Context,
        zoom: Int,
        tiles: Collection<Pair<Int, Int>>,
        use: (column: Int, row: Int, meters: FloatArray) -> Unit
    ) {
        val folder = File(context.cacheDir, "terrain").apply { mkdirs() }
        coroutineScope {
            tiles.map { (column, row) ->
                async(Dispatchers.IO) { downloads.withPermit { fetch(folder, zoom, column, row) } }
            }.awaitAll()
        }
        withContext(Dispatchers.Default) {
            for ((column, row) in tiles) use(column, row, decode(file(folder, zoom, column, row)))
        }
        withContext(Dispatchers.IO) { trim(folder) }
    }

    /** The ground's elevation in meters at each of [points]. Throws [MapUnavailableException] if it can't be loaded. */
    suspend fun elevationsAlong(context: Context, points: List<RidePoint>): FloatArray {
        val (zoom, tiles) = withContext(Dispatchers.Default) {
            (MAX_ROUTE_ZOOM downTo 0).firstNotNullOf { zoom ->
                val count = 2.0.pow(zoom)
                val needed = points.mapTo(HashSet()) {
                    floor(MapCamera.worldX(it.lng) * count).toInt() to floor(MapCamera.worldY(it.lat) * count).toInt()
                }
                (zoom to needed).takeIf { needed.size <= MAX_ROUTE_TILES || zoom == 0 }
            }
        }
        val loaded = HashMap<Pair<Int, Int>, FloatArray>()
        forEach(context, zoom, tiles) { column, row, meters -> loaded[column to row] = meters }
        return withContext(Dispatchers.Default) {
            val count = 2.0.pow(zoom)
            FloatArray(points.size) { i ->
                val x = MapCamera.worldX(points[i].lng) * count
                val y = MapCamera.worldY(points[i].lat) * count
                sample(loaded.getValue(floor(x).toInt() to floor(y).toInt()), x - floor(x), y - floor(y))
            }
        }
    }

    /** Between the nearest four elevations of a tile, at a position from 0 to 1 in it. */
    private fun sample(meters: FloatArray, x: Double, y: Double): Float {
        val column = (x * SIZE - 0.5).coerceIn(0.0, SIZE - 1.0)
        val row = (y * SIZE - 0.5).coerceIn(0.0, SIZE - 1.0)
        val c = column.toInt().coerceAtMost(SIZE - 2)
        val r = row.toInt().coerceAtMost(SIZE - 2)
        val fc = (column - c).toFloat()
        val fr = (row - r).toFloat()
        fun at(dc: Int, dr: Int) = meters[(r + dr) * SIZE + c + dc]
        return (at(0, 0) * (1 - fc) + at(1, 0) * fc) * (1 - fr) + (at(0, 1) * (1 - fc) + at(1, 1) * fc) * fr
    }

    private fun file(folder: File, zoom: Int, column: Int, row: Int) = File(folder, "${zoom}_${column}_$row.png")

    private fun fetch(folder: File, zoom: Int, column: Int, row: Int) {
        val file = file(folder, zoom, column, row)
        if (file.exists()) {
            file.setLastModified(System.currentTimeMillis())
            return
        }
        val url = "https://s3.amazonaws.com/elevation-tiles-prod/terrarium/$zoom/$column/$row.png"
        var failure: IOException? = null
        repeat(2) {
            try {
                client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                    if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                    // Renamed once complete, so a download that breaks off never counts as a tile.
                    val partial = File.createTempFile("tile", null, folder)
                    try {
                        partial.outputStream().use { response.body!!.byteStream().copyTo(it) }
                        if (!partial.renameTo(file)) throw IOException("Couldn't store the tile")
                    } finally {
                        partial.delete()
                    }
                }
                return
            } catch (e: IOException) {
                failure = e
            }
        }
        throw MapUnavailableException("Terrain: ${failure?.message}")
    }

    private fun decode(file: File): FloatArray {
        val options = BitmapFactory.Options().apply { inPremultiplied = false }
        val bitmap = BitmapFactory.decodeFile(file.path, options)
        if (bitmap == null || bitmap.width != SIZE || bitmap.height != SIZE) {
            file.delete()
            throw MapUnavailableException("Damaged terrain tile")
        }
        val pixels = IntArray(SIZE * SIZE)
        bitmap.getPixels(pixels, 0, SIZE, 0, 0, SIZE, SIZE)
        bitmap.recycle()
        return FloatArray(pixels.size) {
            val p = pixels[it]
            (p shr 16 and 0xFF) * 256f + (p shr 8 and 0xFF) + (p and 0xFF) / 256f - 32768f
        }
    }

    private fun trim(folder: File) {
        val files = folder.listFiles().orEmpty().sortedByDescending { it.lastModified() }
        var total = 0L
        for (file in files) {
            total += file.length()
            if (total > MAX_CACHE_BYTES) file.delete()
        }
    }
}
