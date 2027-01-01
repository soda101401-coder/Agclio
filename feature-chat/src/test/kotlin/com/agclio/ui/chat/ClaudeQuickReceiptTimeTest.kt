package com.agclio.ui.chat

import com.agclio.data.agent.claude.ClaudeQuotaGroups
import com.agclio.data.agent.claude.ClaudeUsageInfo
import com.agclio.data.session.ClaudeQuotaGroupV2
import com.agclio.data.session.ClaudeQuotaWindowV2
import org.junit.Assert.*
import org.junit.Test

class ClaudeQuickReceiptTimeTest {
    @Test fun nativeClaudeReceiptTimeIsRetainedRatherThanOpeningTime() {
        val usage = ClaudeUsageInfo(quotaGroups = listOf(ClaudeQuotaGroupV2("all", "All models",
            fiveHour = ClaudeQuotaWindowV2("5h", .3f, 70.0))), observedAtMs = 100L)
        val window = ClaudeQuotaGroups.groupsForUsage(usage).single().headerWindows.single()
        assertEquals(100L, window.observedAtMs!!)
        assertEquals(panelQuotas(listOf("" to listOf(window)), null, 500L),
            panelQuotas(listOf("" to listOf(window)), null, 500_000L))
    }
}
