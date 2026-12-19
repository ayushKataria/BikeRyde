package com.ayushkataria.bikeryde.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Copies a picked background photo into app-scoped storage and returns its absolute path. A
 * picker's `content://` Uri permission grant can expire before a video actually renders (it runs
 * later, in the background, via WorkManager), so the customize screen copies the bytes in
 * immediately rather than holding onto the Uri.
 */
object RenderImageStorage {

    suspend fun copyToAppStorage(context: Context, uri: Uri): String = withContext(Dispatchers.IO) {
        val dir = File(context.filesDir, "render_backgrounds").apply { mkdirs() }
        val file = File(dir, "bg_${System.currentTimeMillis()}_${(0..9999).random()}.jpg")
        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                file.outputStream().use { output -> input.copyTo(output) }
            } ?: error("Unable to read picked image")
        } catch (t: Throwable) {
            // A failed or cancelled copy would otherwise leave a partial file behind in app storage.
            file.delete()
            throw t
        }
        file.absolutePath
    }

    /** Decodes [path] downsampled to roughly fit [reqWidth]x[reqHeight], to avoid full-resolution
     * camera photos blowing up memory when several are held for a video's crossfade. The photo's
     * EXIF orientation is applied — [BitmapFactory] ignores it, which would leave many portrait
     * phone photos lying on their side. */
    suspend fun decodeSampledBitmap(path: String, reqWidth: Int, reqHeight: Int): Bitmap? =
        withContext(Dispatchers.IO) {
            val boundsOptions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, boundsOptions)
            val orientation = exifOrientation(path)
            val isSideways = orientation >= ExifInterface.ORIENTATION_TRANSPOSE
            val options = BitmapFactory.Options().apply {
                inSampleSize = calculateInSampleSize(
                    rawWidth = if (isSideways) boundsOptions.outHeight else boundsOptions.outWidth,
                    rawHeight = if (isSideways) boundsOptions.outWidth else boundsOptions.outHeight,
                    reqWidth = reqWidth,
                    reqHeight = reqHeight
                )
            }
            BitmapFactory.decodeFile(path, options)?.let { upright(it, orientation) }
        }

    private fun exifOrientation(path: String): Int = runCatching {
        ExifInterface(path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

    private fun upright(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.setScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.setRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.setRotate(-90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(270f)
            else -> return bitmap
        }
        val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        if (rotated !== bitmap) bitmap.recycle()
        return rotated
    }

    private fun calculateInSampleSize(rawWidth: Int, rawHeight: Int, reqWidth: Int, reqHeight: Int): Int {
        var inSampleSize = 1
        if (rawHeight > reqHeight || rawWidth > reqWidth) {
            var halfHeight = rawHeight / 2
            var halfWidth = rawWidth / 2
            while (halfHeight / inSampleSize >= reqHeight && halfWidth / inSampleSize >= reqWidth) {
                inSampleSize *= 2
            }
        }
        return inSampleSize
    }
}
