package com.agclio.data.adb

import android.view.KeyEvent
import com.agclio.data.automation.AutomationEditor
import com.agclio.data.automation.background.DisplaySpec
import com.agclio.data.automation.background.independentDisplaySpec
import org.junit.Assert.assertEquals
import org.junit.Test

class ExperimentalPhoneTaskPolicyTest {
    @Test
    fun onlyExplicitTaskMissPermitsNewLaunch() {
        assertEquals(false, taskResumeReceipt(0))
        assertEquals(true, taskResumeReceipt(1))
        for (invalid in listOf(null, -1, 2)) {
            org.junit.Assert.assertTrue(runCatching { taskResumeReceipt(invalid) }.isFailure)
        }
    }

    @Test
    fun displaySpecMatchesMainAspectRatioAndLogicalDensity() {
        assertEquals(DisplaySpec(720, 1566, 306), independentDisplaySpec(1220, 2656, 520))
        assertEquals(DisplaySpec(720, 1566, 306), independentDisplaySpec(2656, 1220, 520))
        assertEquals(DisplaySpec(720, 1600, 280), independentDisplaySpec(1080, 2400, 420))
        assertEquals(DisplaySpec(480, 800, 160), independentDisplaySpec(480, 800, 160))
        assertEquals(DisplaySpec(720, 1560, 320), independentDisplaySpec(0, 0, 0))
    }

    @Test
    fun resolveKeyCodeAcceptsNamesAliasesAndNumbers() {
        assertEquals(KeyEvent.KEYCODE_BACK, AutomationEditor.resolveKeyCode("BACK"))
        assertEquals(KeyEvent.KEYCODE_BACK, AutomationEditor.resolveKeyCode("KEYCODE_BACK"))
        assertEquals(KeyEvent.KEYCODE_BACK, AutomationEditor.resolveKeyCode("4"))
        assertEquals(KeyEvent.KEYCODE_ENTER, AutomationEditor.resolveKeyCode("return"))
        assertEquals(KeyEvent.KEYCODE_DEL, AutomationEditor.resolveKeyCode("backspace"))
        assertEquals(KeyEvent.KEYCODE_ESCAPE, AutomationEditor.resolveKeyCode("esc"))
        assertEquals(KeyEvent.KEYCODE_UNKNOWN, AutomationEditor.resolveKeyCode(""))
        assertEquals(KeyEvent.KEYCODE_UNKNOWN, AutomationEditor.resolveKeyCode("-1"))
    }
}
