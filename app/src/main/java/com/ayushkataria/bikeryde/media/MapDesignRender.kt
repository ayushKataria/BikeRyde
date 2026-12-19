package com.ayushkataria.bikeryde.media

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import com.ayushkataria.bikeryde.ride.RidePoint
import com.ayushkataria.bikeryde.ride.RouteProjection
import java.util.Locale
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * [RenderDesign.MAP]: a dark map with the route glowing on it, fading to black above the stats.
 * Needs [RideRenderData.map], from [MapBackdropLoader].
 */
internal class MapDesignRender private constructor(
    width: Int,
    height: Int,
    data: RideRenderData,
    backgrounds: BackgroundImageCache,
    map: MapBackdrop?
) : PreparedRender(width, height, data, backgrounds, geometry(width, height, map), onPhoto = true) {

    constructor(width: Int, height: Int, data: RideRenderData, backgrounds: BackgroundImageCache) :
        this(width, height, data, backgrounds, data.map)

    private val margin = width * MARGIN
    private val mapHeight = width * MAP_HEIGHT / MAP_WIDTH.toFloat()
    private val mapSource: Bitmap? = map?.bitmap
    private val mapPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    /**
     * The map with the route revealed so far burnt into it. A video only adds each frame's new
     * stretch, so a frame costs the same however long the route already is.
     */
    private val mapLayer: Bitmap by lazy {
        Bitmap.createBitmap(width, mapHeight.roundToInt(), Bitmap.Config.ARGB_8888)
    }
    private val mapLayerCanvas by lazy { Canvas(mapLayer) }

    /** How many of [linePoints] are on [mapLayer]. */
    private var drawnPoints = 0

    /** Indices into the route's points, skipping those too close together to see: a long trip has
     * tens of thousands of points on a few thousand pixels. */
    private val lineIndices: IntArray = run {
        val minStep = width * 0.0015f
        val kept = mutableListOf<Int>()
        var last: PointF? = null
        projectedPoints.forEachIndexed { i, point ->
            val previous = last
            if (previous == null || i == projectedPoints.lastIndex ||
                hypot(point.x - previous.x, point.y - previous.y) >= minStep
            ) {
                kept += i
                last = point
            }
        }
        kept.toIntArray()
    }
    private val linePoints: List<PointF> = lineIndices.map { projectedPoints[it] }

    /** The color of the line from each of [linePoints] to the next. */
    private val lineColors: IntArray = run {
        val chunks = coloring.chunks
        var chunk = 0
        IntArray(lineIndices.size) { i ->
            while (chunk < chunks.lastIndex && chunks[chunk].end <= lineIndices[i]) chunk++
            chunks.getOrNull(chunk)?.color ?: RenderColors.mapRoute
        }
    }

    /** Overlapping strokes keep the brighter color instead of adding up, so stretches drawn one by
     * one join without visible seams, and the map's place names stay readable through the glow. */
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        xfermode = PorterDuffXfermode(PorterDuff.Mode.LIGHTEN)
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = width * 0.0065f
    }

    private val backgroundPaint = Paint().apply { color = RenderColors.mapBackground }
    private val fadePaint = Paint().apply {
        shader = LinearGradient(
            0f, mapHeight * 0.78f, 0f, mapHeight, Color.TRANSPARENT, RenderColors.mapBackground, Shader.TileMode.CLAMP
        )
    }
    private val headerFadePaint = Paint().apply {
        shader = LinearGradient(
            0f, 0f, 0f, height * 0.12f, Color.argb(200, 0, 0, 0), Color.TRANSPARENT, Shader.TileMode.CLAMP
        )
    }

    private val titlePaint = textPaint(0.044f, Color.WHITE, bold = true)
    private val wordmarkPaint = textPaint(0.034f, RenderColors.mapRoute, bold = true).apply {
        textAlign = Paint.Align.RIGHT
    }
    private val labelPaint = textPaint(0.032f, Color.parseColor("#9A9A9E"))
    private val distancePaint = textPaint(0.15f, Color.WHITE, bold = true)
    private val unitPaint = textPaint(0.062f, RenderColors.mapRoute, bold = true)
    private val valuePaint = textPaint(0.05f, Color.WHITE, bold = true)
    private val emptyPaint = textPaint(0.04f, Color.parseColor("#9A9A9E")).apply { textAlign = Paint.Align.CENTER }
    private val creditPaint = textPaint(0.0185f, Color.parseColor("#85858A")).apply { textAlign = Paint.Align.CENTER }
    private val dividerPaint = Paint().apply {
        color = Color.parseColor("#333336")
        strokeWidth = width * 0.0018f
    }

    private val columnWidth = (width - margin * 2) / 3f

    init {
        // Sized once for the final values, so that text doesn't shrink while a video plays.
        val (number, unit) = split(distanceText(allPoints.size))
        shrinkToFit(distancePaint, number, width - margin * 2 - unitPaint.measureText(" $unit"))
        val highest = data.elevations?.indices?.maxByOrNull { data.elevations[it] } ?: 0
        val widest = listOf(durationText(allPoints.size), avgSpeedText, lastStatText(highest + 1))
            .maxBy { valuePaint.measureText(it) }
        shrinkToFit(valuePaint, widest, columnWidth * 0.88f)
        shrinkToFit(titlePaint, data.title, width - margin * 3 - wordmarkPaint.measureText(WORDMARK))
    }

    /** What gets drawn on top of the map, where its own place names would end up half hidden. */
    fun coveredAreas(): List<RectF> {
        val baseline = height * 0.052f
        val top = baseline - titlePaint.textSize
        val bottom = baseline + titlePaint.descent()
        return markerAndLabelAreas() + listOf(
            RectF(margin, top, margin + titlePaint.measureText(data.title), bottom),
            RectF(width - margin - wordmarkPaint.measureText(WORDMARK), top, width - margin, bottom)
        )
    }

    override fun draw(canvas: Canvas, progress: Float, dayIndex: Int, daySegmentProgress: Float) {
        canvas.drawColor(RenderColors.mapBackground)
        val visibleCount = if (hasRoute) visibleCountAt(progress) else 0
        if (hasRoute) {
            updateMapLayer(visibleCount)
            canvas.drawBitmap(mapLayer, 0f, 0f, null)
        }
        drawFadesAndTitle(canvas)

        if (hasRoute) {
            if (data.showStops) drawStops(canvas, visibleCount) else drawEndpoints(canvas, visibleCount)
            drawCurrentPosition(canvas, visibleCount)
            drawCaption(canvas, dayIndex, dayFadeAlpha(daySegmentProgress))
        } else {
            canvas.drawText("No route data", width / 2f, mapHeight / 2f, emptyPaint)
        }
        drawStatLabels(canvas)
        drawNumbers(canvas, visibleCount)
    }

    // The parts that [FlyoverRender] puts around its 3D view.

    /** Everything that stays the same from frame to frame, with nothing where the map goes. */
    fun drawFixedParts(canvas: Canvas) {
        drawFadesAndTitle(canvas)
        canvas.drawRect(0f, mapHeight, width.toFloat(), height.toFloat(), backgroundPaint)
        drawStatLabels(canvas)
    }

    fun drawDayCaption(canvas: Canvas, dayIndex: Int, daySegmentProgress: Float) =
        drawCaption(canvas, dayIndex, dayFadeAlpha(daySegmentProgress))

    fun routeColorAt(pointIndex: Int): Int = coloring.colorAt(pointIndex)
    fun routeColors(): IntArray = IntArray(allPoints.size, ::routeColorAt)

    private fun drawFadesAndTitle(canvas: Canvas) {
        if (hasRoute) canvas.drawRect(0f, mapHeight * 0.78f, width.toFloat(), mapHeight + 1f, fadePaint)
        canvas.drawRect(0f, 0f, width.toFloat(), height * 0.12f, headerFadePaint)
        canvas.drawText(data.title, margin, height * 0.052f, titlePaint)
        canvas.drawText(WORDMARK, width - margin, height * 0.052f, wordmarkPaint)
    }

    private fun updateMapLayer(visibleCount: Int) {
        val target = lineIndices.binarySearch(visibleCount - 1).let { if (it >= 0) it + 1 else -it - 1 }
        if (drawnPoints == 0 || target < drawnPoints) {
            mapLayerCanvas.drawColor(RenderColors.mapBackground)
            mapSource?.let { mapLayerCanvas.drawBitmap(it, null, Rect(0, 0, mapLayer.width, mapLayer.height), mapPaint) }
            drawnPoints = 1
        }
        while (drawnPoints < target) {
            val from = drawnPoints - 1
            var to = from + 1
            while (to < target - 1 && lineColors[to] == lineColors[from]) to++
            drawStretch(from, to)
            drawnPoints = to + 1
        }
    }

    private fun drawStretch(from: Int, to: Int) {
        val path = RouteProjection.smoothedPath(linePoints, from, to)
        val color = lineColors[from]
        for (step in GLOW_STEPS downTo 1) {
            val distance = step / GLOW_STEPS.toFloat()
            val strength = GLOW_STRENGTH * (1 - distance) * (1 - distance) + 0.02f
            glowPaint.strokeWidth = linePaint.strokeWidth + width * GLOW_WIDTH * distance
            glowPaint.color = scale(color, strength)
            mapLayerCanvas.drawPath(path, glowPaint)
        }
        linePaint.color = color
        mapLayerCanvas.drawPath(path, linePaint)
    }

    private fun drawStatLabels(canvas: Canvas) {
        canvas.drawText("Distance", margin, height * 0.738f, labelPaint)

        val top = height * 0.84f
        val bottom = height * 0.925f
        canvas.drawLine(margin, top, width - margin, top, dividerPaint)
        canvas.drawLine(margin, bottom, width - margin, bottom, dividerPaint)
        val labels = listOf("Time on road", "Avg speed", if (data.showElevation) "Elevation" else "Max speed")
        labels.forEachIndexed { column, label ->
            if (column > 0) {
                val lineX = margin + columnWidth * column
                canvas.drawLine(lineX, top, lineX, bottom, dividerPaint)
            }
            canvas.drawText(label, columnX(column), height * 0.868f, labelPaint)
        }

        canvas.drawText(CREDIT_LINE_1, width / 2f, height * 0.951f, creditPaint)
        canvas.drawText(CREDIT_LINE_2, width / 2f, height * 0.967f, creditPaint)
    }

    /** The stats' values once [visibleCount] of the route's points are behind the rider. */
    fun drawNumbers(canvas: Canvas, visibleCount: Int) {
        val (number, unit) = split(distanceText(visibleCount))
        canvas.drawText(number, margin, height * 0.81f, distancePaint)
        canvas.drawText(unit, margin + distancePaint.measureText("$number "), height * 0.81f, unitPaint)
        val values = listOf(durationText(visibleCount), avgSpeedText, lastStatText(visibleCount))
        values.forEachIndexed { column, value -> canvas.drawText(value, columnX(column), height * 0.903f, valuePaint) }
    }

    private fun columnX(column: Int): Float = margin + columnWidth * column + if (column > 0) columnWidth * 0.12f else 0f

    private fun lastStatText(visibleCount: Int): String =
        if (data.showElevation) {
            data.elevations?.getOrNull(visibleCount - 1)?.let { String.format(Locale.US, "%,d m", it.roundToInt()) } ?: "–"
        } else {
            maxSpeedText
        }

    private fun textPaint(size: Float, textColor: Int, bold: Boolean = false) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = textColor
        textSize = width * size
        typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    }

    private fun shrinkToFit(paint: Paint, text: String, available: Float) {
        val measured = paint.measureText(text)
        if (measured > available) paint.textSize *= available / measured
    }

    /** "12.34 km" as its number and unit. */
    private fun split(text: String): Pair<String, String> = text.substringBefore(' ') to text.substringAfter(' ')

    private fun scale(color: Int, strength: Float): Int = Color.rgb(
        (Color.red(color) * strength).roundToInt(),
        (Color.green(color) * strength).roundToInt(),
        (Color.blue(color) * strength).roundToInt()
    )

    companion object {
        /** The map's size in logical pixels: the full width of the frame, and 73% of its height. */
        const val MAP_WIDTH = 432
        const val MAP_HEIGHT = 560

        private const val MARGIN = 0.06f
        private const val WORDMARK = "BikeRyde"
        private const val GLOW_STEPS = 9
        private const val GLOW_STRENGTH = 0.75f
        private const val GLOW_WIDTH = 0.05f

        /** Required by the map's providers on anything made with it. */
        private const val CREDIT_LINE_1 = "Map: OpenFreeMap © OpenMapTiles, data from OpenStreetMap"
        private const val CREDIT_LINE_2 = "Terrain: Mapzen, SRTM and GMTED2010 courtesy of the U.S. Geological Survey"

        /** Leaves room for the title above the route, and for labels and the fade below it. */
        fun cameraFor(points: List<RidePoint>): MapCamera = MapCamera.fit(
            points, MAP_WIDTH, MAP_HEIGHT,
            left = MAP_WIDTH * 0.12, top = MAP_HEIGHT * 0.17, right = MAP_WIDTH * 0.88, bottom = MAP_HEIGHT * 0.78
        )

        private fun geometry(width: Int, height: Int, map: MapBackdrop?): RenderGeometry {
            val margin = width * MARGIN
            val mapHeight = width * MAP_HEIGHT / MAP_WIDTH.toFloat()
            val scale = width / MAP_WIDTH.toFloat()
            return RenderGeometry(
                routeArea = RectF(margin, height * 0.12f, width - margin, mapHeight * 0.78f),
                unit = width - margin * 2f,
                labelBounds = RectF(margin * 0.5f, height * 0.075f, width - margin * 0.5f, mapHeight * 0.95f),
                labelObstacles = emptyList(),
                captionArea = RectF(margin, 0f, width - margin, mapHeight * 0.95f),
                project = map?.camera?.let { camera ->
                    { PointF((camera.x(it.lng) * scale).toFloat(), (camera.y(it.lat) * scale).toFloat()) }
                },
                darkLabels = true
            )
        }
    }
}
