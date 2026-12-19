package com.ayushkataria.bikeryde.ui.settings

import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.ayushkataria.bikeryde.R
import com.ayushkataria.bikeryde.backup.BackupSummary
import com.ayushkataria.bikeryde.ride.isRideInProgress
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch

/**
 * The Backup part of the settings screen. Create it as a property of [fragment], since it registers
 * for activity results, then call [bind] for each view. [onRestored] runs after data was replaced.
 */
class BackupSection(private val fragment: Fragment, private val onRestored: () -> Unit) {

    private val viewModel: BackupViewModel by fragment.viewModels()

    private val saveFileLauncher =
        fragment.registerForActivityResult(ActivityResultContracts.CreateDocument("application/gzip")) { uri ->
            if (uri != null) viewModel.saveToFile(uri)
        }

    // Any type: file providers disagree about what a .gz file is.
    private val loadFileLauncher =
        fragment.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) viewModel.loadFromFile(uri)
        }

    fun bind(view: View) {
        fun onClick(id: Int, action: () -> Unit) = view.findViewById<View>(id).setOnClickListener {
            if (!isBlockedByRide()) action()
        }
        onClick(R.id.backupSaveFileButton) { saveFileLauncher.launch(viewModel.suggestedFileName()) }
        onClick(R.id.backupLoadFileButton) { loadFileLauncher.launch(arrayOf("*/*")) }
        onClick(R.id.backupUndoButton) { confirmUndo() }

        val lifecycleOwner = fragment.viewLifecycleOwner
        lifecycleOwner.lifecycleScope.launch {
            lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.state.collect { show(view, it) } }
                launch { viewModel.events.collect(::handle) }
            }
        }
    }

    private fun show(view: View, state: BackupViewModel.State) {
        view.findViewById<TextView>(R.id.backupMessage).apply {
            text = state.message
            isVisible = state.message != null
        }
        listOf(R.id.backupSaveFileButton, R.id.backupLoadFileButton, R.id.backupUndoButton).forEach {
            view.findViewById<View>(it).isEnabled = !state.isBusy
        }
        view.findViewById<View>(R.id.backupUndoButton).isVisible = state.canUndoRestore
    }

    private fun handle(event: BackupViewModel.Event) {
        when (event) {
            is BackupViewModel.Event.ConfirmRestore -> confirmRestore(event.backup, event.ridesOnPhone)
            BackupViewModel.Event.Restored -> onRestored()
        }
    }

    private fun confirmRestore(backup: BackupSummary, ridesOnPhone: Int) {
        val contents = fragment.getString(
            R.string.backup_confirm_contents_format,
            viewModel.formatTime(backup.createdAt),
            viewModel.describe(backup)
        )
        val warning = if (ridesOnPhone == 0) {
            fragment.getString(R.string.backup_confirm_empty)
        } else {
            fragment.resources.getQuantityString(R.plurals.backup_confirm_replace, ridesOnPhone, ridesOnPhone)
        }
        MaterialAlertDialogBuilder(fragment.requireContext())
            .setTitle(R.string.backup_confirm_title)
            .setMessage("$contents\n\n$warning")
            .setPositiveButton(R.string.backup_restore) { _, _ -> if (!isBlockedByRide()) viewModel.restore() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirmUndo() {
        MaterialAlertDialogBuilder(fragment.requireContext())
            .setTitle(R.string.backup_undo_title)
            .setMessage(R.string.backup_undo_message)
            .setPositiveButton(R.string.backup_undo) { _, _ -> if (!isBlockedByRide()) viewModel.undoRestore() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** A ride in progress is still being written, so it can't be backed up whole or replaced. */
    private fun isBlockedByRide(): Boolean {
        val riding = isRideInProgress()
        if (riding) {
            Toast.makeText(fragment.requireContext(), R.string.backup_ride_active, Toast.LENGTH_LONG).show()
        }
        return riding
    }
}
