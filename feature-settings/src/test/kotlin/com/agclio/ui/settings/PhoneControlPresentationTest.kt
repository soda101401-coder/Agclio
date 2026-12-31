package com.agclio.ui.settings

import com.agclio.core.resources.R
import com.agclio.data.automation.AutomationControl.State
import com.agclio.data.automation.background.ExperimentalPhoneSession
import com.agclio.data.local.LocalServerStatus
import org.junit.Assert.*
import org.junit.Test

class PhoneControlPresentationTest {
    private val ready = ExperimentalPhoneSession.State.Ready(
        ExperimentalPhoneSession.Scope(8, 1L, 480, 720, "owner", "pkg", true)
    )
    private val failed = ExperimentalPhoneSession.State.Failed("No display")

    @Test fun currentDisplaySelectionCannotSilentlyFallBack() {
        val starting = phoneControlPresentation(true, State.READY, true, ExperimentalPhoneSession.State.Starting)
        assertEquals(PhoneControlPresentation.SECONDARY_STARTING, starting)
        assertFalse(starting.displayReady)
        assertEquals(PhoneControlPresentation.SECONDARY_READY, phoneControlPresentation(true, State.READY, true, ready))
        val limited = ExperimentalPhoneSession.State.Ready(ready.scope.copy(independent = false))
        assertEquals(PhoneControlPresentation.SECONDARY_LIMITED, phoneControlPresentation(true, State.READY, true, limited))
        val unavailable = phoneControlPresentation(true, State.READY, true, failed)
        assertEquals(PhoneControlPresentation.SECONDARY_UNAVAILABLE, unavailable)
        assertFalse(unavailable.displayReady)
        // Only the user's actual mode change restores the main-screen selection.
        assertEquals(PhoneControlPresentation.MAIN, phoneControlPresentation(true, State.READY, false, failed))
    }

    @Test fun accessibilityAndControlStopTakePrecedenceOverReadyDisplay() {
        assertEquals(PhoneControlPresentation.OFF, phoneControlPresentation(false, State.READY, true, ready))
        assertEquals(PhoneControlPresentation.PAUSED, phoneControlPresentation(true, State.PAUSED, true, ready))
        assertEquals(PhoneControlPresentation.STOPPED, phoneControlPresentation(true, State.STOPPED, false, ready))
        assertFalse(PhoneControlPresentation.PAUSED.displayReady)
        assertFalse(PhoneControlPresentation.STOPPED.displayReady)
    }

    @Test fun hostStatusIsNotInferredFromTheSelectedDisplayOrRemoteRuntime() {
        assertEquals(R.string.phone_host_remote, phoneHostServiceStatusRes(true, LocalServerStatus.Running()))
        assertEquals(R.string.phone_host_running, phoneHostServiceStatusRes(false, LocalServerStatus.Running()))
        assertEquals(R.string.phone_host_stopping, phoneHostServiceStatusRes(false, LocalServerStatus.Stopping))
        assertEquals(R.string.phone_host_error, phoneHostServiceStatusRes(false, LocalServerStatus.Error("cold")))
        assertEquals(R.string.phone_host_idle, phoneHostServiceStatusRes(false, LocalServerStatus.Stopped()))
    }
}
