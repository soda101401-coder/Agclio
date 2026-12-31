package com.agclio.data.context

import com.agclio.data.session.GlobalContextEntryDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test

class GlobalContextCatalogTest {
    private val old = GlobalContext.Entry("same", "Context", "old")
    private val newer = old.copy(text = "edited")

    @Test fun emptyConfirmedCatalogCannotResurrectAnOldReadProjection() {
        val before = ContextCatalogSnapshot(listOf(old))
        assertTrue(before.copy(confirmed = emptyList()).visible().isEmpty())
    }

    @Test fun onlyExplicitOfflineEditSurvivesAnEmptyRead() {
        val untouched = old.copy(id = "other")
        val pending = ContextCatalogSnapshot(listOf(old, untouched)).stage(ContextCatalogEdit(old.id, newer))
        assertEquals(listOf(newer), pending.copy(confirmed = emptyList()).visible())
    }

    @Test fun lateReceiptDoesNotEraseNewerLocalIntent() {
        val first = ContextCatalogEdit(old.id, old)
        val next = ContextCatalogEdit(old.id, newer)
        val pending = ContextCatalogSnapshot().stage(first).stage(next)
        val acknowledged = pending.acknowledge(first, listOf(old))
        assertEquals(listOf(newer), acknowledged.visible())
        assertEquals(listOf(next), acknowledged.pending)
        assertTrue(acknowledged.acknowledge(next, listOf(newer)).pending.isEmpty())
    }

    @Test fun legacyNativeDeliveryNeedsAnExactExistingRecordAndNoNewReceipt() {
        val legacy = old.copy(nativeOnly = true)
        val dto = GlobalContextEntryDto(old.id, old.title, old.text, old.enabled, old.frequency)
        assertTrue(legacyNativeOnly(dto, listOf(legacy)))
        assertFalse(legacyNativeOnly(dto.copy(id = "other"), listOf(legacy)))
        assertFalse(legacyNativeOnly(dto.copy(content = "new body"), listOf(legacy)))
        assertFalse(legacyNativeOnly(dto.copy(nativeOnly = false), listOf(legacy)))
        assertTrue(legacyNativeOnly(dto.copy(nativeOnly = true), emptyList()))
    }

    @Test fun explicitOfflineDeleteRemainsVisibleUntilAcknowledged() {
        val edit = ContextCatalogEdit(old.id, null)
        val pending = ContextCatalogSnapshot(listOf(old)).stage(edit)
        assertTrue(pending.visible().isEmpty())
        assertTrue(pending.acknowledge(edit, emptyList()).visible().isEmpty())
    }

    @Test fun remoteNativeRendererRequiresConfirmedCapabilityAndExactProfile() {
        assertTrue(canRenderRemoteCatalog("default", "default", true))
        assertFalse(canRenderRemoteCatalog("default", "default", false))
        assertFalse(canRenderRemoteCatalog("other", "default", true))
        assertFalse(canRenderRemoteCatalog("default", null, true))
    }

    @Test fun legacyRenderedAndIntentionallyOmittedUseExistingEmptyCatalogCompatibility() {
        for ((mode, wire) in listOf(
            GlobalContext.CatalogBypass.ALREADY_RENDERED to "already_rendered",
            GlobalContext.CatalogBypass.OMIT to "omit",
        )) {
            val intent = GlobalContext.bypassComposerCatalog("default", mode)
            assertEquals(JsonPrimitive("default"), intent["profile"])
            assertEquals(JsonPrimitive(wire), intent["renderMode"])
            assertEquals(JsonArray(emptyList()), intent["catalog"])
            assertFalse(intent.containsKey("hostBefore"))
            assertFalse(intent.containsKey("pending"))
        }
    }
}
