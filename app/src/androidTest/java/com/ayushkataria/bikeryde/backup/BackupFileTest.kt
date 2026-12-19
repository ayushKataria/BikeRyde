package com.ayushkataria.bikeryde.backup

import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ayushkataria.bikeryde.ride.RideDbHelper
import com.ayushkataria.bikeryde.settings.AiMode
import com.ayushkataria.bikeryde.settings.ApiKeys
import com.ayushkataria.bikeryde.settings.AppSettings
import com.ayushkataria.bikeryde.settings.Units
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** Runs on in-memory databases, so it's safe on a phone with real rides. */
@RunWith(AndroidJUnit4::class)
class BackupFileTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val file = File(context.cacheDir, "backup_test.json.gz")
    private val helpers = mutableListOf<RideDbHelper>()
    private lateinit var db: SQLiteDatabase

    private val settings = AppSettings(
        apiKeys = ApiKeys(placesKey = "secret-places", cloudAiKey = "secret-ai"),
        aiMode = AiMode.CLOUD,
        units = Units.MI,
        subjectDetectionEnabled = true
    )

    @Before
    fun setUp() {
        db = newDb()
        fill(db)
    }

    @After
    fun tearDown() {
        helpers.forEach { it.close() }
        file.delete()
    }

    @Test
    fun restoringIntoAnEmptyDatabaseBringsBackEveryRow() {
        BackupFile.write(db, settings, file, now = 123L)
        val other = newDb()
        assertEquals(BackupSummary(createdAt = 123L, rideCount = 2, fuelLogCount = 1), BackupFile.read(other, file))
        assertFalse(BackupFile.hasData(other))

        val restored = BackupFile.restore(other, file)

        assertEquals(dump(db), dump(other))
        assertEquals(settings.copy(apiKeys = ApiKeys()), restored)
    }

    @Test
    fun everyTableIsBackedUpExceptRenders() {
        val tables = db.rawQuery(
            "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' " +
                "AND name NOT IN ('android_metadata', 'render')", null
        ).use { cursor -> buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) } }
        BackupFile.write(db, settings, file)
        tables.forEach { assertTrue("$it is missing from backups", json().contains("\"$it\":{\"columns\"")) }
        assertEquals(tables, TABLES.toSet())
    }

    @Test
    fun apiKeysAreNotWritten() {
        BackupFile.write(db, settings, file)
        assertFalse(json().contains("secret"))
    }

    @Test
    fun restoreReplacesInsteadOfMerging() {
        BackupFile.write(db, settings, file)
        val before = dump(db)
        db.execSQL("UPDATE ride SET title = 'Renamed' WHERE id = 1")
        db.execSQL("INSERT INTO ride (type, start_time, status) VALUES ('SINGLE_DAY', 999, 'COMPLETED')")
        BackupFile.restore(db, file)
        assertEquals(before, dump(db))
    }

    @Test
    fun rendersOfUnknownRidesAreRemoved() {
        BackupFile.write(db, settings, file)
        db.execSQL("INSERT INTO ride (id, type, start_time, status) VALUES (50, 'SINGLE_DAY', 999, 'COMPLETED')")
        listOf(1 to "kept.png", 50 to "removed.png").forEach { (ride, path) ->
            db.execSQL(
                "INSERT INTO render (ride_id, type, status, file_path, created_at) VALUES ($ride, 'IMAGE', 'DONE', '$path', 1)"
            )
        }
        var removed = emptyList<String>()
        BackupFile.restore(db, file) { removed = it }
        assertEquals(listOf("removed.png"), removed)
        assertEquals(1L, DatabaseUtils.queryNumEntries(db, "render"))
    }

    @Test
    fun damagedFilesAreRefusedAndChangeNothing() {
        BackupFile.write(db, settings, file)
        val good = file.readBytes()
        val bad = mapOf(
            "empty" to ByteArray(0),
            "not a backup" to "hello".toByteArray(),
            "cut off" to good.copyOf(good.size / 2),
            "missing its end" to good.copyOf(good.size - 4),
            "wrong checksum" to good.copyOf().also { it[it.size - 6] = (it[it.size - 6] + 1).toByte() }
        )
        val before = dump(db)
        bad.forEach { (name, bytes) ->
            file.writeBytes(bytes)
            assertRefused(name, BackupException.Reason.DAMAGED)
        }
        assertEquals(before, dump(db))
    }

    @Test
    fun otherJsonAndUnknownColumnsAreRefused() {
        BackupFile.write(db, settings, file)
        val good = json()
        rewrite("{}")
        assertRefused("other JSON", BackupException.Reason.DAMAGED)
        rewrite(good.replaceFirst("\"title\"", "\"title) --\""))
        assertRefused("unknown column", BackupException.Reason.DAMAGED)
    }

    @Test
    fun newerBackupsAreRefused() {
        BackupFile.write(db, settings, file)
        val good = json()
        rewrite(good.replaceFirst("\"schemaVersion\":${db.version}", "\"schemaVersion\":${db.version + 1}"))
        assertRefused("newer schema", BackupException.Reason.TOO_NEW)
        rewrite(good.replaceFirst("\"formatVersion\":1", "\"formatVersion\":2"))
        assertRefused("newer format", BackupException.Reason.TOO_NEW)
    }

    @Test
    fun aBackupWithoutANewerColumnStillRestores() {
        db.execSQL("UPDATE ride SET title = NULL")
        BackupFile.write(db, settings, file)
        // As if written before the title column existed.
        val old = json().replaceFirst(",\"title\"", "")
            .replace(Regex("""("ride":\{"columns":\[[^]]*],"rows":)(\[.*?]])""")) { match ->
                match.groupValues[1] + match.groupValues[2].replace(",null]", "]")
            }
        rewrite(old)
        val before = dump(db)
        BackupFile.restore(db, file)
        assertEquals(before, dump(db))
    }

    @Test
    fun aRestoreThatFailsHalfwayLeavesTheDataAlone() {
        BackupFile.write(db, settings, file)
        // Valid to read, but the repeated id in the last table can't be inserted.
        val fuelRow = Regex(""""fuel_log":\{.*"rows":\[(\[.*?])""").find(json())!!.groupValues[1]
        rewrite(json().replace(fuelRow, "$fuelRow,$fuelRow"))
        BackupFile.read(db, file)
        db.execSQL("UPDATE ride SET title = 'Changed since'")
        val before = dump(db)
        assertThrows(BackupException::class.java) { BackupFile.restore(db, file) }
        assertEquals(before, dump(db))
    }

    @Test
    fun manyGpsPointsRoundTrip() {
        db.beginTransaction()
        for (i in 1..60_000) {
            db.execSQL(
                "INSERT INTO gps_point (ride_day_id, timestamp, lat, lng, elevation, speed) VALUES (1, ?, ?, ?, ?, ?)",
                arrayOf(1_700_000_000_000L + i, 28.6 + i / 1e6, 77.2 + i / 3e6, 200.1 + i, i / 7.0)
            )
        }
        db.setTransactionSuccessful()
        db.endTransaction()
        BackupFile.write(db, settings, file)
        val other = newDb()
        BackupFile.restore(other, file)
        assertEquals(dump(db).hashCode(), dump(other).hashCode())
    }

    private fun assertRefused(name: String, reason: BackupException.Reason) {
        assertEquals(name, reason, assertThrows(name, BackupException::class.java) { BackupFile.read(db, file) }.reason)
        assertEquals(name, reason, assertThrows(name, BackupException::class.java) { BackupFile.restore(db, file) }.reason)
    }

    private fun json(): String = GZIPInputStream(file.inputStream()).bufferedReader().use { it.readText() }

    private fun rewrite(json: String) = GZIPOutputStream(file.outputStream()).bufferedWriter().use { it.write(json) }

    private fun newDb(): SQLiteDatabase =
        RideDbHelper.inMemory(context).also { helpers += it }.writableDatabase

    private fun dump(db: SQLiteDatabase): List<String> = TABLES.flatMap { table ->
        db.query(table, null, null, null, null, null, "id").use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(table + (0 until cursor.columnCount).map { cursor.getType(it) to cursor.getString(it) })
                }
            }
        }
    }

    private fun fill(db: SQLiteDatabase) {
        db.execSQL("INSERT INTO ride VALUES (1, 'SINGLE_DAY', 1700000000000, 1700000360000, 'COMPLETED', 12345.678901234, 360, 'Tēst \"ride\" 🏍\nline two')")
        db.execSQL("INSERT INTO ride VALUES (7, 'MULTI_DAY', 1700000000001, NULL, 'TRACKING', 5.0, 0, NULL)")
        db.execSQL("INSERT INTO ride_day VALUES (1, 1, 0, 'TRAVEL', 1700000000000, 1700000360000, 'Delhi', NULL, 12.3, 360)")
        db.execSQL("INSERT INTO ride_day VALUES (9, 7, 0, 'NOT_TRAVEL', 1700000000001, NULL, NULL, NULL, 0, 0)")
        db.execSQL("INSERT INTO stop VALUES (3, 1, 'START', 1700000000000, 28.6139391, 77.2090212, '123')")
        db.execSQL("INSERT INTO stop VALUES (4, 1, 'END', 1700000360000, NULL, NULL, NULL)")
        db.execSQL("INSERT INTO gps_point VALUES (1, 1, 1700000000500, 28.61393910000001, -77.0, NULL, 1e-9)")
        db.execSQL("INSERT INTO fuel_log VALUES (2, 1700000000000, 15000.0, 10.5, 1100, 104.76190476190476, NULL, 'full tank')")
    }

    private companion object {
        val TABLES = listOf("ride", "ride_day", "stop", "gps_point", "fuel_log")
    }
}
