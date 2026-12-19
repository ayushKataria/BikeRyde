package com.ayushkataria.bikeryde.ride

/** Whether GPS tracking is live, paused or just starting, in either the single-day or multi-day flow. */
fun isRideInProgress(): Boolean =
    RideTrackingState.state.value.run { isActive || isBusy } ||
        MultiDayRideTrackingState.state.value.run { isDayActive || isBusy }
