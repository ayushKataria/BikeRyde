package com.ayushkataria.bikeryde.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** Everything a flyover is drawn from: the ground of its area, and the map to put on it. */
internal class FlyoverScene(
    val area: FlyoverArea,
    val heights: HeightMap,
    /** The whole area, in pieces of [BLOCK] x [BLOCK] tiles. Keyed by column and row of the piece. */
    val blockMaps: Map<Pair<Int, Int>, Bitmap>,
    /** Sharper maps of the tiles along the route, or none if only the final view is needed. */
    val tileMaps: Map<Pair<Int, Int>, Bitmap>
) {
    /** Frees the maps, for when a [FlyoverRender] that has its own copy is the last to need them. */
    fun recycle() = (blockMaps.values + tileMaps.values).forEach { it.recycle() }

    companion object {
        const val BLOCK = 4

        /** The maps are this much brighter than they should look, so that 16-bit color is fine enough for them. */
        const val MAP_BRIGHTNESS = 2.5f
    }
}

internal object FlyoverSceneLoader {
    /** How many maps to draw at once. MapLibre draws each on its own thread. */
    private const val PARALLEL_MAPS = 3

    /** Where finer ground data meets coarser, it fades in over this many elevations. */
    private const val SEAM = 24

    /** Roads and water stand out more than on the flat map, since they are seen at an angle and shaded. */
    private val flyoverColors = mapOf(
        "road-minor" to "#34343a",
        "road-tertiary" to "#505058",
        "road-primary" to "#5c5c66",
        "road-trunk" to "#6a6a75",
        "waterway" to "#16283a",
        "water" to "#0c1826",
        "state-border" to "#55555c"
    )

    /**
     * Loads the scene for [data]. Without [closeUp], only what the camera sees once it has pulled
     * back. Throws [MapUnavailableException] if any of it can't be loaded.
     */
    suspend fun load(
        context: Context,
        data: RideRenderData,
        closeUp: Boolean,
        onProgress: suspend (Float) -> Unit = {}
    ): FlyoverScene {
        val area = FlyoverArea.around(data.allPoints)
        val closeTiles = if (!closeUp) emptySet() else withContext(Dispatchers.Default) {
            val route = FlyoverPath(data, area) { _, _ -> 0.0 }
            area.tilesAlong(route.xs, route.ys)
        }
        val heights = loadHeights(context, area, closeTiles)
        onProgress(0.2f)

        val style = mapStyle(context)
        val blocks = (0 until (area.columns + FlyoverScene.BLOCK - 1) / FlyoverScene.BLOCK).flatMap { column ->
            (0 until (area.rows + FlyoverScene.BLOCK - 1) / FlyoverScene.BLOCK).map { row -> column to row }
        }
        val done = AtomicInteger()
        val limit = Semaphore(PARALLEL_MAPS)
        return coroutineScope {
            suspend fun map(zoom: Int, left: Int, top: Int, tiles: Int, size: Int, ratio: Float): Bitmap =
                limit.withPermit {
                    val world = 2.0.pow(area.zoom)
                    val camera = MapCamera((left + tiles / 2.0) / world, (top + tiles / 2.0) / world, zoom.toDouble(), size, size)
                    val bitmap = MapBackdropLoader.image(context, style, camera, ratio)
                    val compact = withContext(Dispatchers.Default) { bitmap.copy(Bitmap.Config.RGB_565, false) }
                    bitmap.recycle()
                    onProgress(0.2f + 0.8f * done.incrementAndGet() / (blocks.size + closeTiles.size))
                    compact
                }

            val blockMaps = blocks.map { (column, row) ->
                async {
                    val n = FlyoverScene.BLOCK
                    (column to row) to map(area.zoom - 1, area.firstColumn + column * n, area.firstRow + row * n, n, 1024, 1f)
                }
            }
            val tileMaps = closeTiles.map { (column, row) ->
                async { (column to row) to map(area.zoom, area.firstColumn + column, area.firstRow + row, 1, 512, 2f) }
            }
            FlyoverScene(area, heights, blockMaps.awaitAll().toMap(), tileMaps.awaitAll().toMap())
        }
    }

