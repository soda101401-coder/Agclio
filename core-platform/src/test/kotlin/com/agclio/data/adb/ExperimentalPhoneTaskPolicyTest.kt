package com.agclio.data.adb

import android.content.pm.ActivityInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExperimentalPhoneTaskPolicyTest {
    @Test
    fun standardActivitiesWithIndependentDocumentLaunchAreSupported() {
        assertTrue(permitsNewDocumentTask(ActivityInfo.LAUNCH_MULTIPLE, ActivityInfo.DOCUMENT_LAUNCH_NONE))
        assertTrue(permitsNewDocumentTask(ActivityInfo.LAUNCH_MULTIPLE, ActivityInfo.DOCUMENT_LAUNCH_ALWAYS))
    }

    @Test
    fun modesThatMayReuseExistingTaskAreNotTreatedAsFresh() {
        assertFalse(permitsNewDocumentTask(ActivityInfo.LAUNCH_MULTIPLE, ActivityInfo.DOCUMENT_LAUNCH_INTO_EXISTING))
        assertFalse(permitsNewDocumentTask(ActivityInfo.LAUNCH_MULTIPLE, ActivityInfo.DOCUMENT_LAUNCH_NEVER))
        for (mode in listOf(ActivityInfo.LAUNCH_SINGLE_TOP, ActivityInfo.LAUNCH_SINGLE_TASK, ActivityInfo.LAUNCH_SINGLE_INSTANCE, ActivityInfo.LAUNCH_SINGLE_INSTANCE_PER_TASK)) {
            assertFalse(permitsNewDocumentTask(mode, ActivityInfo.DOCUMENT_LAUNCH_NONE))
            assertFalse(permitsNewDocumentTask(mode, ActivityInfo.DOCUMENT_LAUNCH_ALWAYS))
        }
    }
}
