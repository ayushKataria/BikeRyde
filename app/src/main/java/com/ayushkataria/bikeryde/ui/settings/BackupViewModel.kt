package com.ayushkataria.bikeryde.ui.settings

import android.app.Application
import android.net.Uri
import android.provider.DocumentsContract
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.ayushkataria.bikeryde.R
import com.ayushkataria.bikeryde.backup.BackupException
import com.ayushkataria.bikeryde.backup.BackupRepository
import com.ayushkataria.bikeryde.backup.BackupSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.IOException
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Saving and loading backup files, behind the Backup part of [SettingsFragment]. */
class BackupViewModel(application: Application) : AndroidViewModel(application) {

    data class State(
        val isBusy: Boolean = false,
        /** What is happening, or how the last action went. */
        val message: String? = null,
        val canUndoRestore: Boolean = false
    )

    sealed interface Event {
        data class ConfirmRestore(val backup: BackupSummary, val ridesOnPhone: Int) : Event

        /** The settings may have changed along with the rides. */
        data object Restored : Event
    }

    private val repository = BackupRepository(application)

    private val _state = MutableStateFlow(State(canUndoRestore = repository.canUndoRestore))
    val state: StateFlow<State> = _state.asStateFlow()

    private val _events = Channel<Event>(Channel.BUFFERED)
    val events: Flow<Event> = _events.receiveAsFlow()

    fun suggestedFileName(): String =
        "BikeRyde backup ${SimpleDateFormat("yyyy-MM-dd HH.mm", Locale.US).format(Date())}.json.gz"

    fun saveToFile(uri: Uri) = work(R.string.backup_saving) {
        try {
            val (file, summary) = repository.create()
            repository.copyTo(file, uri)
            showMessage(text(R.string.backup_file_saved_format, describe(summary)))
        } catch (e: Exception) {
            // Don't leave an empty or partial file behind that looks like a backup.
            runCatching { DocumentsContract.deleteDocument(getApplication<Application>().contentResolver, uri) }
            throw e
        }
    }

    fun loadFromFile(uri: Uri) = work(R.string.backup_checking) {
        repository.copyToIncoming(uri)
        val summary = repository.checkIncoming()
        showMessage(null)
        _events.send(Event.ConfirmRestore(summary, repository.rideCount()))
    }

    /** Call after [Event.ConfirmRestore], once the rider agreed. */
    fun restore() = work(R.string.backup_restoring) {
        val summary = repository.checkIncoming()
        repository.restoreIncoming()
        showMessage(text(R.string.backup_restored_format, describe(summary)))
        _events.send(Event.Restored)
    }

    fun undoRestore() = work(R.string.backup_restoring) {
        repository.undoRestore()
        showMessage(text(R.string.backup_undone))
        _events.send(Event.Restored)
    }

    fun describe(summary: BackupSummary): String = text(
        R.string.backup_contents_format,
        quantity(R.plurals.backup_rides, summary.rideCount),
        quantity(R.plurals.backup_fuel_logs, summary.fuelLogCount)
    )

    fun formatTime(time: Long): String =
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(time))

    /** Runs one action at a time, showing [messageRes] meanwhile and an explanation if it fails. */
    private fun work(messageRes: Int, block: suspend () -> Unit) {
        if (_state.value.isBusy) return
        _state.update { it.copy(isBusy = true, message = text(messageRes)) }
        viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showMessage(explain(e))
            } finally {
                _state.update { it.copy(isBusy = false, canUndoRestore = repository.canUndoRestore) }
            }
        }
    }

    private fun explain(e: Exception): String = when (e) {
        is BackupException -> text(
            when (e.reason) {
                BackupException.Reason.DAMAGED -> R.string.backup_error_damaged
                BackupException.Reason.TOO_NEW -> R.string.backup_error_too_new
            }
        )
        is IOException -> text(R.string.backup_error_file)
        else -> text(R.string.backup_error_other_format, e.message ?: e.javaClass.simpleName)
    }

    private fun showMessage(message: String?) = _state.update { it.copy(message = message) }

    private fun text(res: Int, vararg args: Any): String = getApplication<Application>().getString(res, *args)

    private fun quantity(res: Int, count: Int): String =
        getApplication<Application>().resources.getQuantityString(res, count, count)
}
