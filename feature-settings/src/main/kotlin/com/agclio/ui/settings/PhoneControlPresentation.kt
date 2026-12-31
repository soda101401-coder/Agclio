package com.agclio.ui.settings

import com.agclio.core.resources.R
import com.agclio.data.automation.AutomationControl
import com.agclio.data.automation.background.ExperimentalPhoneSession
import com.agclio.data.local.LocalServerStatus

internal enum class PhoneControlPresentation(val labelRes: Int, val displayReady: Boolean = false) {
    OFF(R.string.settings_off),
    PAUSED(R.string.phone_control_status_paused),
    STOPPED(R.string.phone_control_status_stopped),
    MAIN(R.string.phone_control_status_main, true),
    SECONDARY_STARTING(R.string.phone_control_status_secondary_starting),
    SECONDARY_READY(R.string.phone_control_status_secondary, true),
    SECONDARY_LIMITED(R.string.phone_control_status_secondary_limited),
    SECONDARY_UNAVAILABLE(R.string.phone_control_status_secondary_unavailable),
}

/** Only actual accessibility/control/display state is presented. A selected but failed
 * independent display does not become a successful main-screen session. */
internal fun phoneControlPresentation(
    accessibilityRunning: Boolean,
    control: AutomationControl.State,
    secondarySelected: Boolean,
    secondary: ExperimentalPhoneSession.State,
): PhoneControlPresentation = when {
    !accessibilityRunning -> PhoneControlPresentation.OFF
    control == AutomationControl.State.PAUSED -> PhoneControlPresentation.PAUSED
    control == AutomationControl.State.STOPPED -> PhoneControlPresentation.STOPPED
    !secondarySelected -> PhoneControlPresentation.MAIN
    secondary is ExperimentalPhoneSession.State.Starting -> PhoneControlPresentation.SECONDARY_STARTING
    secondary is ExperimentalPhoneSession.State.Ready ->
        if (secondary.scope.independent) PhoneControlPresentation.SECONDARY_READY else PhoneControlPresentation.SECONDARY_LIMITED
    else -> PhoneControlPresentation.SECONDARY_UNAVAILABLE
}

internal fun phoneHostServiceStatusRes(remoteMode: Boolean, status: LocalServerStatus): Int = when {
    remoteMode -> R.string.phone_host_remote
    status is LocalServerStatus.Running -> R.string.phone_host_running
    status is LocalServerStatus.Starting -> R.string.phone_host_starting
    status is LocalServerStatus.Stopping -> R.string.phone_host_stopping
    status is LocalServerStatus.Error -> R.string.phone_host_error
    else -> R.string.phone_host_idle
}
