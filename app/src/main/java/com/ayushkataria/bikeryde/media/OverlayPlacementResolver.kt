package com.ayushkataria.bikeryde.media

import android.content.Context
import com.ayushkataria.bikeryde.ride.RouteProjection
import com.ayushkataria.bikeryde.settings.SettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Works out where [RenderDesign.PHOTO]'s route and stats go on a render's actual photos. */
class OverlayPlacementResolver(private val context: Context) {

    /**
     * Returns [data] with its [RideRenderData.placement] filled in — unchanged if it already has
     * one, or if its design doesn't need one. All photos must be in [backgrounds] already. They
     * share a single placement, so a video's graphics stay put as its photos change.
     */
    suspend fun resolve(data: RideRenderData, backgrounds: BackgroundImageCache, width: Int, height: Int): RideRenderData {
        if (data.design != RenderDesign.PHOTO || data.placement != null) return data
        return withContext(Dispatchers.Default) {
            val detectSubject = SettingsRepository(context).getSettings().subjectDetectionEnabled
            val grids = data.photoPaths.mapNotNull { path ->
                backgrounds.gridFor(path) { photo ->
                    PhotoAnalyzer.analyze(photo, if (detectSubject) SubjectDetector.detect(context, photo) else null)
                }
            }
            val points = data.allPoints
            val routeAspect = if (points.size >= 2) {
                RouteProjection.geoBoundsOf(points).let { (it.geoWidth / it.geoHeight).toFloat() }
            } else {
                1f
            }
            data.copy(
                placement = OverlayPlacer.place(
                    grid = if (grids.isEmpty()) null else PhotoGrid.worstOf(grids),
                    routeAspect = routeAspect,
                    frameAspect = height / width.toFloat(),
                    position = data.overlayPosition,
                    hasCaptions = data.hasCaptions
                )
            )
        }
    }
}