    private suspend fun loadHeights(context: Context, area: FlyoverArea, closeTiles: Set<Pair<Int, Int>>): HeightMap {
        val size = TerrainTiles.SIZE
        val heights = withContext(Dispatchers.Default) { HeightMap(area) }

        // The whole area at half the detail, in tiles that cover 2 x 2 of the area's.
        val coarseWidth = heights.width / 2
        val coarseHeight = heights.height / 2
        val coarse = FloatArray(coarseWidth * coarseHeight)
        val coarseTiles = (0 until area.columns / 2).flatMap { column ->
            (0 until area.rows / 2).map { row -> area.firstColumn / 2 + column to area.firstRow / 2 + row }
        }
        TerrainTiles.forEach(context, area.zoom - 1, coarseTiles) { column, row, meters ->
            val left = (column - area.firstColumn / 2) * size
            val top = (row - area.firstRow / 2) * size
            for (y in 0 until size) meters.copyInto(coarse, (top + y) * coarseWidth + left, y * size, (y + 1) * size)
        }
        withContext(Dispatchers.Default) {
            for (y in 0 until heights.height) {
                val row = (y / 2.0 - 0.25).coerceIn(0.0, coarseHeight - 1.0)
                val r = row.toInt().coerceAtMost(coarseHeight - 2)
                val fr = row - r
                for (x in 0 until heights.width) {
                    val column = (x / 2.0 - 0.25).coerceIn(0.0, coarseWidth - 1.0)
                    val c = column.toInt().coerceAtMost(coarseWidth - 2)
                    val fc = column - c
                    val i = r * coarseWidth + c
                    heights[x, y] = (coarse[i] * (1 - fc) + coarse[i + 1] * fc) * (1 - fr) +
                        (coarse[i + coarseWidth] * (1 - fc) + coarse[i + coarseWidth + 1] * fc) * fr
                }
            }
        }

        // Full detail along the route.
        val closeWorldTiles = closeTiles.map { (column, row) -> area.firstColumn + column to area.firstRow + row }
        TerrainTiles.forEach(context, area.zoom, closeWorldTiles) { worldColumn, worldRow, meters ->
            val column = worldColumn - area.firstColumn
            val row = worldRow - area.firstRow
            val openLeft = (column - 1 to row) !in closeTiles
            val openRight = (column + 1 to row) !in closeTiles
            val openTop = (column to row - 1) !in closeTiles
            val openBottom = (column to row + 1) !in closeTiles
            for (y in 0 until size) for (x in 0 until size) {
                var edge = SEAM
                if (openLeft) edge = min(edge, x)
                if (openRight) edge = min(edge, size - 1 - x)
                if (openTop) edge = min(edge, y)
                if (openBottom) edge = min(edge, size - 1 - y)
                val share = edge / SEAM.toDouble()
                val c = column * size + x
                val r = row * size + y
                heights[c, r] = heights[c, r] * (1 - share) + meters[y * size + x] * share
            }
        }
        return heights
    }

    /** The app's map style without names (they'd lie flat on the ground) or hill shading (the ground has real hills). */
    private suspend fun mapStyle(context: Context): String = withContext(Dispatchers.IO) {
        val style = JSONObject(MapBackdropLoader.baseStyle(context))
        style.getJSONObject("sources").remove("terrain")
        val layers = style.getJSONArray("layers")
        val kept = JSONArray()
        for (i in 0 until layers.length()) {
            val layer = layers.getJSONObject(i)
            if (layer.getString("type") in listOf("symbol", "hillshade")) continue
            val paint = layer.getJSONObject("paint")
            for (key in paint.keys().asSequence().filter { it.endsWith("-color") }.toList()) {
                paint.put(key, brightened(flyoverColors[layer.getString("id")] ?: paint.getString(key)))
            }
            kept.put(layer)
        }
        style.put("layers", kept).toString()
    }

    private fun brightened(hex: String): String {
        val color = Color.parseColor(hex)
        fun part(value: Int) = (value * FlyoverScene.MAP_BRIGHTNESS).roundToInt().coerceAtMost(255)
        return "#%06x".format(Color.rgb(part(Color.red(color)), part(Color.green(color)), part(Color.blue(color))) and 0xFFFFFF)
    }
}
