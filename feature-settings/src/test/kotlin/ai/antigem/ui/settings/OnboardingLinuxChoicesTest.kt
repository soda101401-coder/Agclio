package ai.antigem.ui.settings

import ai.antigem.data.local.LinuxTerminalRuntime
import ai.antigem.data.local.LinuxTerminalRuntime.*
import org.junit.Assert.assertEquals
import org.junit.Test

class OnboardingLinuxChoicesTest {
    @Test fun defaultChoicesIncludeEachIndependentDistroOnlyOnce() {
        val choices = onboardingLinuxChoices(DEBIAN)
        assertEquals(listOf(DEBIAN, UBUNTU, ALPINE, FEDORA, ROCKY), choices)
        assertEquals(choices, onboardingLinuxChoices(UBUNTU))
    }

    @Test fun previouslyChosenExtraDistroRemainsVisibleWithoutHidingOthers() {
        for (preferred in listOf(ALPINE, FEDORA, ROCKY)) {
            val choices = onboardingLinuxChoices(preferred)
            assertEquals(preferred, choices.first())
            assertEquals(5, choices.size)
            assertEquals(LinuxTerminalRuntime.entries.toSet(), choices.toSet())
        }
    }
}
