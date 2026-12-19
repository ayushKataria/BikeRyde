package com.ayushkataria.bikeryde.media

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.Typeface
import android.view.Surface
import com.ayushkataria.bikeryde.ride.RideEventAction
import kotlin.math.hypot

/**
 * The 3D version of [RenderDesign.MAP] for videos: [FlyoverGl]'s view of the route, with the same
 * title and stats as [MapDesignRender] and a pin at every stop. Draws onto [surface], or into memory
 * for [readFrame] without one. Must be created, used and closed on one and the same thread.
 */
internal class FlyoverRender(
    scene: FlyoverScene,
    private val data: RideRenderData,
    private val width: Int,
    private val height: Int,
    surface: Surface?
) : AutoCloseable {
    private val path = FlyoverPath(data, scene.area, scene.heights::at)
    private val text = MapDesignRender(width, height, data, BackgroundImageCache())
    private val egl = EglTarget(surface, width, height)
    private val gl: FlyoverGl
    private val fixedTexture: Int

    /** The parts that change from frame to frame: pins, the rider and the numbers. */
    private val overlay = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    private val overlayCanvas = Canvas(overlay)
    private val overlayTexture: Int

    private val pins: List<FlyoverPath.Stop> = path.stops.let { stops ->
        if (data.showStops) stops else listOfNotNull(stops.firstOrNull(), stops.lastOrNull()).distinct()
    }

    /** How far each pin's label is raised to keep it off the others, in label heights. */
    private val raised = FloatArray(pins.size)
    private var isFirstFrame = true

    private val shapePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = width * 0.03f
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }
    private val labelHeight = labelPaint.textSize * 1.6f

    init {
        try {
            gl = FlyoverGl(scene, path, text.routeColors(), width, height)
            val fixed = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            text.drawFixedParts(Canvas(fixed))
            fixedTexture = gl.overlayTexture(fixed)
            fixed.recycle()
            overlayTexture = gl.overlayTexture(overlay)
        } catch (e: Throwable) {
            egl.release()
            throw e
        }
    }

    /** See [FlyoverPath.frames]. */
    fun frames(fps: Int, rideSeconds: Int): List<FlyoverFrame> = path.frames(fps, rideSeconds)

    fun draw(frame: FlyoverFrame) {
        val camera = FlyoverCamera(frame, width / height.toDouble())
        gl.draw(frame, camera)
        overlayCanvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        drawPinsAndRider(frame, camera)
        text.drawDayCaption(overlayCanvas, frame.dayIndex, frame.daySegmentProgress)
        text.drawNumbers(overlayCanvas, path.pointIndexAt(frame.position) + 1)
        gl.updateOverlay(overlayTexture, overlay)
        gl.drawOverlay(fixedTexture)
        gl.drawOverlay(overlayTexture)
        isFirstFrame = false
    }

    fun submit(timeNs: Long) = egl.submit(timeNs)

    fun readFrame(): Bitmap = gl.read()

    override fun close() = egl.release()

    private class Pin(val index: Int, val x: Float, val y: Float, val distance: Double, val shown: Float)

    private fun project(camera: FlyoverCamera, position: Double): DoubleArray? {
        return camera.project(
            FlyoverPath.at(path.xs, position), FlyoverPath.at(path.ys, position), FlyoverPath.at(path.zs, position)
        )
    }

    private fun drawPinsAndRider(frame: FlyoverFrame, camera: FlyoverCamera) {
        val visible = pins.mapIndexedNotNull { i, stop ->
            // Fades in as the rider gets there.
            val shown = if (stop.position <= 0) 1f else ((frame.position - stop.position) / 40 + 1).toFloat().coerceIn(0f, 1f)
            val at = project(camera, stop.position)
            // A day often starts where the one before it ended.
            if (stop.dayIndex > frame.dayIndex || shown <= 0f || at == null) return@mapIndexedNotNull null
            val x = (at[0] * width).toFloat()
            val y = (at[1] * height).toFloat()
            val inView = x in -width * 0.1f..width * 1.1f && y in 0f..height * LOWEST
            if (inView) Pin(i, x, y, at[2], shown) else null
        }

        val taken = mutableListOf<RectF>()
        val named = mutableListOf<Pin>()
        // From the last stop back: it matters most, and the older ones move out of its way.
        for (pin in visible.asReversed()) {
            val label = pins[pin.index].label?.takeIf { data.showStops && it.isNotBlank() } ?: continue
            // A place visited twice, like the start and end of a loop, needs only one label.
            if (named.any { pins[it.index].label == label && hypot(it.x - pin.x, it.y - pin.y) < labelHeight }) continue
            named += pin
            val level = (0..MAX_LEVEL).firstOrNull { level ->
                val rect = labelRect(pin, label, level.toFloat())
                taken.none { RectF.intersects(it, rect) }
            } ?: MAX_LEVEL
            taken += labelRect(pin, label, level.toFloat())
            raised[pin.index] += (level - raised[pin.index]) * if (isFirstFrame) 1f else 0.12f
        }

        val farToNear = visible.sortedByDescending { it.distance }
        for (pin in farToNear) {
            val alpha = (255 * pin.shown).toInt()
            shapePaint.color = Color.WHITE
            if (pin in named) {
                shapePaint.alpha = alpha * 4 / 5
                val half = width * 0.0013f
                val top = labelRect(pin, pins[pin.index].label.orEmpty(), raised[pin.index]).bottom
                overlayCanvas.drawRect(pin.x - half, top, pin.x + half, pin.y, shapePaint)
            }
            shapePaint.alpha = alpha
            overlayCanvas.drawCircle(pin.x, pin.y, width * 0.013f, shapePaint)
            shapePaint.color = when (pins[pin.index].action) {
                RideEventAction.START -> RenderColors.start
                RideEventAction.END -> RenderColors.end
                RideEventAction.PAUSE, RideEventAction.RESUME -> RenderColors.pauseResume
            }
            shapePaint.alpha = alpha
            overlayCanvas.drawCircle(pin.x, pin.y, width * 0.0095f, shapePaint)
        }
        drawRider(frame, camera)
        for (pin in farToNear.filter { it in named }) {
            val alpha = (255 * pin.shown).toInt()
            val label = pins[pin.index].label.orEmpty()
            val rect = labelRect(pin, label, raised[pin.index])
            shapePaint.color = RenderColors.mapLabel
            shapePaint.alpha = alpha * 235 / 255
            overlayCanvas.drawRoundRect(rect, labelHeight * 0.25f, labelHeight * 0.25f, shapePaint)
            labelPaint.alpha = alpha
            val baseline = rect.centerY() - (labelPaint.ascent() + labelPaint.descent()) / 2
            overlayCanvas.drawText(label, rect.centerX(), baseline, labelPaint)
        }
    }

    private fun labelRect(pin: Pin, label: String, level: Float): RectF {
        val half = labelPaint.measureText(label) / 2 + labelHeight * 0.35f
        val edge = width * 0.02f
        val x = if (half + edge > width / 2f) width / 2f else pin.x.coerceIn(half + edge, width - half - edge)
        val bottom = (pin.y - width * 0.07f * pin.shown - level * labelHeight * 1.1f)
            // Never up into the title.
            .coerceAtLeast(height * 0.07f + labelHeight)
        return RectF(x - half, bottom - labelHeight, x + half, bottom)
    }

    private fun drawRider(frame: FlyoverFrame, camera: FlyoverCamera) {
        if (frame.position >= FlyoverPath.SAMPLES - 1.5) return
        val at = project(camera, frame.position) ?: return
        val x = (at[0] * width).toFloat()
        val y = (at[1] * height).toFloat()
        if (y > height * LOWEST) return
        shapePaint.color = text.routeColorAt(path.pointIndexAt(frame.position))
        overlayCanvas.drawCircle(x, y, width * 0.0195f, shapePaint)
        shapePaint.color = Color.WHITE
        overlayCanvas.drawCircle(x, y, width * 0.013f, shapePaint)
    }

    private companion object {
        const val MAX_LEVEL = 6

        /** Where the stats begin, as a share of the frame's height. */
        const val LOWEST = 0.7f
    }
}
