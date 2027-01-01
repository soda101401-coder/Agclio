package com.agclio.ui.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposerQuotaLayoutTest {
    @Test fun pairedQuotasKeepExistingEqualColumnsWhenAllFit() {
        assertTrue(composerQuotaUsesTwoColumns(listOf(2), true))
        assertTrue(composerQuotaUsesTwoColumns(listOf(2, 2), true))
    }

    @Test fun mixedGroupsCannotRenderDifferentTrackWidths() {
        assertFalse(composerQuotaUsesTwoColumns(listOf(2, 1), true))
        assertFalse(composerQuotaUsesTwoColumns(listOf(1, 2), true))
        assertFalse(composerQuotaUsesTwoColumns(listOf(2, 3), true))
    }

    @Test fun largeTextOrNarrowPanelFallsBackEveryGroupTogether() {
        assertFalse(composerQuotaUsesTwoColumns(listOf(2, 2), false))
        assertFalse(composerQuotaUsesTwoColumns(emptyList(), true))
    }
}
