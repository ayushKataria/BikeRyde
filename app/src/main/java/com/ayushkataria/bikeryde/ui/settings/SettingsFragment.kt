package com.ayushkataria.bikeryde.ui.settings

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.net.toUri
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import com.ayushkataria.bikeryde.R
import com.ayushkataria.bikeryde.media.SubjectDetector
import com.ayushkataria.bikeryde.ride.MultiDayRideTrackingState
import com.ayushkataria.bikeryde.ride.RideTrackingState
import com.ayushkataria.bikeryde.settings.AiMode
import com.ayushkataria.bikeryde.settings.ApiKeys
import com.ayushkataria.bikeryde.settings.AppSettings
import com.ayushkataria.bikeryde.settings.SettingsRepository
import com.ayushkataria.bikeryde.settings.Units
import com.ayushkataria.bikeryde.update.AppRelease
import com.ayushkataria.bikeryde.update.AppUpdater
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.common.moduleinstall.InstallStatusListener
import com.google.android.gms.common.moduleinstall.ModuleInstallStatusUpdate.InstallState
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.io.File

class SettingsFragment : Fragment(R.layout.fragment_settings) {

    private lateinit var repository: SettingsRepository

    private lateinit var placesKeyInput: TextInputEditText
    private lateinit var cloudAiKeyInput: TextInputEditText
    private lateinit var aiModeToggleGroup: MaterialButtonToggleGroup
    private lateinit var unitsToggleGroup: MaterialButtonToggleGroup
    private lateinit var driveSyncSwitch: MaterialSwitch
    private lateinit var subjectDetectionSwitch: MaterialSwitch
    private lateinit var subjectDetectionStatus: TextView
    private lateinit var subjectDetectionDownloadButton: MaterialButton

    private val updateViewModel: UpdateViewModel by viewModels()
    private lateinit var updateStatus: TextView
    private lateinit var updateButton: MaterialButton

