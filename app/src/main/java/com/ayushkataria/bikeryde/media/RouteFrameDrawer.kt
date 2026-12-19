package com.ayushkataria.bikeryde.media

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.location.Location
import com.ayushkataria.bikeryde.ride.RideEventAction
import com.ayushkataria.bikeryde.ride.RidePoint
import com.ayushkataria.bikeryde.ride.RouteProjection
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.min

/**
 * Draws a ride's route + stats overlay. [prepare] does all the *per-render* work once — geometry,
 * point projection, distance prefix sums, and every [Paint] — and returns a [PreparedRender] whose
 * [PreparedRender.draw] is called once per output frame (a static image is just one call at
 * `progress = 1f`; a video calls it once per frame, sweeping 0..1).
 *
 * This split exists because [PreparedRender.draw] used to redo all of that setup — including a full
 * scan of every GPS point for distance (via the relatively expensive [Location.distanceBetween])
 * and re-projecting every visible point — on *every single frame*. At a few hundred frames per
 * video, that repeated O(points) work was slow enough to blow well past the target render duration,
 * and since the encoder stamps each frame's timestamp from when it actually arrives (not a fixed
 * clock), slow frames don't just make the render take longer — they make the *video's own playback*
 * stutter, because frames physically arrive at uneven intervals. Precomputing once fixes both.
 *
 * Each [RenderDesign] is its own [PreparedRender] subclass; to add a design, add one of those and a
 * branch in [prepare].
 */
object RouteFrameDrawer {

    /**
     * @param data for [RenderDesign.PHOTO], must have been through [OverlayPlacementResolver] first;
     *   for [RenderDesign.MAP], through [MapBackdropLoader].
     * @param backgrounds must already hold every photo in [RideRenderData.photoPaths], preloaded at
     *   [width]x[height].
     */
    fun prepare(width: Int, height: Int, data: RideRenderData, backgrounds: BackgroundImageCache): PreparedRender =
        when (data.design) {
            RenderDesign.STATS -> StatsDesignRender(width, height, data, backgrounds)
            RenderDesign.PHOTO -> PhotoDesignRender(width, height, data, backgrounds)
            RenderDesign.MAP -> MapDesignRender(width, height, data, backgrounds)
        }
}

internal object RenderColors {
    val background = Color.parseColor("#FFF8F5")
    val card = Color.parseColor("#F6E4DB")
    val brand = Color.parseColor("#E8622B")
    val darkText = Color.parseColor("#221A15")
    val darkLabel = Color.parseColor("#53443B")
    val lightText = Color.WHITE
    val lightLabel = Color.parseColor("#EAEAEA")
    val start = Color.parseColor("#39662E")
    val pauseResume = Color.parseColor("#8A5A00")
    val end = Color.parseColor("#BA1A1A")
    val mapBackground = Color.parseColor("#0A0A0B")
    val mapRoute = Color.parseColor("#FF6B2C")
    val mapLabel = Color.parseColor("#1C1C1F")
}

/** Where a design puts the parts every design shares. */
internal class RenderGeometry(
    /** The area the route is fitted into. */
    val routeArea: RectF,
    /** The length that line widths, markers and label text are sized from. */
    val unit: Float,
    /** Stop labels stay inside this... */
    val labelBounds: RectF,
    /** ...and off these (the caption bar is added automatically). */
    val labelObstacles: List<RectF>,
    /** Captions are centered in this; the caption bar sits on its bottom edge. */
    val captionArea: RectF,
    /** Where a coordinate goes, if the route has to line up with a map rather than fill [routeArea]. */
    val project: ((RidePoint) -> PointF)? = null,
    /** Stop labels are light text on dark, instead of the other way round. */
    val darkLabels: Boolean = false
)

