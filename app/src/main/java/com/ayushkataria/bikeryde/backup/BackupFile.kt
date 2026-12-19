package com.ayushkataria.bikeryde.backup

import android.database.Cursor
import android.database.SQLException
import android.database.sqlite.SQLiteDatabase
import android.util.JsonReader
import android.util.JsonToken
import android.util.JsonWriter
import com.ayushkataria.bikeryde.settings.AiMode
import com.ayushkataria.bikeryde.settings.AppSettings
import com.ayushkataria.bikeryde.settings.Units
import java.io.File
import java.io.IOException
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** Why a file can't be restored. */
class BackupException(val reason: Reason, cause: Throwable? = null) : IOException(reason.name, cause) {
    enum class Reason { DAMAGED, TOO_NEW }
}

data class BackupSummary(val createdAt: Long, val rideCount: Int, val fuelLogCount: Int)

/**
 * The backup format: gzipped JSON holding every row of the ride and fuel tables plus the settings.
 *
 * Rows are stored with their column names, so a backup from an older schema restores into a newer
 * one with the new columns at their defaults. Left out on purpose: API keys (the file isn't
 * encrypted) and rendered images/videos (large, and they can be created again).
 */
object BackupFile {
    private const val FORMAT = "bikeryde-backup"
    private const val FORMAT_VERSION = 1

    private const val RIDE = "ride"
    private const val FUEL_LOG = "fuel_log"

    /** Every table in a backup. Add new tables here, or they are silently missing from backups. */
    private val TABLES = listOf(RIDE, "ride_day", "stop", "gps_point", FUEL_LOG)

    private class Contents(val summary: BackupSummary, val settings: AppSettings)

