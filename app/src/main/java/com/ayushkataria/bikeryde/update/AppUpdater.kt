package com.ayushkataria.bikeryde.update

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** A published GitHub release that this app can install. */
data class AppRelease(
    val versionName: String,
    val versionCode: Int,
    val notes: String,
    val apkUrl: String,
    val sizeBytes: Long,
    /** Lowercase hex, or null if GitHub didn't provide one. */
    val sha256: String?
)

/**
 * Finds, downloads and hands over new versions published by `.github/workflows/release.yml`.
 * Android's own installer asks the rider to confirm, and rejects an APK signed with another key.
 */
object AppUpdater {
    private const val LATEST_RELEASE_URL =
        "https://api.github.com/repos/ayushKataria/BikeRyde/releases/latest"
    private const val APK_MIME_TYPE = "application/vnd.android.package-archive"
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000

    private val VERSION_TAG = Regex("""v?(\d{1,4})\.(\d{1,2})\.(\d{1,2})""")

    fun installedVersionName(context: Context): String =
        context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()

    /** The latest release if it's newer than the installed app, else null. Throws [IOException] if it can't tell. */
    suspend fun findUpdate(context: Context): AppRelease? = withContext(Dispatchers.IO) {
        val connection = open(LATEST_RELEASE_URL)
        val json = try {
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            requireOk(connection)
            connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
        val installed = PackageInfoCompat.getLongVersionCode(
            context.packageManager.getPackageInfo(context.packageName, 0)
        )
        val release = parseRelease(json)
        if (release.versionCode > installed) {
            release
        } else {
            updatesDir(context).deleteRecursively()
            null
        }
    }

    /**
     * Downloads and verifies [release]'s APK, reporting progress as 0-100. An already downloaded
     * copy is reused if its checksum still matches, so retrying an install is instant.
     */
    suspend fun download(context: Context, release: AppRelease, onProgress: (Int) -> Unit): File =
        withContext(Dispatchers.IO) {
            val dir = updatesDir(context)
            val apk = File(dir, "BikeRyde-${release.versionName}.apk")
            if (release.sha256 != null && apk.exists() && sha256Of(apk) == release.sha256) {
                return@withContext apk
            }
            dir.deleteRecursively()
            if (!dir.mkdirs()) throw IOException("Can't create $dir")

            val digest = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L
            val connection = open(release.apkUrl)
            try {
                requireOk(connection)
                connection.inputStream.use { input ->
                    apk.outputStream().use { output ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            digest.update(buffer, 0, count)
                            downloaded += count
                            if (release.sizeBytes > 0) {
                                onProgress((downloaded * 100 / release.sizeBytes).toInt().coerceAtMost(100))
                            }
                        }
                    }
                }
            } finally {
                connection.disconnect()
            }
            val intact = downloaded == release.sizeBytes &&
                (release.sha256 == null || digest.digest().toHex() == release.sha256)
            if (!intact) {
                apk.delete()
                throw IOException("The downloaded APK doesn't match the release")
            }
            apk
        }

    /** Opens Android's installer for a downloaded [apk]. */
    fun installIntent(context: Context, apk: File): Intent {
        val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", apk)
        return Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, APK_MIME_TYPE)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    /** Reads GitHub's release JSON. Throws [IOException] if it has no usable version or APK. */
    internal fun parseRelease(json: String): AppRelease = try {
        val release = JSONObject(json)
        val tag = release.getString("tag_name")
        val versionCode = versionCodeOf(tag) ?: throw IOException("Unexpected release tag $tag")
        val assets = release.getJSONArray("assets")
        val apk = (0 until assets.length()).map(assets::getJSONObject)
            .firstOrNull { it.getString("name").endsWith(".apk") }
            ?: throw IOException("Release $tag has no APK")
        AppRelease(
            versionName = tag.removePrefix("v"),
            versionCode = versionCode,
            notes = if (release.isNull("body")) "" else release.getString("body").trim(),
            apkUrl = apk.getString("browser_download_url"),
            sizeBytes = apk.getLong("size"),
            sha256 = if (apk.isNull("digest")) null else {
                apk.getString("digest").takeIf { it.startsWith("sha256:") }
                    ?.removePrefix("sha256:")?.lowercase()
            }
        )
    } catch (e: JSONException) {
        throw IOException("Unexpected response from GitHub", e)
    }

    /** `v1.2.3` -> 10203, the same formula as `versionCode` in app/build.gradle.kts. Null if it isn't a version. */
    internal fun versionCodeOf(tag: String): Int? {
        val (major, minor, patch) = VERSION_TAG.matchEntire(tag)?.destructured ?: return null
        return major.toInt() * 10_000 + minor.toInt() * 100 + patch.toInt()
    }

    /** Cache, so Android can reclaim it. Shared with the installer through `file_paths.xml`. */
    private fun updatesDir(context: Context) = File(context.cacheDir, "updates")

    private fun open(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
        }

    private fun requireOk(connection: HttpURLConnection) {
        val code = connection.responseCode
        if (code != HttpURLConnection.HTTP_OK) throw IOException("HTTP $code from ${connection.url.host}")
    }

    private fun sha256Of(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().toHex()
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
