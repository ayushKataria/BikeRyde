package com.ayushkataria.bikeryde.media

import android.graphics.Bitmap
import kotlin.math.abs

/** How much of each pixel the photo's subject covers (0..1), row by row, at any resolution. */
internal class SubjectMask(val width: Int, val height: Int, val coverage: FloatArray)

/** Turns a photo, already cropped to the frame, into the [PhotoGrid] that [OverlayPlacer] searches. */
internal object PhotoAnalyzer {

    private const val COLS = 27
    private const val ROWS = 48
    private const val PIXELS_PER_CELL = 4

    /** Average brightness change between neighbouring pixels at which a cell counts as fully busy. */
    private const val BUSY_GRADIENT = 0.16f

    fun analyze(photo: Bitmap, subject: SubjectMask?): PhotoGrid {
        val width = COLS * PIXELS_PER_CELL
        val height = ROWS * PIXELS_PER_CELL
        val small = shrink(photo, width, height)
        val pixels = IntArray(width * height)
        small.getPixels(pixels, 0, width, 0, 0, width, height)
        if (small !== photo) small.recycle()

        val luma = FloatArray(pixels.size) {
            val p = pixels[it]
            (0.299f * (p shr 16 and 0xFF) + 0.587f * (p shr 8 and 0xFF) + 0.114f * (p and 0xFF)) / 255f
        }
        val detail = FloatArray(COLS * ROWS)
        val brightness = FloatArray(COLS * ROWS)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val i = y * width + x
                val cell = (y / PIXELS_PER_CELL) * COLS + x / PIXELS_PER_CELL
                val right = if (x + 1 < width) abs(luma[i + 1] - luma[i]) else 0f
                val below = if (y + 1 < height) abs(luma[i + width] - luma[i]) else 0f
                detail[cell] += right + below
                brightness[cell] += luma[i]
            }
        }
        val pixelsInCell = PIXELS_PER_CELL * PIXELS_PER_CELL
        for (cell in detail.indices) {
            detail[cell] = (detail[cell] / pixelsInCell / BUSY_GRADIENT).coerceAtMost(1f)
            brightness[cell] /= pixelsInCell
        }
        return PhotoGrid(COLS, ROWS, detail, brightness, subject?.let(::subjectCells) ?: FloatArray(COLS * ROWS))
    }

    /** Halves step by step: one big jump would skip most pixels and turn fine texture into noise. */
    private fun shrink(photo: Bitmap, width: Int, height: Int): Bitmap {
        var current = photo
        while (current.width >= width * 4 && current.height >= height * 4) {
            val next = Bitmap.createScaledBitmap(current, current.width / 2, current.height / 2, true)
            if (current !== photo) current.recycle()
            current = next
        }
        val result = Bitmap.createScaledBitmap(current, width, height, true)
        if (current !== photo && current !== result) current.recycle()
        return result
    }

    private fun subjectCells(mask: SubjectMask): FloatArray {
        val sums = FloatArray(COLS * ROWS)
        val counts = IntArray(COLS * ROWS)
        for (y in 0 until mask.height) {
            val row = y * ROWS / mask.height
            for (x in 0 until mask.width) {
                val cell = row * COLS + x * COLS / mask.width
                sums[cell] += mask.coverage[y * mask.width + x]
                counts[cell]++
            }
        }
        return FloatArray(sums.size) { if (counts[it] == 0) 0f else sums[it] / counts[it] }
    }
}
