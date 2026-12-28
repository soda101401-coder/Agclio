package com.agclio.ui.drawer

import com.agclio.data.agent.acp.AcpProvider
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.Conversation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryDrawerAgentFilterTest {

    @Test
    fun customProvidersDoNotEnterNativeOpenCodePage() {
        val native = Conversation(agent = AgentKind.OPENCODE)
        val nativeAcp = native.copy(acpProvider = "opencode")
        val custom = native.copy(acpProvider = "provider:cline", acpProviderName = "Saved Cline")
        val second = native.copy(acpProvider = "provider:old", acpProviderName = "Old ACP")
        val provider = AcpProvider("provider:cline", "Cline", emptyList(), registryId = "cline")
        val filters = historyDrawerAgentFilters(emptySet(), listOf(native, nativeAcp, custom, second), listOf(provider))

        assertEquals(listOf(null, "OPENCODE", "provider:cline", "provider:old"), filters.map { it?.key })
        val nativeFilter = requireNotNull(filters[1])
        assertTrue(nativeFilter.matches(native))
        assertTrue(nativeFilter.matches(nativeAcp))
        assertFalse(nativeFilter.matches(custom))
        val cline = requireNotNull(filters[2])
        assertEquals("cline", cline.acpBrand?.registryId)
        assertTrue(cline.matches(custom))
        assertFalse(cline.matches(second))
        assertEquals("Old ACP", filters[3]?.label)
    }

}