/** Everything the designs have in common: the route, stops, moving marker, photos and captions. */
abstract class PreparedRender internal constructor(
    protected val width: Int,
    protected val height: Int,
    protected val data: RideRenderData,
    private val backgrounds: BackgroundImageCache,
    private val geometry: RenderGeometry,
    onPhoto: Boolean
) {
    /**
     * @param dayIndex which day's segment this frame belongs to (see [VideoTimeline]) — a
     *   multi-day video's per-day photo/caption come from this, not from [progress] (which, in
     *   point-index space, has no width at all for a rest day).
     * @param daySegmentProgress 0..1 through that day's own segment — a travel day's reveal
     *   fraction, or a rest day's hold fraction — used to fade its photo/caption in smoothly
     *   rather than cutting to it.
     */
    abstract fun draw(canvas: Canvas, progress: Float, dayIndex: Int = 0, daySegmentProgress: Float = 1f)

    /** A pre-built, pre-colored chunk of the route line — [path] spans point indices
     * [startIndex]..[endIndex] inclusive and is reused every frame once fully revealed; only the
     * one chunk currently being drawn mid-reveal needs a fresh, shorter path each frame. */
    private class RouteSegment(val startIndex: Int, val endIndex: Int, val color: Int, val path: Path)

    /** [isEndpoint] marks a ride's START/END stop — its label gets first pick of placement spots. */
    private class StopEntry(
        val revealIndex: Float,
        val point: PointF,
        val color: Int,
        val label: String?,
        val isEndpoint: Boolean
    )

    private val unit = geometry.unit

    protected val allPoints: List<RidePoint> = data.allPoints
    protected val hasRoute: Boolean = allPoints.size >= 2

    private val project: ((RidePoint) -> PointF)? =
        if (hasRoute) geometry.project ?: RouteProjection.viewportFor(allPoints, geometry.routeArea)::project else null
    protected val projectedPoints: List<PointF> = project?.let { allPoints.map(it) } ?: emptyList()

    /** distancePrefixM[i] = cumulative distance from point 0 to point i — an O(1) lookup per
     * frame instead of re-walking every point (with a geodesic distance calc) each time. */
    private val distancePrefixM: DoubleArray = run {
        val prefix = DoubleArray(allPoints.size)
        val results = FloatArray(1)
        for (i in 1 until allPoints.size) {
            Location.distanceBetween(allPoints[i - 1].lat, allPoints[i - 1].lng, allPoints[i].lat, allPoints[i].lng, results)
            prefix[i] = prefix[i - 1] + results[0]
        }
        prefix
    }

    internal val coloring = if (data.design == RenderDesign.MAP && !data.speedColors) {
        RouteSpeedColors.solid(allPoints.size, RenderColors.mapRoute)
    } else {
        RouteSpeedColors.coloringFor(allPoints.map { it.speedMps })
    }

    /** Lazy, since a design may draw its route without [drawRoute]. */
    private val routeSegments: List<RouteSegment> by lazy {
        coloring.chunks.map { chunk ->
            RouteSegment(
                startIndex = chunk.start,
                endIndex = chunk.end,
                color = chunk.color,
                path = RouteProjection.smoothedPath(projectedPoints, chunk.start, chunk.end)
            )
        }
    }

    /** How far along the animated route (in GPS-point units) a given stop's marker/photo appears —
     * stops are recorded in chronological order, same as the GPS trail, so a stop's ordinal
     * position among all stops approximates its position along the route. */
    private fun stopRevealPointIndex(stopIndex: Int, totalStops: Int, totalPoints: Int): Float =
        (stopIndex.toFloat() / (totalStops - 1).coerceAtLeast(1)) * (totalPoints - 1)

    private val markerRadius = unit * 0.018f
    private val currentPositionRadius = unit * 0.024f
    private val stopEntries: List<StopEntry> = project?.let { project ->
        val stops = data.allStops
        stops.mapIndexedNotNull { index, stop ->
            val lat = stop.lat
            val lng = stop.lng
            if (lat == null || lng == null) return@mapIndexedNotNull null
            StopEntry(
                revealIndex = stopRevealPointIndex(index, stops.size, allPoints.size),
                point = project(RidePoint(lat, lng, null)),
                color = when (stop.action) {
                    RideEventAction.START -> RenderColors.start
                    RideEventAction.END -> RenderColors.end
                    RideEventAction.PAUSE, RideEventAction.RESUME -> RenderColors.pauseResume
                },
                label = stop.displayName,
                isEndpoint = stop.action == RideEventAction.START || stop.action == RideEventAction.END
            )
        }
    } ?: emptyList()

    /** (revealIndex, photo path) for stops with a background photo — single-day video crossfade. */
    private val imagedStops: List<Pair<Float, String>> = if (hasRoute && data.coverImagePath == null && !data.isMultiDay) {
        val stops = data.allStops
        stops.mapIndexedNotNull { index, stop ->
            stop.backgroundImagePath?.let { path -> stopRevealPointIndex(index, stops.size, allPoints.size) to path }
        }
    } else emptyList()

    // Final stat strings that don't change frame to frame (only distance/time run).
    protected val avgSpeedText: String = String.format(Locale.US, "%.1f km/h", data.avgSpeedKmh)
    protected val maxSpeedText: String = data.maxSpeedKmh?.let { String.format(Locale.US, "%.1f km/h", it) } ?: "–"

    // All Paint objects are built once and reused every frame; only color/alpha mutate.
    private val routePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = unit * 0.012f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val outlinePaint = Paint(routePaint).apply { strokeWidth = routePaint.strokeWidth * 1.5f }
    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val markerStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = unit * 0.006f
        color = Color.WHITE
    }
    private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = unit * 0.017f
    }
    private val currentPositionFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val currentPositionRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = unit * 0.009f
    }
    private val stopLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (geometry.darkLabels) RenderColors.lightText else RenderColors.darkText
        textSize = unit * 0.028f
        textAlign = Paint.Align.CENTER
    }
    private val stopLabelBackgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (geometry.darkLabels) RenderColors.mapLabel else RenderColors.background
        alpha = 235
    }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    // The "Instagram style" per-day caption, bottom-center over the route graphics.
    private val captionBaseTextSize = unit * 0.042f
    private val captionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = captionBaseTextSize
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }
    private val captionBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#99000000") }

    /** Dotted line tying a label that had to be pushed away from a crowded spot back to its marker. */
    private val leaderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = unit * 0.005f
        strokeCap = Paint.Cap.ROUND
        pathEffect = DashPathEffect(floatArrayOf(0.1f, strokeWidth * 2.6f), 0f)
        color = if (onPhoto) Color.WHITE else RenderColors.darkLabel
    }
    private val stopLabelPad = markerRadius * 0.5f

    /** Where the caption bar goes, if there are any captions. */
    private val captionBarArea: RectF? = geometry.captionArea.takeIf { data.hasCaptions }?.let {
        RectF(it.left, it.bottom - captionBaseTextSize * 2.3f, it.right, it.bottom)
    }

    /**
     * Each stop's label position, laid out once for the whole render (see [StopLabelLayout]) so
     * labels never collide and never move between video frames — parallel to [stopEntries].
     * Labels stay out of the areas the design reserves and, when day captions are on, the caption bar.
     * A place repeated at the same spot (a loop ride's start and end) gets just one label. Lazy,
     * since a design may not show stops at all.
     */
    private val labelPlacements: List<LabelPlacement?> by lazy {
        val sizes = stopEntries.map { entry ->
            entry.label?.let { name ->
                LabelSize(
                    width = stopLabelPaint.measureText(name) + stopLabelPad * 2f,
                    height = stopLabelPaint.descent() - stopLabelPaint.ascent() + stopLabelPad * 2f
                )
            }
        }
        val anchors = stopEntries.map { it.point }
        StopLabelLayout.layout(
            anchors = anchors,
            sizes = StopLabelLayout.withoutDuplicateLabels(anchors, stopEntries.map { it.label }, sizes, markerRadius),
            order = stopEntries.indices.sortedBy { if (stopEntries[it].isEndpoint) 0 else 1 },
            markerRadius = markerRadius,
            bounds = geometry.labelBounds,
            obstacles = geometry.labelObstacles + listOfNotNull(captionBarArea),
            routePoints = projectedPoints
        )
    }

    /** Everything that [drawStops] (or [drawEndpoints], if stops aren't shown) and [drawCaption] ever cover. */
    protected fun markerAndLabelAreas(): List<RectF> {
        if (!hasRoute) return emptyList()
        val markers = if (data.showStops) stopEntries.map { it.point } else listOf(projectedPoints.first(), projectedPoints.last())
        return markers.map { RectF(it.x - markerRadius, it.y - markerRadius, it.x + markerRadius, it.y + markerRadius) } +
            (if (data.showStops) labelPlacements.mapNotNull { it?.rect } else emptyList()) +
            listOfNotNull(captionBarArea)
    }

    /** How many route points are drawn at [progress]. */
    protected fun visibleCountAt(progress: Float): Int =
        min(allPoints.size, ceil(progress * allPoints.size).toInt().coerceAtLeast(2))

    /** The distance covered once [visibleCount] points are drawn; the ride's total if it has no route. */
    protected fun distanceText(visibleCount: Int): String {
        val meters = if (hasRoute) distancePrefixM[visibleCount - 1] else data.totalDistanceM
        return String.format(Locale.US, "%.2f km", meters / 1000.0)
    }

    /** The time on road once [visibleCount] points are drawn; the ride's total if it has no route. */
    protected fun durationText(visibleCount: Int): String {
        val fraction = if (hasRoute) visibleCount.toFloat() / allPoints.size else 1f
        val seconds = (data.totalDurationS * fraction).toLong()
        return String.format(Locale.US, "%02d:%02d hrs", seconds / 3600, (seconds % 3600) / 60)
    }

    /** How far into a day's own segment its photo/caption has faded in — full opacity once
     * [daySegmentProgress] passes [DAY_CROSSFADE_FRACTION], not the whole segment, so a short
     * rest-day hold still gets a visible fade rather than a fade slower than the hold itself. */
    protected fun dayFadeAlpha(daySegmentProgress: Float): Float =
        (daySegmentProgress / DAY_CROSSFADE_FRACTION).coerceIn(0f, 1f)

    /** The "Instagram style" bottom-center caption of day [dayIndex], layered above the route/photo
     * graphics — a dark bar behind bold white text, shrunk to fit if it's long, fading in at
     * [alpha] alongside its day's photo. */
    protected fun drawCaption(canvas: Canvas, dayIndex: Int, alpha: Float) {
        val caption = data.days.firstOrNull { it.dayIndex == dayIndex }?.caption
        if (caption.isNullOrBlank() || alpha <= 0f) return
        val area = geometry.captionArea
        val maxWidth = area.width() * 0.84f
        captionPaint.textSize = captionBaseTextSize
        while (captionPaint.measureText(caption) > maxWidth && captionPaint.textSize > captionBaseTextSize * 0.55f) {
            captionPaint.textSize -= 2f
        }
        val barHeight = captionPaint.textSize * 2.3f
        val barBottom = area.bottom
        captionBarPaint.alpha = (0x99 * alpha).toInt()
        canvas.drawRoundRect(
            area.left + area.width() * 0.06f,
            barBottom - barHeight,
            area.right - area.width() * 0.06f,
            barBottom,
            barHeight * 0.3f,
            barHeight * 0.3f,
            captionBarPaint
        )
        captionPaint.alpha = (255 * alpha).toInt()
        val textY = barBottom - barHeight / 2f - (captionPaint.ascent() + captionPaint.descent()) / 2f
        canvas.drawText(caption, area.centerX(), textY, captionPaint)
    }

    /** Draws every route chunk revealed so far — precomputed chunks are reused as-is; the one
     * chunk currently mid-reveal is redrawn each frame with just its visible prefix. With an
     * [outlineColor], the whole line gets a thin border, drawn first so it never cuts into a chunk. */
    protected fun drawRoute(canvas: Canvas, visibleCount: Int, outlineColor: Int? = null) {
        val lastRevealedIndex = visibleCount - 1
        val visible = routeSegments.mapNotNull { segment ->
            when {
                segment.endIndex <= lastRevealedIndex -> segment.color to segment.path
                segment.startIndex < lastRevealedIndex -> segment.color to
                    RouteProjection.smoothedPath(projectedPoints, segment.startIndex, lastRevealedIndex)
                else -> null
            }
        }
        if (outlineColor != null) {
            outlinePaint.color = outlineColor
            for ((_, path) in visible) canvas.drawPath(path, outlinePaint)
        }
        for ((color, path) in visible) {
            routePaint.color = color
            canvas.drawPath(path, routePaint)
        }
    }

    /** A bright "you are here" marker with a short fading comet trail at the current animation
     * playhead — so a leg of the route that retraces an earlier one (an out-and-back ride) still
     * visibly shows motion instead of the line just silently overlapping itself. Hidden once the
     * route finishes drawing (the end-of-video hold), where it would only duplicate the END stop
     * marker already at that same point. */
    protected fun drawCurrentPosition(canvas: Canvas, visibleCount: Int) {
        if (visibleCount < 2 || visibleCount >= allPoints.size) return
        val headIndex = visibleCount - 1
        val headColor = coloring.colorAt(headIndex)
        val head = projectedPoints[headIndex]

        val trailStart = (headIndex - TRAIL_POINT_COUNT).coerceAtLeast(0)
        val tail = projectedPoints[trailStart]
        trailPaint.shader = LinearGradient(
            tail.x, tail.y, head.x, head.y,
            Color.TRANSPARENT, headColor,
            Shader.TileMode.CLAMP
        )
        canvas.drawPath(RouteProjection.smoothedPath(projectedPoints, trailStart, headIndex), trailPaint)
        trailPaint.shader = null

        currentPositionRingPaint.color = headColor
        canvas.drawCircle(head.x, head.y, currentPositionRadius, currentPositionFillPaint)
        canvas.drawCircle(head.x, head.y, currentPositionRadius, currentPositionRingPaint)
    }

    private fun drawMarker(canvas: Canvas, point: PointF, color: Int) {
        markerPaint.color = color
        canvas.drawCircle(point.x, point.y, markerRadius, markerPaint)
        canvas.drawCircle(point.x, point.y, markerRadius, markerStrokePaint)
    }

    /** Plain start/end dots, for when stops aren't shown. The end dot appears once it's reached. */
    protected fun drawEndpoints(canvas: Canvas, visibleCount: Int) {
        drawMarker(canvas, projectedPoints.first(), RenderColors.start)
        if (visibleCount >= allPoints.size) drawMarker(canvas, projectedPoints.last(), RenderColors.end)
    }

    /** Leader lines first, then markers, then labels — so a label is never covered by a later
     * marker or another label's leader line. */
    protected fun drawStops(canvas: Canvas, visibleCount: Int) {
        val visible = stopEntries.indices.filter { stopEntries[it].revealIndex <= visibleCount - 1 }
        for (i in visible) {
            val placement = labelPlacements[i]?.takeIf { it.needsLeader } ?: continue
            val anchor = stopEntries[i].point
            val end = StopLabelLayout.leaderEnd(anchor, placement.rect)
            val length = hypot(end.x - anchor.x, end.y - anchor.y)
            if (length <= markerRadius) continue
            val startX = anchor.x + (end.x - anchor.x) / length * markerRadius
            val startY = anchor.y + (end.y - anchor.y) / length * markerRadius
            canvas.drawLine(startX, startY, end.x, end.y, leaderPaint)
        }
        for (i in visible) drawMarker(canvas, stopEntries[i].point, stopEntries[i].color)
        for (i in visible) {
            val name = stopEntries[i].label ?: continue
            val rect = labelPlacements[i]?.rect ?: continue
            canvas.drawRoundRect(rect, stopLabelPad, stopLabelPad, stopLabelBackgroundPaint)
            canvas.drawText(name, rect.centerX(), rect.top + stopLabelPad - stopLabelPaint.ascent(), stopLabelPaint)
        }
    }

    /**
     * Draws the active background photo: the single [RideRenderData.coverImagePath] for a static
     * image; for a single-day video, a crossfade between each stop's photo as the route animates
     * past it; for a multi-day video, a crossfade between each day's photo (travel or rest alike)
     * as its segment begins — see [drawMultiDayPhoto].
     *
     * @param scrim drawn over the photo to darken it, if the design needs that for legibility.
     * @param startWithFirstPhoto shows the first photo from the very first frame, rather than
     *   leaving the background black until the route reaches it.
     */
    protected fun drawPhotoBackground(
        canvas: Canvas,
        progress: Float,
        dayIndex: Int,
        daySegmentProgress: Float,
        scrim: Paint?,
        startWithFirstPhoto: Boolean
    ) {
        val coverPath = data.coverImagePath
        val hasPhoto = when {
            coverPath != null -> {
                drawPhoto(canvas, coverPath, 1f)
                true
            }
            data.isMultiDay -> drawMultiDayPhoto(canvas, dayIndex, daySegmentProgress, startWithFirstPhoto)
            else -> drawStopPhotos(canvas, progress, startWithFirstPhoto)
        }
        if (hasPhoto && scrim != null) canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), scrim)
    }

    private fun drawPhoto(canvas: Canvas, path: String, alpha: Float) {
        val bitmap = backgrounds.get(path) ?: return
        bitmapPaint.alpha = (alpha * 255).toInt()
        canvas.drawBitmap(bitmap, 0f, 0f, bitmapPaint)
    }

    private fun drawStopPhotos(canvas: Canvas, progress: Float, startWithFirstPhoto: Boolean): Boolean {
        if (imagedStops.isEmpty()) return false
        val totalPoints = allPoints.size
        val playhead = progress * (totalPoints - 1).coerceAtLeast(1)
        val crossfadeWindow = (totalPoints * 0.08f).coerceAtLeast(3f)
        val prev = imagedStops.lastOrNull { it.first <= playhead }
            ?: imagedStops.first().takeIf { startWithFirstPhoto }
        val next = imagedStops.firstOrNull { it.first > playhead && it !== prev }

        if (prev != null) drawPhoto(canvas, prev.second, 1f)
        if (next != null) {
            val fadeSpan = if (prev != null) (next.first - prev.first) else crossfadeWindow
            val fadeStart = next.first - min(crossfadeWindow, fadeSpan)
            val alpha = ((playhead - fadeStart) / (next.first - fadeStart).coerceAtLeast(1f)).coerceIn(0f, 1f)
            if (alpha > 0f) drawPhoto(canvas, next.second, alpha)
        }
        return true
    }

    /** Every day (travel or rest) is a segment with its own photo and its own 0..1
     * [daySegmentProgress] — the previous day-with-a-photo stays at full opacity underneath
     * while the current day's photo fades in over [DAY_CROSSFADE_FRACTION] of its segment, so a
     * rest day gets exactly the same smooth transition a travel day does, instead of the hard
     * cut a point-index-based crossfade gives it (it has no points, so no width in that space). */
    private fun drawMultiDayPhoto(
        canvas: Canvas,
        dayIndex: Int,
        daySegmentProgress: Float,
        startWithFirstPhoto: Boolean
    ): Boolean {
        val currentPhoto = data.days.firstOrNull { it.dayIndex == dayIndex }?.backgroundImagePath
        val previousPhoto = data.days
            .filter { it.dayIndex < dayIndex && it.backgroundImagePath != null }
            .maxByOrNull { it.dayIndex }
            ?.backgroundImagePath
            ?: if (startWithFirstPhoto) data.days.firstNotNullOfOrNull { it.backgroundImagePath } else null
        if (currentPhoto == null && previousPhoto == null) return false

        if (previousPhoto != null) drawPhoto(canvas, previousPhoto, 1f)
        val fadeAlpha = dayFadeAlpha(daySegmentProgress)
        if (currentPhoto != null && fadeAlpha > 0f) drawPhoto(canvas, currentPhoto, fadeAlpha)
        return true
    }

    private companion object {
        /** How many trailing points get the bright "current position" comet trail. */
        const val TRAIL_POINT_COUNT = 14

        /** A multi-day day's photo/caption reaches full opacity this far into its own segment's
         * [RenderFrame.daySegmentProgress] — short enough that even a 3s rest-day hold gets a visible
         * fade rather than one slower than the hold itself. */
        const val DAY_CROSSFADE_FRACTION = 0.15f
    }
}
