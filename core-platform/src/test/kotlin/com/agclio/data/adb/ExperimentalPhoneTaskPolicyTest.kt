package com.agclio.data.adb

import android.content.pm.ActivityInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExperimentalPhoneTaskPolicyTest {
    @Test
    fun multipleTaskSkipsReuseForStandardSingleTopAndPerTaskActivities() {
        for (mode in listOf(ActivityInfo.LAUNCH_MULTIPLE, ActivityInfo.LAUNCH_SINGLE_TOP,
            ActivityInfo.LAUNCH_SINGLE_INSTANCE_PER_TASK)) {
            assertFalse(mayReuseOtherTask(mode, ActivityInfo.DOCUMENT_LAUNCH_NONE))
            assertFalse(mayReuseOtherTask(mode, ActivityInfo.DOCUMENT_LAUNCH_ALWAYS))
            assertFalse(mayReuseOtherTask(mode, ActivityInfo.DOCUMENT_LAUNCH_INTO_EXISTING))
        }
    }

    @Test
    fun neverStripsMultipleTaskExceptForPerTaskLaunchWithoutNewDocument() {
        assertTrue(mayReuseOtherTask(ActivityInfo.LAUNCH_MULTIPLE, ActivityInfo.DOCUMENT_LAUNCH_NEVER))
        assertTrue(mayReuseOtherTask(ActivityInfo.LAUNCH_SINGLE_TOP, ActivityInfo.DOCUMENT_LAUNCH_NEVER))
        assertFalse(mayReuseOtherTask(ActivityInfo.LAUNCH_SINGLE_INSTANCE_PER_TASK, ActivityInfo.DOCUMENT_LAUNCH_NEVER))
    }

    @Test
    fun singletonActivitiesCanReuseTasksRegardlessOfMultipleTaskFlag() {
        for (mode in listOf(ActivityInfo.LAUNCH_SINGLE_TASK, ActivityInfo.LAUNCH_SINGLE_INSTANCE)) {
            assertTrue(mayReuseOtherTask(mode, ActivityInfo.DOCUMENT_LAUNCH_NONE))
            assertTrue(mayReuseOtherTask(mode, ActivityInfo.DOCUMENT_LAUNCH_ALWAYS))
        }
    }
}
