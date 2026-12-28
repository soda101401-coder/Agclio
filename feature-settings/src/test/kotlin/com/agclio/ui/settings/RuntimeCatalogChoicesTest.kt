package com.agclio.ui.settings

import com.agclio.data.local.LinuxTerminalRuntime
import com.agclio.data.local.LinuxTerminalRuntime.*
import org.junit.Assert.assertEquals
import org.junit.Test

class RuntimeCatalogChoicesTest {
    @Test fun defaultChoicesIncludeEachIndependentDistroOnlyOnce() {
        val choices = runtimeCatalogChoices(DEBIAN)
        assertEquals(listOf(DEBIAN, UBUNTU, ALPINE, FEDORA, ROCKY), choices)
        assertEquals(choices, runtimeCatalogChoices(UBUNTU))
    }

    @Test fun previouslyChosenExtraDistroRemainsVisibleWithoutHidingOthers() {
        for (preferred in listOf(ALPINE, FEDORA, ROCKY)) {
            val choices = runtimeCatalogChoices(preferred)
            assertEquals(preferred, choices.first())
            assertEquals(5, choices.size)
            assertEquals(LinuxTerminalRuntime.entries.toSet(), choices.toSet())
        }
    }
}
