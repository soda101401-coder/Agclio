package com.agclio.ui.settings

import com.agclio.data.local.LinuxTerminalRuntime
import com.agclio.data.local.LinuxTerminalRuntime.*
import org.junit.Assert.assertEquals
import org.junit.Test

class RuntimeCatalogChoicesTest {
    @Test fun downloadChoicesIncludeEachSupportedDistroOnlyOnce() {
        val choices = runtimeCatalogChoices(DEBIAN)
        assertEquals(listOf(DEBIAN, UBUNTU, FEDORA, ROCKY), choices)
        assertEquals(choices, runtimeCatalogChoices(UBUNTU))
    }

    @Test fun previouslyChosenExtraDistroRemainsVisibleWithoutHidingOthers() {
        for (preferred in listOf(FEDORA, ROCKY)) {
            val choices = runtimeCatalogChoices(preferred)
            assertEquals(preferred, choices.first())
            assertEquals(4, choices.size)
            assertEquals(LinuxTerminalRuntime.entries.filterNot { it == ALPINE }.toSet(), choices.toSet())
        }
    }

    @Test fun retiredAlpineIsNotOfferedEvenWithASavedPreference() {
        assertEquals(runtimeCatalogChoices(DEBIAN), runtimeCatalogChoices(ALPINE))
        assertEquals(ALPINE, LinuxTerminalRuntime.entries.single { it.container == "agclio-alpine-3-23" })
    }
}
