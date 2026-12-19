package com.ayushkataria.bikeryde.media

import kotlin.math.abs
import kotlin.math.min

/** A rectangle in fractions (0..1) of the frame, so it means the same at any render size. */
data class FractionRect(val left: Float, val top: Float, val right: Float, val bottom: Float)

/** Where [RenderDesign.PHOTO] draws its stats and route. [darkText] is set over very bright areas. */
data class OverlayPlacement(val stats: FractionRect, val route: FractionRect, val darkText: Boolean) {

    /** Flattened for WorkManager input data, which can't carry objects. */
    fun toFloatArray(): FloatArray = floatArrayOf(
        stats.left, stats.top, stats.right, stats.bottom,
        route.left, route.top, route.right, route.bottom,
        if (darkText) 1f else 0f
    )

    companion object {
        fun fromFloatArray(values: FloatArray?): OverlayPlacement? {
            if (values == null || values.size != 9) return null
            return OverlayPlacement(
                stats = FractionRect(values[0], values[1], values[2], values[3]),
                route = FractionRect(values[4], values[5], values[6], values[7]),
                darkText = values[8] > 0.5f
            )
        }
    }
}

/**
 * A photo boiled down to a coarse grid of cells (row by row), each value 0..1: how much detail the
 * cell holds, how bright it is, and how much of it the photo's subject covers (0 when unknown).
 */
internal class PhotoGrid(
    val cols: Int,
    val rows: Int,
    val detail: FloatArray,
    val brightness: FloatArray,
    val subject: FloatArray = FloatArray(cols * rows)
) {
    companion object {
        /** One grid standing in for several photos, so a spot only counts as calm if it is calm in
         * all of them. Brightness keeps the darkest value: dark text has to be readable on each. */
        fun worstOf(grids: List<PhotoGrid>): PhotoGrid = grids.reduce { a, b ->
            PhotoGrid(
                cols = a.cols,
                rows = a.rows,
                detail = FloatArray(a.detail.size) { maxOf(a.detail[it], b.detail[it]) },
                brightness = FloatArray(a.brightness.size) { minOf(a.brightness[it], b.brightness[it]) },
                subject = FloatArray(a.subject.size) { maxOf(a.subject[it], b.subject[it]) }
            )
        }
    }
}

/**
 * Finds the best spot for the stats + route block: tries it at several sizes and positions, with
 * the stats above and below the route, and keeps whichever covers the least detail. Free of Android
 * types so it can be unit tested.
 *
 * Lengths here are in multiples of the frame's width, so the route's shape isn't distorted.
 */
internal object OverlayPlacer {

    private const val STATS_WIDTH = 0.62f
    private const val STATS_HEIGHT = 0.2f
    private const val ROUTE_MAX_SIZE = 0.62f
    private const val GAP = 0.06f

    private const val SIDE_MARGIN = 0.06f
    private const val VERTICAL_MARGIN = 0.07f

    /** Day captions own the frame below this line. */
    private const val CAPTION_TOP = 0.8f

    private val scales = floatArrayOf(1f, 0.88f, 0.76f)
    private const val COLUMN_STEPS = 8
    private const val ROW_STEPS = 24

    private const val DARK_TEXT_BRIGHTNESS = 0.85f

