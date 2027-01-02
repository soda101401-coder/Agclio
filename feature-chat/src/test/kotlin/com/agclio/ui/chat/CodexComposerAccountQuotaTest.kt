package com.agclio.ui.chat

import com.agclio.data.session.AuthCanonicalMeta
import com.agclio.data.session.AuthPhase
import com.agclio.data.session.CanonicalQuotaWindow
import com.agclio.data.session.ProviderAuthStatus
import com.agclio.data.session.ProviderId
import com.agclio.data.session.QuotaWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CodexComposerAccountQuotaTest {
    private val primary = CanonicalQuotaWindow(
        id = "codex:primary",
        label = "5h",
        slot = "primary",
        remainingFraction = 0.78,
        resetsAtMs = 100L,
    )
    private val weekly = CanonicalQuotaWindow(
        id = "codex:secondary",
        label = "7d",
        slot = "secondary",
        remainingFraction = 0.43,
    )
    private val native = ProviderAuthStatus(
        provider = ProviderId.CODEX,
        profile = "work",
        runtimeId = "rt1",
        phase = AuthPhase.SIGNED_IN,
        canonicalMeta = AuthCanonicalMeta(
            codexQuotaDefaultLimitId = "codex",
            displayQuotaWindows = listOf(primary, weekly),
        ),
    )

    @Test fun projectsCanonicalDisplayQuotaWindowsDirectly() {
        val rows = quotaWindowsFromRustAuth(native)
        assertEquals(listOf("5h", "7d"), rows.map { it.label })
        assertEquals(0.78f, rows[0].remaining, 0.00001f)
        assertEquals(0.43f, rows[1].remaining, 0.00001f)
    }

    @Test fun unprojectedRawQuotasWithoutCanonicalMetaAreNotReinterpretedInKotlin() {
        val rawOnly = ProviderAuthStatus(
            provider = ProviderId.CODEX,
            profile = "work",
            runtimeId = "rt1",
            phase = AuthPhase.SIGNED_IN,
            quotas = listOf(QuotaWindow("codex:primary", usedPercent = 22.0)),
        )
        assertTrue(quotaWindowsFromRustAuth(rawOnly).isEmpty())
        val weeklyOnly = native.copy(
            canonicalMeta = AuthCanonicalMeta(displayQuotaWindows = listOf(weekly)),
        )
        assertEquals(0.43f, quotaWindowsFromRustAuth(weeklyOnly).single().remaining, 0.00001f)
    }
}
