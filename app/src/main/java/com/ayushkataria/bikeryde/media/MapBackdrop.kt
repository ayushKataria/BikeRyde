package com.ayushkataria.bikeryde.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.module.http.HttpRequestUtil
import org.maplibre.android.snapshotter.MapSnapshotter
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.ceil

/** The map couldn't be loaded, most likely because the phone is offline. */
class MapUnavailableException(message: String) : IOException(message)

/** A map image and what it shows. [bitmap] is only null while working out what to load. */
class MapBackdrop(val camera: MapCamera, val bitmap: Bitmap?)

/**
 * Loads the map behind [RenderDesign.MAP]: OpenStreetMap data from OpenFreeMap and hill shading from
 * the Terrain Tiles on AWS, both free and without a key, in this app's own dark style
 * (`assets/map_style.json`). The servers see which area is loaded, but never the route itself.
 *
 * MapLibre keeps downloaded tiles on disk, so an area that was shown before also works offline.
 */
object MapBackdropLoader {
    private const val STYLE_ASSET = "map_style.json"

    /** Real pixels per logical pixel of the loaded image, which makes it [StaticImageRenderer.WIDTH] wide. */
    private const val PIXEL_RATIO = StaticImageRenderer.WIDTH / MapDesignRender.MAP_WIDTH.toFloat()

    private const val TIMEOUT_MS = 45_000L

    /** Offline, MapLibre waits for a connection instead of failing, so don't give it long. */
    private const val OFFLINE_TIMEOUT_MS = 6_000L

    /** In logical pixels. */
    private const val DOT_SPACING = 12

    private val mutex = Mutex()

