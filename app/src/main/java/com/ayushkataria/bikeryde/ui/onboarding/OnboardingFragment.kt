package com.ayushkataria.bikeryde.ui.onboarding

import android.os.Bundle
import android.view.View
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import com.ayushkataria.bikeryde.R
import com.ayushkataria.bikeryde.ride.RideRepository
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.launch

/** First-run screen: start with a fresh local database, or restore a backup from the settings screen. */
class OnboardingFragment : Fragment(R.layout.fragment_onboarding) {

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        view.findViewById<MaterialButton>(R.id.startFreshButton).setOnClickListener {
            findNavController().navigate(R.id.action_onboarding_to_home)
        }
        view.findViewById<MaterialButton>(R.id.restoreBackupButton).setOnClickListener {
            // Home first, so that it's what Back leads to.
            findNavController().navigate(R.id.action_onboarding_to_home)
            findNavController().navigate(R.id.action_home_to_settings)
        }

        // Already has rides on this device from a previous run — no need to onboard again.
        viewLifecycleOwner.lifecycleScope.launch {
            if (RideRepository(requireContext()).hasAnyRides()) {
                findNavController().navigate(R.id.action_onboarding_to_home)
            }
        }
    }
}
