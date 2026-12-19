package com.ayushkataria.bikeryde.media

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface

/**
 * [RenderDesign.PHOTO]: the photo at full brightness, with a compact stats grid and route drawn
 * straight onto it, wherever [RideRenderData.placement] says they get in the way the least.
 */
internal class PhotoDesignRender private constructor(
    width: Int,
    height: Int,
    data: RideRenderData,
    backgrounds: BackgroundImageCache,
    placement: OverlayPlacement,
    private val usesPhoto: Boolean
) : PreparedRender(width, height, data, backgrounds, geometry(width, height, placement), usesPhoto) {

    constructor(width: Int, height: Int, data: RideRenderData, backgrounds: BackgroundImageCache) : this(
        width, height, data, backgrounds,
        requireNotNull(data.placement) { "Resolve the placement before preparing a PHOTO render" },
        // A photo that couldn't be decoded must not leave white text on the plain background.
        data.photoPaths.any { backgrounds.get(it) != null }
    )

    private val statsRect = placement.stats.toRect(width, height)
    private val routeRect = placement.route.toRect(width, height)

    private val darkText = !usesPhoto || placement.darkText
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (darkText) RenderColors.darkLabel else RenderColors.lightLabel
        textSize = statsRect.height() * 0.125f
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        letterSpacing = 0.1f
        addShadow(this)
    }
    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (darkText) RenderColors.darkText else RenderColors.lightText
        textSize = statsRect.height() * 0.26f
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
        // Sized once for the final (longest) values, so the text doesn't shrink as a video plays.
        val widest = listOf(distanceText(allPoints.size), durationText(allPoints.size), avgSpeedText, maxSpeedText)
            .maxOf { measureText(it) }
        val available = statsRect.width() * 0.47f
        if (widest > available) textSize *= available / widest
        addShadow(this)
    }

    private fun addShadow(paint: Paint) {
        if (!usesPhoto) return
        val shadow = if (darkText) Color.argb(150, 255, 255, 255) else Color.argb(170, 0, 0, 0)
        paint.setShadowLayer(paint.textSize * 0.16f, 0f, paint.textSize * 0.04f, shadow)
    }

    private val leftX = statsRect.left + statsRect.width() * 0.25f
    private val rightX = statsRect.left + statsRect.width() * 0.75f
    private val topLabelY = statsRect.top + statsRect.height() * 0.13f
    private val topValueY = statsRect.top + statsRect.height() * 0.39f
    private val bottomLabelY = statsRect.top + statsRect.height() * 0.70f
    private val bottomValueY = statsRect.top + statsRect.height() * 0.96f

    /** The text that never changes, drawn once: blurring its shadows again on every frame of a
     * video would be slow on the encoder's software canvas. */
    private val fixedTextPadding = (statsRect.height() * 0.2f).toInt()
    private val fixedText: Bitmap = Bitmap.createBitmap(
        statsRect.width().toInt() + fixedTextPadding * 2,
        statsRect.height().toInt() + fixedTextPadding * 2,
        Bitmap.Config.ARGB_8888
    ).also { bitmap ->
        val canvas = Canvas(bitmap)
        canvas.translate(fixedTextPadding - statsRect.left, fixedTextPadding - statsRect.top)
        canvas.drawText("DISTANCE", leftX, topLabelY, labelPaint)
        canvas.drawText("TIME ON ROAD", rightX, topLabelY, labelPaint)
        canvas.drawText("AVG SPEED", leftX, bottomLabelY, labelPaint)
        canvas.drawText(avgSpeedText, leftX, bottomValueY, valuePaint)
        canvas.drawText("MAX SPEED", rightX, bottomLabelY, labelPaint)
        canvas.drawText(maxSpeedText, rightX, bottomValueY, valuePaint)
    }
    private val fixedTextPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    override fun draw(canvas: Canvas, progress: Float, dayIndex: Int, daySegmentProgress: Float) {
        canvas.drawColor(RenderColors.background)
        if (usesPhoto) {
            drawPhotoBackground(canvas, progress, dayIndex, daySegmentProgress, scrim = null, startWithFirstPhoto = true)
        }
        if (!hasRoute) {
            canvas.drawText("No route data", routeRect.centerX(), routeRect.centerY(), labelPaint)
            drawStats(canvas, visibleCount = 0)
            return
        }

        val visibleCount = visibleCountAt(progress)
        drawRoute(canvas, visibleCount, outlineColor = OUTLINE_COLOR)
        if (data.showStops) drawStops(canvas, visibleCount) else drawEndpoints(canvas, visibleCount)
        drawCurrentPosition(canvas, visibleCount)
        drawCaption(canvas, dayIndex, dayFadeAlpha(daySegmentProgress))
        drawStats(canvas, visibleCount)
    }

    private fun drawStats(canvas: Canvas, visibleCount: Int) {
        canvas.drawBitmap(
            fixedText,
            statsRect.left - fixedTextPadding,
            statsRect.top - fixedTextPadding,
            fixedTextPaint
        )
        canvas.drawText(distanceText(visibleCount), leftX, topValueY, valuePaint)
        canvas.drawText(durationText(visibleCount), rightX, topValueY, valuePaint)
    }

    private companion object {
        val OUTLINE_COLOR = Color.parseColor("#2B2F33")

        fun FractionRect.toRect(width: Int, height: Int) =
            RectF(left * width, top * height, right * width, bottom * height)

        fun geometry(width: Int, height: Int, placement: OverlayPlacement): RenderGeometry {
            val margin = width * 0.06f
            return RenderGeometry(
                routeArea = placement.route.toRect(width, height),
                unit = width - margin * 2f,
                labelBounds = RectF(margin * 0.5f, margin, width - margin * 0.5f, height - margin),
                labelObstacles = listOf(placement.stats.toRect(width, height)),
                captionArea = RectF(margin, 0f, width - margin, height * 0.9f)
            )
        }
    }
}
