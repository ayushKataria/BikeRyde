package com.ayushkataria.bikeryde.backup

import android.content.Context
import android.net.Uri
import com.ayushkataria.bikeryde.ride.MultiDayRideTrackingState
import com.ayushkataria.bikeryde.ride.MultiDayRideUiState
import com.ayushkataria.bikeryde.ride.RideDbHelper
import com.ayushkataria.bikeryde.ride.RideTrackingState
import com.ayushkataria.bikeryde.ride.RideUiState
import com.ayushkataria.bikeryde.settings.SettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** Creates and restores [BackupFile]s of this phone's data. Where they're kept is up to the caller. */
class BackupRepository(context: Context) {

    private val appContext = context.applicationContext
    private val dbHelper = RideDbHelper.getInstance(appContext)
    private val settingsRepository = SettingsRepository(appContext)

    /** The data as it was before the last restore, so that it can be undone. */
    private val undoFile = File(appContext.filesDir, "backup/before_restore.json.gz")

    private val workDir get() = File(appContext.cacheDir, "backup").apply { mkdirs() }

    /** Where a backup chosen for restoring is put while the rider confirms it. */
    val incomingFile: File get() = File(workDir, "incoming.json.gz")

    val canUndoRestore: Boolean get() = undoFile.exists()

    suspend fun rideCount(): Int = withContext(Dispatchers.IO) { BackupFile.rideCount(dbHelper.readableDatabase) }

    /** Writes a backup to a temporary file and reads it back to be sure that it's good. */
    suspend fun create(): Pair<File, BackupSummary> = withContext(Dispatchers.IO) {
        val file = File(workDir, "outgoing.json.gz")
        BackupFile.write(dbHelper.writableDatabase, settingsRepository.getSettings(), file)
        file to BackupFile.read(dbHelper.readableDatabase, file)
    }

    /** Checks [incomingFile] completely, without changing anything. */
    suspend fun checkIncoming(): BackupSummary = withContext(Dispatchers.IO) {
        BackupFile.read(dbHelper.readableDatabase, incomingFile)
    }

    suspend fun restoreIncoming() {
        replaceData(incomingFile)
        incomingFile.delete()
    }

    /** Puts back what the last restore replaced. Undoing again returns to the restored data. */
    suspend fun undoRestore() = replaceData(undoFile)

    suspend fun copyTo(file: File, uri: Uri) {
        withContext(Dispatchers.IO) {
            val output = appContext.contentResolver.openOutputStream(uri) ?: throw IOException("Can't open $uri")
            output.use { out -> file.inputStream().use { it.copyTo(out) } }
        }
    }

    suspend fun copyToIncoming(uri: Uri) {
        withContext(Dispatchers.IO) {
            val input = appContext.contentResolver.openInputStream(uri) ?: throw IOException("Can't open $uri")
            input.use { source -> incomingFile.outputStream().use { source.copyTo(it) } }
        }
    }

    /** Not cancellable: leaving the screen must not separate the rides from the rest of the restore. */
    private suspend fun replaceData(file: File) = withContext(NonCancellable + Dispatchers.IO) {
        val db = dbHelper.writableDatabase
        val current = settingsRepository.getSettings()
        undoFile.parentFile?.mkdirs()
        val newUndoFile = File(undoFile.path + ".new").apply { delete() }
        if (BackupFile.hasData(db)) BackupFile.write(db, current, newUndoFile)

        val restored = BackupFile.restore(db, file) { paths -> paths.forEach { File(it).delete() } }
        settingsRepository.saveSettings(restored.copy(apiKeys = current.apiKeys))
        // These describe the last ride tracked in this process, which may not exist any more.
        RideTrackingState.update(RideUiState())
        MultiDayRideTrackingState.update(MultiDayRideUiState())

        undoFile.delete()
        if (newUndoFile.exists() && !newUndoFile.renameTo(undoFile)) throw IOException("Can't keep $undoFile")
    }
}
