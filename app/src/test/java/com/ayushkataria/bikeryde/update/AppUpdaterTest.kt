package com.ayushkataria.bikeryde.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class AppUpdaterTest {

    private val apkAsset = """{"name": "BikeRyde-0.2.0.apk", "size": 7359247,
        "digest": "sha256:89F6D7", "browser_download_url": "https://example.com/BikeRyde-0.2.0.apk"}"""

    private fun releaseJson(tag: String = "v0.2.0", body: String = "\"- Something new\\n\"", assets: String = apkAsset) =
        """{"tag_name": "$tag", "body": $body, "assets": [$assets]}"""

    @Test
    fun versionCodeMatchesTheBuildFormula() {
        assertEquals(100, AppUpdater.versionCodeOf("v0.1.0"))
        assertEquals(10203, AppUpdater.versionCodeOf("1.2.3"))
    }

    @Test
    fun versionsCompareAsNumbersNotText() {
        assertTrue(AppUpdater.versionCodeOf("v0.10.0")!! > AppUpdater.versionCodeOf("v0.9.9")!!)
    }

    @Test
    fun tagsThatAreNotVersionsAreRejected() {
        listOf("", "latest", "v1.2", "v1.2.3-beta", "v1.100.0").forEach {
            assertNull(it, AppUpdater.versionCodeOf(it))
        }
    }

    @Test
    fun parsesARelease() {
        val other = """{"name": "notes.txt", "size": 1, "browser_download_url": "https://example.com/notes.txt"}"""
        assertEquals(
            AppRelease(
                versionName = "0.2.0",
                versionCode = 200,
                notes = "- Something new",
                apkUrl = "https://example.com/BikeRyde-0.2.0.apk",
                sizeBytes = 7359247,
                sha256 = "89f6d7"
            ),
            AppUpdater.parseRelease(releaseJson(assets = "$other, $apkAsset"))
        )
    }

    @Test
    fun missingNotesAndDigestAreAllowed() {
        val asset = """{"name": "a.apk", "size": 1, "digest": null, "browser_download_url": "https://example.com/a.apk"}"""
        val release = AppUpdater.parseRelease(releaseJson(body = "null", assets = asset))
        assertEquals("", release.notes)
        assertNull(release.sha256)
    }

    @Test
    fun unusableReleasesThrow() {
        listOf(releaseJson(assets = ""), releaseJson(tag = "nightly"), "{}", "not json").forEach { json ->
            assertThrows(json, IOException::class.java) { AppUpdater.parseRelease(json) }
        }
    }
}