    private val installPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            val state = updateViewModel.state.value
            when {
                !canInstallPackages() ->
                    Toast.makeText(requireContext(), R.string.settings_update_permission_needed, Toast.LENGTH_LONG).show()
                state is UpdateViewModel.State.Available -> updateViewModel.download(state.release)
                // Some Android versions restart the app when this permission changes, losing the check.
                else -> updateViewModel.check()
            }
        }

    /** Set while a model download is being followed. */
    private var installListener: InstallStatusListener? = null

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        repository = SettingsRepository(requireContext())

        view.findViewById<TextView>(R.id.topBarTitle).text = getString(R.string.home_settings_content_description)
        view.findViewById<View>(R.id.topBarBack).setOnClickListener { findNavController().navigateUp() }

        placesKeyInput = view.findViewById(R.id.placesKeyInput)
        cloudAiKeyInput = view.findViewById(R.id.cloudAiKeyInput)
        aiModeToggleGroup = view.findViewById(R.id.aiModeToggleGroup)
        unitsToggleGroup = view.findViewById(R.id.unitsToggleGroup)
        driveSyncSwitch = view.findViewById(R.id.driveSyncSwitch)

        subjectDetectionSwitch = view.findViewById(R.id.subjectDetectionSwitch)
        subjectDetectionStatus = view.findViewById(R.id.subjectDetectionStatus)
        subjectDetectionDownloadButton = view.findViewById(R.id.subjectDetectionDownloadButton)

        bindSettings(repository.getSettings())

        // A click listener, not a checked-change one: restoring the switch must not reopen the dialog.
        subjectDetectionSwitch.setOnClickListener {
            if (subjectDetectionSwitch.isChecked) enableSubjectDetection() else showSubjectHint()
        }
        subjectDetectionDownloadButton.setOnClickListener { enableSubjectDetection() }

        bindUpdates(view)

        view.findViewById<MaterialButton>(R.id.syncNowButton).setOnClickListener {
            Toast.makeText(requireContext(), R.string.settings_sync_coming_soon, Toast.LENGTH_SHORT).show()
        }
        view.findViewById<MaterialButton>(R.id.saveButton).setOnClickListener {
            repository.saveSettings(collectSettings())
            Toast.makeText(requireContext(), R.string.settings_saved_confirmation, Toast.LENGTH_SHORT).show()
            findNavController().navigateUp()
        }
    }

    override fun onViewStateRestored(savedInstanceState: Bundle?) {
        super.onViewStateRestored(savedInstanceState)
        if (subjectDetectionSwitch.isChecked) {
            viewLifecycleOwner.lifecycleScope.launch {
                val installed = SubjectDetector.isInstalled(requireContext())
                // The rider may have toggled it or started a download while this was checking.
                if (!subjectDetectionSwitch.isChecked || installListener != null) return@launch
                if (installed) {
                    showSubjectStatus(R.string.settings_subject_ready)
                } else {
                    showSubjectStatus(R.string.settings_subject_missing, canDownload = true)
                }
            }
        }
    }

    override fun onDestroyView() {
        stopFollowingInstall()
        super.onDestroyView()
    }

    /** Play services first, then the model: each step asks before anything is updated or downloaded. */
    private fun enableSubjectDetection() {
        val status = SubjectDetector.playServicesStatus(requireContext())
        if (status != ConnectionResult.SUCCESS) {
            subjectDetectionSwitch.isChecked = false
            showSubjectStatus(R.string.settings_subject_no_play_services)
            // Google's own dialog; its button leads to the fix (usually the Play Store's update page).
            GoogleApiAvailability.getInstance().getErrorDialog(this, status, 0)?.show()
            return
        }
        viewLifecycleOwner.lifecycleScope.launch {
            if (SubjectDetector.isInstalled(requireContext())) {
                if (subjectDetectionSwitch.isChecked) showSubjectStatus(R.string.settings_subject_ready)
                return@launch
            }
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.settings_subject_dialog_title)
                .setMessage(R.string.settings_subject_dialog_message)
                .setPositiveButton(R.string.settings_subject_download) { _, _ -> downloadSubjectModel() }
                .setNegativeButton(android.R.string.cancel) { dialog, _ -> dialog.cancel() }
                .setOnCancelListener {
                    if (view != null) {
                        subjectDetectionSwitch.isChecked = false
                        showSubjectHint()
                    }
                }
                .show()
        }
    }

    private fun downloadSubjectModel() {
        if (view == null) return
        stopFollowingInstall()
        subjectDetectionSwitch.isChecked = true
        showSubjectStatus(R.string.settings_subject_downloading)

        val listener = InstallStatusListener { update ->
            if (view == null) return@InstallStatusListener
            when (update.installState) {
                InstallState.STATE_COMPLETED -> finishInstall(succeeded = true)
                InstallState.STATE_FAILED, InstallState.STATE_CANCELED -> finishInstall(succeeded = false)
                else -> update.progressInfo?.let { progress ->
                    if (progress.totalBytesToDownload > 0) {
                        val percent = (progress.bytesDownloaded * 100 / progress.totalBytesToDownload).toInt()
                        subjectDetectionStatus.text = getString(R.string.settings_subject_progress_format, percent)
                    }
                }
            }
        }
        installListener = listener
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                if (SubjectDetector.install(requireContext(), listener)) finishInstall(succeeded = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                finishInstall(succeeded = false)
            }
        }
    }

    private fun finishInstall(succeeded: Boolean) {
        stopFollowingInstall()
        if (!subjectDetectionSwitch.isChecked) return
        if (succeeded) {
            showSubjectStatus(R.string.settings_subject_ready)
        } else {
            showSubjectStatus(R.string.settings_subject_failed, canDownload = true)
        }
    }

    private fun stopFollowingInstall() {
        installListener?.let { SubjectDetector.stopListening(requireContext(), it) }
        installListener = null
    }

    private fun showSubjectHint() = showSubjectStatus(R.string.settings_subject_hint)

    private fun showSubjectStatus(textRes: Int, canDownload: Boolean = false) {
        subjectDetectionStatus.setText(textRes)
        subjectDetectionDownloadButton.visibility = if (canDownload) View.VISIBLE else View.GONE
    }

    private fun bindUpdates(view: View) {
        updateStatus = view.findViewById(R.id.updateStatus)
        updateButton = view.findViewById(R.id.updateButton)
        updateButton.setOnClickListener {
            val state = updateViewModel.state.value
            if (state is UpdateViewModel.State.Available) confirmUpdate(state.release) else updateViewModel.check()
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { updateViewModel.state.collect(::showUpdateState) }
                launch {
                    updateViewModel.events.collect { event ->
                        when (event) {
                            is UpdateViewModel.Event.UpdateFound -> confirmUpdate(event.release)
                            is UpdateViewModel.Event.ReadyToInstall -> installUpdate(event.apk)
                        }
                    }
                }
            }
        }
    }

    private fun showUpdateState(state: UpdateViewModel.State) {
        val installed = updateViewModel.installedVersion
        updateStatus.text = when (state) {
            UpdateViewModel.State.Idle -> getString(R.string.settings_update_installed_format, installed)
            UpdateViewModel.State.Checking -> getString(R.string.settings_update_checking)
            UpdateViewModel.State.UpToDate -> getString(R.string.settings_update_up_to_date_format, installed)
            UpdateViewModel.State.CheckFailed -> getString(R.string.settings_update_check_failed)
            is UpdateViewModel.State.Available ->
                if (state.downloadFailed) getString(R.string.settings_update_download_failed)
                else getString(R.string.settings_update_available_format, state.release.versionName, installed)
            is UpdateViewModel.State.Downloading ->
                getString(R.string.settings_update_downloading_format, state.percent)
        }
        updateButton.isEnabled =
            state !is UpdateViewModel.State.Checking && state !is UpdateViewModel.State.Downloading
        updateButton.text =
            if (state is UpdateViewModel.State.Available) {
                getString(R.string.settings_update_button_format, state.release.versionName)
            } else {
                getString(R.string.settings_update_check)
            }
    }

    private fun confirmUpdate(release: AppRelease) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(getString(R.string.settings_update_dialog_title_format, release.versionName))
            .setMessage(release.notes)
            .setPositiveButton(R.string.settings_update_dialog_confirm) { _, _ -> startUpdate(release) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun startUpdate(release: AppRelease) {
        if (view == null || isBlockedByRide()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !canInstallPackages()) {
            installPermissionLauncher.launch(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    "package:${requireContext().packageName}".toUri()
                )
            )
        } else {
            updateViewModel.download(release)
        }
    }

    private fun installUpdate(apk: File) {
        // Checked again: a ride can be started from elsewhere while the download runs.
        if (isBlockedByRide()) return
        startActivity(AppUpdater.installIntent(requireContext(), apk))
    }

    /** Before Android 8 this is a device-wide setting that the installer itself asks about. */
    private fun canInstallPackages(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            requireContext().packageManager.canRequestPackageInstalls()

    /** Installing kills the app, which would end GPS tracking mid-ride. */
    private fun isBlockedByRide(): Boolean {
        val riding = RideTrackingState.state.value.isActive || MultiDayRideTrackingState.state.value.isDayActive
        if (riding) Toast.makeText(requireContext(), R.string.settings_update_ride_active, Toast.LENGTH_LONG).show()
        return riding
    }

    private fun bindSettings(settings: AppSettings) {
        placesKeyInput.setText(settings.apiKeys.placesKey.orEmpty())
        cloudAiKeyInput.setText(settings.apiKeys.cloudAiKey.orEmpty())
        aiModeToggleGroup.check(
            if (settings.aiMode == AiMode.CLOUD) R.id.aiModeCloudButton else R.id.aiModeLocalButton
        )
        unitsToggleGroup.check(
            if (settings.units == Units.MI) R.id.unitsMiButton else R.id.unitsKmButton
        )
        driveSyncSwitch.isChecked = settings.driveSyncEnabled
        subjectDetectionSwitch.isChecked = settings.subjectDetectionEnabled
    }

    private fun collectSettings(): AppSettings = AppSettings(
        apiKeys = ApiKeys(
            placesKey = placesKeyInput.text?.toString()?.trim()?.ifEmpty { null },
            cloudAiKey = cloudAiKeyInput.text?.toString()?.trim()?.ifEmpty { null }
        ),
        aiMode = if (aiModeToggleGroup.checkedButtonId == R.id.aiModeCloudButton) AiMode.CLOUD else AiMode.LOCAL,
        driveSyncEnabled = driveSyncSwitch.isChecked,
        units = if (unitsToggleGroup.checkedButtonId == R.id.unitsMiButton) Units.MI else Units.KM,
        subjectDetectionEnabled = subjectDetectionSwitch.isChecked
    )
}