    fun write(db: SQLiteDatabase, settings: AppSettings, file: File, now: Long = System.currentTimeMillis()) {
        JsonWriter(GZIPOutputStream(file.outputStream()).bufferedWriter()).use { json ->
            json.beginObject()
            json.name("format").value(FORMAT)
            json.name("formatVersion").value(FORMAT_VERSION)
            json.name("schemaVersion").value(db.version)
            json.name("createdAt").value(now)
            json.name("settings").beginObject()
            json.name("units").value(settings.units.name)
            json.name("aiMode").value(settings.aiMode.name)
            json.name("subjectDetectionEnabled").value(settings.subjectDetectionEnabled)
            json.endObject()
            json.name("tables").beginObject()
            // One transaction, so that the tables agree with each other.
            db.beginTransactionNonExclusive()
            try {
                TABLES.forEach { table -> writeTable(db, table, json) }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            json.endObject()
            json.endObject()
        }
    }

    /** Reads the whole file, which also verifies its checksum. Throws [BackupException] if it can't be restored. */
    fun read(db: SQLiteDatabase, file: File): BackupSummary =
        parse(db, file) { _, _ -> { } }.summary

    /**
     * Replaces everything in [db] with the backup, in one transaction: on any failure [db] is left
     * exactly as it was. Returns the backup's settings, which hold no API keys.
     *
     * Renders aren't in backups, so a render survives only if its ride is the same one as before.
     * The files of the others go to [onRenderFilesRemoved] once it's safe to delete them.
     */
    fun restore(db: SQLiteDatabase, file: File, onRenderFilesRemoved: (List<String>) -> Unit = {}): AppSettings {
        val removedFiles = mutableListOf<String>()
        val contents = try {
            db.beginTransaction()
            try {
                val ridesBefore = rideStartTimes(db)
                TABLES.forEach { db.delete(it, null, null) }
                val contents = parse(db, file) { table, columns -> inserter(db, table, columns) }
                val ridesAfter = rideStartTimes(db)
                val keptRides = ridesBefore.filter { (id, startTime) -> ridesAfter[id] == startTime }.keys
                removedFiles += deleteRendersExcept(db, keptRides)
                db.setTransactionSuccessful()
                contents
            } finally {
                db.endTransaction()
            }
        } catch (e: SQLException) {
            throw BackupException(BackupException.Reason.DAMAGED, e)
        }
        onRenderFilesRemoved(removedFiles)
        return contents.settings
    }

    fun rideCount(db: SQLiteDatabase): Int = count(db, RIDE)

    fun hasData(db: SQLiteDatabase): Boolean = count(db, RIDE) > 0 || count(db, FUEL_LOG) > 0

    private fun writeTable(db: SQLiteDatabase, table: String, json: JsonWriter) {
        db.query(table, null, null, null, null, null, "id").use { cursor ->
            json.name(table).beginObject()
            json.name("columns").beginArray()
            cursor.columnNames.forEach { json.value(it) }
            json.endArray()
            json.name("rows").beginArray()
            while (cursor.moveToNext()) {
                json.beginArray()
                for (i in 0 until cursor.columnCount) {
                    when (cursor.getType(i)) {
                        Cursor.FIELD_TYPE_NULL -> json.nullValue()
                        Cursor.FIELD_TYPE_INTEGER -> json.value(cursor.getLong(i))
                        Cursor.FIELD_TYPE_FLOAT -> json.value(cursor.getDouble(i))
                        else -> json.value(cursor.getString(i))
                    }
                }
                json.endArray()
            }
            json.endArray()
            json.endObject()
        }
    }

    /** Streams the file. [openTable] gets each table's columns and returns what to do with its rows. */
    private fun parse(
        db: SQLiteDatabase,
        file: File,
        openTable: (table: String, columns: List<String>) -> (List<Any?>) -> Unit
    ): Contents {
        try {
            val gzip = GZIPInputStream(file.inputStream())
            JsonReader(gzip.bufferedReader()).use { json ->
                var headerSeen = false
                var createdAt: Long? = null
                var settings = AppSettings()
                val rowCounts = mutableMapOf<String, Int>()
                json.beginObject()
                while (json.hasNext()) {
                    when (json.nextName()) {
                        "format" -> {
                            if (json.nextString() != FORMAT) damaged("Not a BikeRyde backup")
                            headerSeen = true
                        }
                        "formatVersion" -> checkVersion(json.nextInt(), FORMAT_VERSION)
                        "schemaVersion" -> checkVersion(json.nextInt(), db.version)
                        "createdAt" -> createdAt = json.nextLong()
                        "settings" -> settings = parseSettings(json)
                        "tables" -> {
                            if (!headerSeen) damaged("Not a BikeRyde backup")
                            json.beginObject()
                            while (json.hasNext()) {
                                val table = json.nextName()
                                if (table !in TABLES || table in rowCounts) damaged("Unexpected table $table")
                                rowCounts[table] = parseTable(db, table, json, openTable)
                            }
                            json.endObject()
                        }
                        else -> json.skipValue()
                    }
                }
                json.endObject()
                if (json.peek() != JsonToken.END_DOCUMENT) damaged("Trailing data")
                // JsonReader takes a cut-off file for a finished one. Gzip throws if its checksum is
                // missing or wrong, but only when read to the very end.
                if (gzip.read() != -1) damaged("Trailing data")
                if (!rowCounts.keys.containsAll(TABLES)) damaged("Missing tables")
                return Contents(
                    BackupSummary(
                        createdAt ?: damaged("Missing date"),
                        rowCounts.getValue(RIDE),
                        rowCounts.getValue(FUEL_LOG)
                    ),
                    settings
                )
            }
        } catch (e: BackupException) {
            throw e
        } catch (e: IOException) {
            throw BackupException(BackupException.Reason.DAMAGED, e)
        } catch (e: IllegalStateException) { // JsonReader: a value of another type than expected.
            throw BackupException(BackupException.Reason.DAMAGED, e)
        } catch (e: NumberFormatException) {
            throw BackupException(BackupException.Reason.DAMAGED, e)
        }
    }

    private fun parseTable(
        db: SQLiteDatabase,
        table: String,
        json: JsonReader,
        openTable: (String, List<String>) -> (List<Any?>) -> Unit
    ): Int {
        var rows = 0
        json.beginObject()
        if (json.nextName() != "columns") damaged("Missing columns in $table")
        val columns = mutableListOf<String>()
        json.beginArray()
        while (json.hasNext()) columns += json.nextString()
        json.endArray()
        // Also what makes it safe to put these names into SQL.
        if ("id" !in columns || !columnsOf(db, table).containsAll(columns)) damaged("Unexpected columns in $table")

        if (json.nextName() != "rows") damaged("Missing rows in $table")
        val onRow = openTable(table, columns)
        json.beginArray()
        while (json.hasNext()) {
            val row = ArrayList<Any?>(columns.size)
            json.beginArray()
            while (json.hasNext()) row.add(parseValue(json))
            json.endArray()
            if (row.size != columns.size) damaged("Incomplete row in $table")
            onRow(row)
            rows++
        }
        json.endArray()
        json.endObject()
        return rows
    }

    private fun parseValue(json: JsonReader): Any? = when (json.peek()) {
        JsonToken.NULL -> {
            json.nextNull()
            null
        }
        JsonToken.NUMBER -> json.nextString().let { it.toLongOrNull() ?: it.toDouble() }
        else -> json.nextString()
    }

    private fun parseSettings(json: JsonReader): AppSettings {
        var settings = AppSettings()
        json.beginObject()
        while (json.hasNext()) {
            when (json.nextName()) {
                "units" -> {
                    val name = json.nextString()
                    Units.entries.find { it.name == name }?.let { settings = settings.copy(units = it) }
                }
                "aiMode" -> {
                    val name = json.nextString()
                    AiMode.entries.find { it.name == name }?.let { settings = settings.copy(aiMode = it) }
                }
                "subjectDetectionEnabled" ->
                    settings = settings.copy(subjectDetectionEnabled = json.nextBoolean())
                else -> json.skipValue()
            }
        }
        json.endObject()
        return settings
    }

    private fun inserter(db: SQLiteDatabase, table: String, columns: List<String>): (List<Any?>) -> Unit {
        val names = columns.joinToString { "\"$it\"" }
        val statement = db.compileStatement(
            "INSERT INTO $table ($names) VALUES (${columns.joinToString { "?" }})"
        )
        return { row ->
            statement.clearBindings()
            row.forEachIndexed { i, value ->
                when (value) {
                    null -> statement.bindNull(i + 1)
                    is Long -> statement.bindLong(i + 1, value)
                    is Double -> statement.bindDouble(i + 1, value)
                    else -> statement.bindString(i + 1, value.toString())
                }
            }
            statement.executeInsert()
        }
    }

    private fun rideStartTimes(db: SQLiteDatabase): Map<Long, Long> =
        db.query(RIDE, arrayOf("id", "start_time"), null, null, null, null, null).use { cursor ->
            buildMap { while (cursor.moveToNext()) put(cursor.getLong(0), cursor.getLong(1)) }
        }

    /** Deletes the other rides' renders and returns their file paths. */
    private fun deleteRendersExcept(db: SQLiteDatabase, keptRides: Set<Long>): List<String> {
        val where = "ride_id NOT IN (${keptRides.joinToString()})"
        val paths = db.query("render", arrayOf("file_path"), "$where AND file_path IS NOT NULL", null, null, null, null)
            .use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }
        db.delete("render", where, null)
        return paths
    }

    private fun columnsOf(db: SQLiteDatabase, table: String): Set<String> =
        db.query(table, null, null, null, null, null, null, "0").use { it.columnNames.toSet() }

    private fun count(db: SQLiteDatabase, table: String): Int =
        db.rawQuery("SELECT COUNT(*) FROM $table", null).use { cursor ->
            cursor.moveToFirst()
            cursor.getInt(0)
        }

    private fun checkVersion(found: Int, supported: Int) {
        if (found > supported) throw BackupException(BackupException.Reason.TOO_NEW)
    }

    private fun damaged(message: String): Nothing =
        throw BackupException(BackupException.Reason.DAMAGED, IOException(message))
}
