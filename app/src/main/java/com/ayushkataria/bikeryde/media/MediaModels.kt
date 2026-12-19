package com.ayushkataria.bikeryde.media

/** A user-added photo, optionally usable as a background layer during video compositing. */
data class Photo(
    val id: Long,
    val rideId: Long,
    val filePath: String,
    val timestamp: Long,
    val lat: Double?,
    val lng: Double?,
    val usedAsBackground: Boolean
)

enum class RenderType {
    IMAGE,
    VIDEO
}

/** How an exported image/video looks. */
enum class RenderDesign {
    /** The route and stats fill the frame; a photo is a darkened backdrop. */
    STATS,
    /** The photo is the subject; a compact route and stats sit over its calmest area. */
    PHOTO,
    /** A dark map is the subject, with the route glowing on it and the stats underneath. No photos. */
    MAP
}

/** Which part of the photo [RenderDesign.PHOTO]'s route and stats may go in. */
enum class OverlayPosition {
    AUTO,
    TOP,
    MIDDLE,
    BOTTOM
}

enum class RenderStatus {
    QUEUED,
    PROCESSING,
    DONE,
    FAILED
}

/** A queued or completed static-image / animated-video export for a ride (design doc §5.3). */
data class Render(
    val id: Long,
    val rideId: Long,
    val type: RenderType,
    val status: RenderStatus,
    val resolution: String,
    val fps: Int,
    val filePath: String?,
    /** The [androidx.work.WorkRequest] id for a video still QUEUED/PROCESSING — lets a screen that
     * re-opens the render flow reattach to the exact work in flight instead of starting another. */
    val workId: String?,
    val createdAt: Long
)
