package com.ayushkataria.bikeryde.media

import android.content.Context
import android.graphics.Bitmap
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.Feature
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.common.api.OptionalModuleApi
import com.google.android.gms.common.moduleinstall.InstallStatusListener
import com.google.android.gms.common.moduleinstall.ModuleInstall
import com.google.android.gms.common.moduleinstall.ModuleInstallRequest
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentation
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Optional: finds a photo's subject (the bike, the rider) with ML Kit, entirely on-device. The
 * model isn't part of the app; Google Play services downloads it, and only once the rider turns the
 * setting on and agrees ([install]). Merely *creating* an ML Kit segmenter without the model makes
 * Play services fetch it silently, so only [detect] ever creates one, after checking [isInstalled].
 */
object SubjectDetector {

    private const val TIMEOUT_MS = 10_000L

    /** Names the model to Play services' install API without creating a segmenter (see above). */
    private val modelModule = OptionalModuleApi { arrayOf(Feature("mlkit.segmentation.subject", 1L)) }

    /** [ConnectionResult.SUCCESS], or the reason Google Play services can't be used right now. */
    fun playServicesStatus(context: Context): Int =
        GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context)

    suspend fun isInstalled(context: Context): Boolean {
        if (playServicesStatus(context) != ConnectionResult.SUCCESS) return false
        return try {
            withTimeoutOrNull(TIMEOUT_MS) {
                ModuleInstall.getClient(context).areModulesAvailable(modelModule).await().areModulesAvailable()
            } ?: false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Asks Play services to download the model. Returns true if it was already there; otherwise
     * progress and the outcome arrive through [listener], which must be unregistered afterwards.
     */
    suspend fun install(context: Context, listener: InstallStatusListener): Boolean {
        val request = ModuleInstallRequest.newBuilder().addApi(modelModule).setListener(listener).build()
        return ModuleInstall.getClient(context).installModules(request).await().areModulesAlreadyInstalled()
    }

    fun stopListening(context: Context, listener: InstallStatusListener) {
        ModuleInstall.getClient(context).unregisterListener(listener)
    }

    /** The subject's mask, or null if the model isn't installed, finds nothing, or fails in any way. */
    internal suspend fun detect(context: Context, photo: Bitmap): SubjectMask? {
        if (!isInstalled(context)) return null
        return try {
            val segmenter = SubjectSegmentation.getClient(
                SubjectSegmenterOptions.Builder().enableForegroundConfidenceMask().build()
            )
            try {
                withTimeoutOrNull(TIMEOUT_MS) {
                    val mask = segmenter.process(InputImage.fromBitmap(photo, 0)).await().foregroundConfidenceMask
                    mask?.let {
                        it.rewind()
                        val coverage = FloatArray(photo.width * photo.height)
                        it.get(coverage)
                        SubjectMask(photo.width, photo.height, coverage)
                    }
                }
            } finally {
                segmenter.close()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { continuation ->
        addOnCompleteListener { task ->
            val error = task.exception
            when {
                // Not continuation.cancel(): a cancelled Task is a failure here, not our own cancellation.
                task.isCanceled -> continuation.resumeWithException(IllegalStateException("Task was cancelled"))
                error != null -> continuation.resumeWithException(error)
                else -> continuation.resume(task.result)
            }
        }
    }
}
