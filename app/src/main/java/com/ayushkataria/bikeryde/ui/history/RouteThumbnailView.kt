package com.ayushkataria.bikeryde.ui.history

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.ayushkataria.bikeryde.R
import com.ayushkataria.bikeryde.ride.RidePoint
import com.ayushkataria.bikeryde.ride.RouteProjection
import com.google.android.material.color.MaterialColors

/** The shape of a ride's route in a small square, on a card of the ride history. */
class RouteThumbnailView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = MaterialColors.getColor(this@RouteThumbnailView, com.google.android.material.R.attr.colorPrimary)
    }
    private var path: Path? = null

    /** Leaves the square empty if there are no points. */
    var points: List<RidePoint> = emptyList()
        set(value) {
            field = value
            updatePath()
        }

    init {
        setBackgroundResource(R.drawable.bg_route_thumbnail)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updatePath()
    }

    private fun updatePath() {
        path = if (points.isEmpty() || width == 0) null else {
            val padding = 11 * density
            val bounds = RectF(padding, padding, width - padding, height - padding)
            RouteProjection.smoothedPath(RouteProjection.project(points, bounds))
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        path?.let { canvas.drawPath(it, linePaint) }
    }
}
