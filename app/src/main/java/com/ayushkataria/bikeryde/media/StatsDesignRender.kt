package com.ayushkataria.bikeryde.media

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface

/** [RenderDesign.STATS]: the route and stats fill the frame, over a darkened photo or a plain card. */
internal class StatsDesignRender private constructor(
    width: Int,
    height: Int,
    data: RideRenderData,
    backgrounds: BackgroundImageCache,
    private val routeBounds: RectF,
    private val usesPhoto: Boolean
) : PreparedRender(width, height, data, backgrounds, geometry(width, height, routeBounds), usesPhoto) {

    constructor(width: Int, height: Int, data: RideRenderData, backgrounds: BackgroundImageCache) :
        this(width, height, data, backgrounds, routeBounds(width, height), data.photoPaths.isNotEmpty())

    private val textColor = if (usesPhoto) RenderColors.lightText else RenderColors.darkText
    private val labelColor = if (usesPhoto) RenderColors.lightLabel else RenderColors.darkLabel

    private val margin = width * MARGIN
    private val headerBottom = height * HEADER_BOTTOM
    private val footerTop = height * FOOTER_TOP

    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = textColor
        textSize = width * 0.052f
        typeface = Typeface.DEFAULT_BOLD
    }
    private val wordmarkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = RenderColors.brand
        textSize = width * 0.032f
        textAlign = Paint.Align.RIGHT
        typeface = Typeface.DEFAULT_BOLD
    }
    private val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = RenderColors.card }
    private val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = labelColor
        textSize = routeBounds.width() * 0.045f
        textAlign = Paint.Align.CENTER
    }
    private val statsLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = labelColor
        textSize = width * 0.03f
    }
    private val statsValuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = textColor
        textSize = width * 0.052f
        typeface = Typeface.DEFAULT_BOLD
    }
    private val scrimPaint = Paint().apply { color = Color.parseColor("#73000000") }

    override fun draw(canvas: Canvas, progress: Float, dayIndex: Int, daySegmentProgress: Float) {
        canvas.drawColor(if (usesPhoto) Color.BLACK else RenderColors.background)
        if (usesPhoto) {
            drawPhotoBackground(canvas, progress, dayIndex, daySegmentProgress, scrimPaint, startWithFirstPhoto = false)
        }

        canvas.drawText(data.title, margin, headerBottom * 0.65f, titlePaint)
        canvas.drawText("BikeRyde", width - margin, headerBottom * 0.65f, wordmarkPaint)

        // A background photo is the whole point of adding one — don't cover most of it with an
        // opaque card. The route/markers/labels draw with enough contrast (scrim + white text +
        // label pills) to read directly over the photo instead.
        if (!usesPhoto) {
            canvas.drawRoundRect(routeBounds, routeBounds.width() * 0.04f, routeBounds.width() * 0.04f, cardPaint)
        }

        if (!hasRoute) {
            canvas.drawText("No route data", routeBounds.centerX(), routeBounds.centerY(), emptyPaint)
            drawStats(canvas, visibleCount = 0)
            return
        }

        val visibleCount = visibleCountAt(progress)
        drawRoute(canvas, visibleCount)
        drawStops(canvas, visibleCount)
        drawCurrentPosition(canvas, visibleCount)
        drawCaption(canvas, dayIndex, dayFadeAlpha(daySegmentProgress))
        drawStats(canvas, visibleCount)
    }

    private fun drawStats(canvas: Canvas, visibleCount: Int) {
        val columnWidth = (width - margin * 2f) / 2f
        val col1 = margin
        val col2 = col1 + columnWidth

        // The stats block is vertically centered within the footer band (with room to breathe
        // on both sides), rather than packed against its top with the bottom row crowding the edge.
        val footerHeight = height - footerTop
        val topRowLabelY = footerTop + footerHeight * 0.22f
        val topRowValueY = footerTop + footerHeight * 0.38f
        val bottomRowLabelY = footerTop + footerHeight * 0.64f
        val bottomRowValueY = footerTop + footerHeight * 0.80f

        canvas.drawText("DISTANCE", col1, topRowLabelY, statsLabelPaint)
        canvas.drawText(distanceText(visibleCount), col1, topRowValueY, statsValuePaint)

        canvas.drawText("TIME ON ROAD", col2, topRowLabelY, statsLabelPaint)
        canvas.drawText(durationText(visibleCount), col2, topRowValueY, statsValuePaint)

        canvas.drawText("AVG SPEED", col1, bottomRowLabelY, statsLabelPaint)
        canvas.drawText(avgSpeedText, col1, bottomRowValueY, statsValuePaint)

        canvas.drawText("MAX SPEED", col2, bottomRowLabelY, statsLabelPaint)
        canvas.drawText(maxSpeedText, col2, bottomRowValueY, statsValuePaint)
    }

    private companion object {
        const val MARGIN = 0.06f
        const val HEADER_BOTTOM = 0.1f
        const val FOOTER_TOP = 0.78f

        fun routeBounds(width: Int, height: Int): RectF {
            val margin = width * MARGIN
            return RectF(
                margin,
                height * HEADER_BOTTOM + margin * 0.5f,
                width - margin,
                height * FOOTER_TOP - margin * 0.5f
            )
        }

        fun geometry(width: Int, height: Int, bounds: RectF): RenderGeometry {
            val margin = width * MARGIN
            return RenderGeometry(
                routeArea = RectF(bounds).apply { inset(bounds.width() * 0.08f, bounds.height() * 0.08f) },
                unit = bounds.width(),
                labelBounds = RectF(margin * 0.5f, height * HEADER_BOTTOM, width - margin * 0.5f, height * FOOTER_TOP),
                labelObstacles = emptyList(),
                captionArea = RectF(bounds).apply { bottom -= bounds.height() * 0.05f }
            )
        }
    }
}
