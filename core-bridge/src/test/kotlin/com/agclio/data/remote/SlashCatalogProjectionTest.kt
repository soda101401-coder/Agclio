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

    @Test fun returningToScopeCannotHitAnOldFreshnessReceiptForAnEmptyProjection() {
        val projection = SlashCatalogProjection<String>()
        val first = projection.select(hub, a)
        assertEquals(catalog, projection.publish(first, "owner-a", Snapshot(a, catalog, Source.NATIVE), 100L))
        assertEquals(catalog, projection.fresh(first, "owner-a", 101L))
        projection.select(hub, b)
        val returned = projection.select(hub, a)
        assertNull(projection.fresh(returned, "owner-a", 102L))
        assertNull(projection.publish(first, "owner-a", Snapshot(a, catalog, Source.NATIVE), 103L))
        assertNull(projection.cached(a, "owner-a"))
        assertEquals(catalog, projection.publish(returned, "owner-a", Snapshot(a, catalog, Source.NATIVE), 104L))
        assertEquals(catalog, projection.cached(a, "owner-a"))
    }

    @Test fun clearInvalidatesLateResultsAndOnlyConfirmedOwnerCanReuseAnEmptyCatalog() {
        val projection = SlashCatalogProjection<String>()
        val request = projection.select(hub, a)
        val empty = Snapshot(a, emptyList(), Source.NATIVE)
        assertEquals(emptyList<SlashCommandItem>(), projection.publish(request, "owner-a", empty, 100L))
        assertEquals(emptyList<SlashCommandItem>(), projection.cached(a, "owner-a"))
        assertNull(projection.cached(b, "owner-a"))
        assertNull(projection.cached(a, "foreign-generation"))
        assertEquals(emptyList<SlashCommandItem>(), projection.fresh(request, "owner-a", 30_099L))
        assertNull(projection.fresh(request, "owner-a", 30_100L))
        assertNull(projection.fresh(request, "other-owner", 101L))
        projection.clear()
        val retry = projection.select(hub, a)
        assertNull(projection.publish(request, "owner-a", empty, 102L))
        assertNull(projection.fresh(retry, "owner-a", 103L))
        projection.publish(retry, "owner-a", Snapshot(a), 104L)
        assertNull(projection.fresh(retry, "owner-a", 105L))
        assertNull(projection.cached(a, "owner-a"))
    }
}