    /**
     * @param grid the photo(s) to place over, or null for a plain background.
     * @param routeAspect the route's width divided by its height.
     * @param frameAspect the frame's height divided by its width.
     * @param hasCaptions keeps the block out of the caption band at the bottom.
     */
    fun place(
        grid: PhotoGrid?,
        routeAspect: Float,
        frameAspect: Float,
        position: OverlayPosition,
        hasCaptions: Boolean
    ): OverlayPlacement {
        val aspect = routeAspect.coerceIn(0.25f, 4f)
        // With nothing to avoid, the middle simply looks best.
        val effectivePosition =
            if (grid == null && position == OverlayPosition.AUTO) OverlayPosition.MIDDLE else position
        val (bandStart, bandEnd) = when (effectivePosition) {
            OverlayPosition.AUTO -> 0f to 1f
            OverlayPosition.TOP -> 0f to 0.25f
            OverlayPosition.MIDDLE -> 0.375f to 0.625f
            OverlayPosition.BOTTOM -> 0.75f to 1f
        }
        val top = frameAspect * VERTICAL_MARGIN
        val bottom = frameAspect * (if (hasCaptions) CAPTION_TOP else 1f - VERTICAL_MARGIN)

        var bestCost = Float.MAX_VALUE
        var best: Pair<FractionRect, FractionRect>? = null
        for (scale in scales) {
            val statsWidth = STATS_WIDTH * scale
            val statsHeight = STATS_HEIGHT * scale
            val routeWidth = min(ROUTE_MAX_SIZE, ROUTE_MAX_SIZE * aspect) * scale
            val routeHeight = routeWidth / aspect
            val gap = GAP * scale
            val blockWidth = maxOf(statsWidth, routeWidth)
            val blockHeight = statsHeight + gap + routeHeight
            val slackX = 1f - 2 * SIDE_MARGIN - blockWidth
            val slackY = (bottom - top - blockHeight).coerceAtLeast(0f)

            for (row in 0..ROW_STEPS) {
                val down = bandStart + (bandEnd - bandStart) * row / ROW_STEPS
                val blockTop = top + slackY * down
                for (col in 0..COLUMN_STEPS) {
                    val across = col / COLUMN_STEPS.toFloat()
                    val centerX = SIDE_MARGIN + blockWidth / 2f + slackX * across
                    for (statsFirst in booleanArrayOf(true, false)) {
                        val statsTop = if (statsFirst) blockTop else blockTop + routeHeight + gap
                        val routeTop = if (statsFirst) blockTop + statsHeight + gap else blockTop
                        val stats = fractionRect(centerX, statsTop, statsWidth, statsHeight, frameAspect)
                        val route = fractionRect(centerX, routeTop, routeWidth, routeHeight, frameAspect)
                        // Small nudges that only decide between otherwise similar spots.
                        val preference = (1f - scale) * 0.25f +
                            abs(across - 0.5f) * 0.04f +
                            (if (grid == null) abs(down - 0.5f) else down) * 0.03f +
                            (if (statsFirst) 0f else 0.02f)
                        val cost = preference + (grid?.let { coverCost(it, stats, route) } ?: 0f)
                        if (cost < bestCost) {
                            bestCost = cost
                            best = stats to route
                        }
                    }
                }
            }
        }
        val (stats, route) = requireNotNull(best)
        val darkText = grid != null && average(grid, grid.brightness, stats) > DARK_TEXT_BRIGHTNESS
        return OverlayPlacement(stats, route, darkText)
    }

    /** Text needs calm more than the thick route line does, and neither should cover the subject. */
    private fun coverCost(grid: PhotoGrid, stats: FractionRect, route: FractionRect): Float =
        average(grid, grid.detail, stats) * 0.6f +
            average(grid, grid.detail, route) * 0.4f +
            average(grid, grid.subject, stats) * 3f +
            average(grid, grid.subject, route) * 1.5f

    private fun average(grid: PhotoGrid, values: FloatArray, rect: FractionRect): Float {
        val firstCol = (rect.left * grid.cols).toInt().coerceIn(0, grid.cols - 1)
        val lastCol = (rect.right * grid.cols).toInt().coerceIn(firstCol, grid.cols - 1)
        val firstRow = (rect.top * grid.rows).toInt().coerceIn(0, grid.rows - 1)
        val lastRow = (rect.bottom * grid.rows).toInt().coerceIn(firstRow, grid.rows - 1)
        var sum = 0f
        for (row in firstRow..lastRow) {
            for (col in firstCol..lastCol) sum += values[row * grid.cols + col]
        }
        return sum / ((lastRow - firstRow + 1) * (lastCol - firstCol + 1))
    }

    private fun fractionRect(centerX: Float, top: Float, width: Float, height: Float, frameAspect: Float) =
        FractionRect(
            left = centerX - width / 2f,
            top = top / frameAspect,
            right = centerX + width / 2f,
            bottom = (top + height) / frameAspect
        )
}
