package com.ayushkataria.bikeryde.ui.settings

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.ayushkataria.bikeryde.update.AppRelease
import com.ayushkataria.bikeryde.update.AppUpdater
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException

/** The update check and download behind [SettingsFragment], kept here so a rotation doesn't restart them. */
class UpdateViewModel(application: Application) : AndroidViewModel(application) {

    sealed interface State {
        data object Idle : State
        data object Checking : State
        data object UpToDate : State
        data object CheckFailed : State
        data class Available(val release: AppRelease, val downloadFailed: Boolean = false) : State
        data class Downloading(val percent: Int) : State
    }

    sealed interface Event {
        data class UpdateFound(val release: AppRelease) : Event
        data class ReadyToInstall(val apk: File) : Event
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    private val _events = Channel<Event>(Channel.BUFFERED)
    val events: Flow<Event> = _events.receiveAsFlow()

    val installedVersion: String = AppUpdater.installedVersionName(application)

    fun check() {
        if (isBusy()) return
        _state.value = State.Checking
        viewModelScope.launch {
            try {
                val release = AppUpdater.findUpdate(getApplication())
                if (release == null) {
                    _state.value = State.UpToDate
                } else {
                    _state.value = State.Available(release)
                    _events.send(Event.UpdateFound(release))
                }
            } catch (_: IOException) {
                _state.value = State.CheckFailed
            }
        }
    }

    fun download(release: AppRelease) {
        if (isBusy()) return
        _state.value = State.Downloading(0)
        viewModelScope.launch {
            try {
                val apk = AppUpdater.download(getApplication(), release) { percent ->
                    _state.value = State.Downloading(percent)
                }
                _state.value = State.Available(release)
                _events.send(Event.ReadyToInstall(apk))
            } catch (_: IOException) {
                _state.value = State.Available(release, downloadFailed = true)
            }
        }
    }

    private fun isBusy() = _state.value.let { it is State.Checking || it is State.Downloading }
}
