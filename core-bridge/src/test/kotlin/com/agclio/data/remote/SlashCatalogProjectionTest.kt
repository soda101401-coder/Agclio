package com.agclio.data.remote

import com.agclio.data.remote.SlashCommandsCache.Scope
import com.agclio.data.remote.SlashCommandsCache.Snapshot
import com.agclio.data.remote.SlashCommandsCache.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SlashCatalogProjectionTest {
    private val hub = "https://hub.example.invalid"
    private val a = Scope(hub, cascadeId = "a")
    private val b = Scope(hub, cascadeId = "b")
    private val catalog = listOf(SlashCommandItem("compact", "/compact", "", "command", null, "", ""))

    @Test fun returningToScopeCannotReuseOldUiPublication() {
        val projection = SlashCatalogProjection<String>()
        val first = projection.select(hub, a)
        assertEquals(catalog, projection.publish(first, "owner-a", Snapshot(a, catalog, Source.NATIVE)))
        projection.select(hub, b)
        val returned = projection.select(hub, a)
        assertNull(projection.publish(first, "owner-a", Snapshot(a, catalog, Source.NATIVE)))
        assertNull(projection.cached(a, "owner-a"))
        assertEquals(catalog, projection.publish(returned, "owner-a", Snapshot(a, catalog, Source.NATIVE)))
        assertEquals(catalog, projection.cached(a, "owner-a"))
    }

    @Test fun clearInvalidatesLateResultsAndOnlyConfirmedOwnerCanReuseAnEmptyCatalog() {
        val projection = SlashCatalogProjection<String>()
        val request = projection.select(hub, a)
        val empty = Snapshot(a, emptyList(), Source.NATIVE)
        assertEquals(emptyList<SlashCommandItem>(), projection.publish(request, "owner-a", empty))
        assertEquals(emptyList<SlashCommandItem>(), projection.cached(a, "owner-a"))
        assertNull(projection.cached(b, "owner-a"))
        assertNull(projection.cached(a, "foreign-generation"))
        projection.clear()
        val retry = projection.select(hub, a)
        assertNull(projection.publish(request, "owner-a", empty))
        projection.publish(retry, "owner-a", Snapshot(a))
        assertNull(projection.cached(a, "owner-a"))
    }
}