    /**
     * MapLibre checks now and then whether a downloaded file has changed, and gives up on the whole
     * image if it can't. So when there is no connection, tell it that the file it has is still good.
     */
    private val httpClient by lazy {
        OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                try {
                    chain.proceed(request)
                } catch (e: IOException) {
                    val hasFile = request.header("If-None-Match") != null || request.header("If-Modified-Since") != null
                    if (!hasFile || chain.call().isCanceled()) throw e
                    Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(304)
                        .message("Offline")
                        .body(ByteArray(0).toResponseBody())
                        .build()
                }
            }
            .dispatcher(Dispatcher().apply { maxRequestsPerHost = 20 })
            .build()
    }

    private class Loaded(val style: String, val map: MapBackdrop)

    /** Usually asked for several times in a row: for each redraw of the preview, then the export. */
    private var latest: Loaded? = null

    /**
     * Returns [data] with its [RideRenderData.map] and [RideRenderData.elevations] filled in, as far
     * as it needs them. Throws [MapUnavailableException] if they can't be loaded.
     */
    suspend fun resolve(context: Context, data: RideRenderData): RideRenderData {
        if (data.design != RenderDesign.MAP || data.allPoints.size < 2) return data
        val measured = if (data.showElevation && data.elevations == null) {
            data.copy(elevations = TerrainTiles.elevationsAlong(context, data.allPoints).asList())
        } else {
            data
        }
        // A flyover has its maps in a FlyoverScene instead.
        return if (data.flyover || data.map != null) measured else withMap(context, measured)
    }

    /** The app's map style, as JSON. */
    internal suspend fun baseStyle(context: Context): String = withContext(Dispatchers.IO) {
        context.assets.open(STYLE_ASSET).bufferedReader().use { it.readText() }
    }

    private suspend fun withMap(context: Context, data: RideRenderData): RideRenderData {
        val baseStyle = baseStyle(context)
        val (camera, style) = withContext(Dispatchers.Default) {
            val camera = MapDesignRender.cameraFor(data.allPoints)
            // Drawn at the map's logical size, so the areas come out in the camera's pixels. Not at
            // the real one: the preview and the export then ask for the very same map.
            val covered = MapDesignRender(
                width = camera.width,
                height = camera.width * StaticImageRenderer.HEIGHT / StaticImageRenderer.WIDTH,
                data = data.copy(map = MapBackdrop(camera, null)),
                backgrounds = BackgroundImageCache()
            ).coveredAreas()
            camera to withoutNamesIn(covered, camera, baseStyle)
        }
        return data.copy(map = load(context.applicationContext, camera, style))
    }

    /**
     * The map only places a name where there is room for it, so this fills [areas] with invisible
     * ones: a grid of dots, in a layer on top of the others since those get their place first.
     */
    private fun withoutNamesIn(areas: List<RectF>, camera: MapCamera, style: String): String {
        val dots = JSONArray()
        for (area in areas) {
            val columns = ceil(area.width() / DOT_SPACING).toInt().coerceAtLeast(1)
            val rows = ceil(area.height() / DOT_SPACING).toInt().coerceAtLeast(1)
            for (column in 0 until columns) for (row in 0 until rows) {
                val x = area.left + area.width() * (column + 0.5) / columns
                val y = area.top + area.height() * (row + 0.5) / rows
                dots.put(JSONArray(listOf(camera.lng(x), camera.lat(y))))
            }
        }
        val geometry = JSONObject().put("type", "MultiPoint").put("coordinates", dots)
        val feature = JSONObject().put("type", "Feature").put("properties", JSONObject()).put("geometry", geometry)
        val layout = JSONObject()
            .put("text-field", "M")
            .put("text-font", JSONArray(listOf("Noto Sans Regular")))
            .put("text-size", DOT_SPACING)
            .put("text-padding", 2)
            .put("text-allow-overlap", true)
        val json = JSONObject(style)
        json.getJSONObject("sources").put("covered", JSONObject().put("type", "geojson").put("data", feature))
        json.getJSONArray("layers").put(
            JSONObject().put("id", "covered").put("type", "symbol").put("source", "covered")
                .put("layout", layout).put("paint", JSONObject().put("text-opacity", 0))
        )
        return json.toString()
    }

    private suspend fun load(context: Context, camera: MapCamera, style: String): MapBackdrop = mutex.withLock {
        latest?.takeIf { it.map.camera == camera && it.style == style }?.let { return it.map }
        MapBackdrop(camera, image(context, style, camera, PIXEL_RATIO)).also { latest = Loaded(style, it) }
    }

    /** Has MapLibre draw a map, at [pixelRatio] real pixels for each of [camera]'s. */
    internal suspend fun image(context: Context, style: String, camera: MapCamera, pixelRatio: Float): Bitmap {
        val timeout = if (isOnline(context)) TIMEOUT_MS else OFFLINE_TIMEOUT_MS
        // MapLibre insists on being used from the main thread; it does its own work elsewhere.
        return withContext(Dispatchers.Main) {
            withTimeoutOrNull(timeout) { snapshot(context, style, camera, pixelRatio) }
        } ?: throw MapUnavailableException("The map didn't load in time")
    }

    private suspend fun snapshot(context: Context, style: String, camera: MapCamera, pixelRatio: Float): Bitmap =
        suspendCancellableCoroutine { continuation ->
            MapLibre.getInstance(context)
            HttpRequestUtil.setOkHttpClient(httpClient)
            val snapshotter = MapSnapshotter(
                context,
                MapSnapshotter.Options(camera.width, camera.height)
                    .withPixelRatio(pixelRatio)
                    .withStyleJson(style)
                    .withCameraPosition(
                        CameraPosition.Builder()
                            .target(LatLng(camera.centerLat, camera.centerLng))
                            .zoom(camera.zoom)
                            // Left out, these are -1 rather than 0, which turns the whole map by a degree.
                            .bearing(0.0)
                            .tilt(0.0)
                            .build()
                    )
                    // MapDesignRender draws the credits itself, where they stay readable.
                    .withLogo(false)
                    .withAttribution(false)
            )
            // Cancelling can come from any thread, such as WorkManager's.
            continuation.invokeOnCancellation { Handler(Looper.getMainLooper()).post { snapshotter.cancel() } }
            snapshotter.start(
                { snapshot -> if (continuation.isActive) continuation.resume(snapshot.bitmap) },
                { error -> if (continuation.isActive) continuation.resumeWithException(MapUnavailableException(error)) }
            )
        }

    private fun isOnline(context: Context): Boolean {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return true
        return manager.getNetworkCapabilities(manager.activeNetwork)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }
}
