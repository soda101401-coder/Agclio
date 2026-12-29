package com.agclio.ui.codex

import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class CodexPluginReceiptCatalogTest {
    private val path = "/workspace/a/.agents/plugins/marketplace.json"
    private fun native(path: String, installed: Boolean, name: String = "repo"): CxPluginData =
        parsePluginList(Json.parseToJsonElement("""{"marketplaces":[{"name":"$name","path":"$path",
            "plugins":[{"id":"test@repo","name":"test","source":{"type":"local","path":"/workspace/a/plugins/test"},"installed":$installed,"enabled":$installed}]}]}"""), "invalid", "missing")

    @Test fun onlyExactMarketplaceAndPluginCanSupplyAReceiptPatch() {
        val other = native("/workspace/b/.agents/plugins/marketplace.json", true)
        assertNull(other.exactReceiptMarket(path, "test@repo", "test", "/workspace/a/plugins/test"))
        val actual = native(path, true)
        assertNull(actual.exactReceiptMarket(path, "other@repo", "test", "/workspace/a/plugins/test"))
        assertNull(actual.exactReceiptMarket(path, "test@repo", "test", "/workspace/b/plugins/test"))
        assertTrue(actual.exactReceiptMarket(path, "test@repo", "test", "/workspace/a/plugins/test")!!.plugins.single().installed)
    }

    @Test fun lateCatalogRetainsNativeReceiptAndUnrelatedRemoteRows() {
        val stale = native(path, false)
        val remote = CxPluginData(listOf(CxMarketplace("remote", "Remote", null, emptyList())), listOf("remote error"))
        val current = CxPluginData(remote.marketplaces + stale.marketplaces, remote.loadErrors)
        val patch = native(path, true).exactReceiptMarket(path, "test@repo", "test", "/workspace/a/plugins/test")!!
        val overlay = CodexPluginReceiptCatalog()
        val oldRevision = overlay.revision
        overlay.record(patch)
        val merged = overlay.applySince(current, oldRevision)
        assertFalse(overlay.applySince(current, overlay.revision).all.single().installed)
        assertEquals(listOf("remote", "repo"), merged.marketplaces.map { it.name })
        assertEquals(listOf("remote error"), merged.loadErrors)
        assertTrue(merged.all.single().installed)
    }
}
