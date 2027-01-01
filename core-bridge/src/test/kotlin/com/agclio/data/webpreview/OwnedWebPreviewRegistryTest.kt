package com.agclio.data.webpreview

import com.agclio.data.local.RuntimeBridgeHooks.BrowserSessionOwner
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class OwnedWebPreviewRegistryTest {
    private val owner = BrowserSessionOwner("profile", "codex", "runtime", "conversation", "generation-a", "bridge-a")

    @Test fun onlyConfirmedSameOwnerGenerationIsRetired() = runBlocking {
        val retired = mutableListOf<TestHost>()
        val registry = OwnedWebPreviewRegistry({ scope, _ -> TestHost(scope) }, { retired += it })
        val a = checkNotNull(registry.resolve(owner))
        val b = checkNotNull(registry.resolve(owner.copy(conversationId = "conversation-b")))
        val c = checkNotNull(registry.resolve(owner.copy(profile = "other-profile")))
        val d = checkNotNull(registry.resolve(owner.copy(runtimeId = "other-runtime")))
        val e = checkNotNull(registry.resolve(owner.copy(provider = "opencode")))
        assertSame(a, registry.resolve(owner))
        assertTrue(retired.isEmpty())
        assertEquals("conversation", a.session.evalExpr("1").getString("receiver"))
        assertEquals("conversation-b", b.session.evalExpr("1").getString("receiver"))
        val latest = checkNotNull(registry.resolve(owner.copy(generation = "generation-b")))
        assertNotSame(a, latest)
        assertEquals(listOf(a.host), retired)
        assertTrue(registry.entries.value.containsAll(listOf(b, c, d, e, latest)))
        assertFalse(registry.entries.value.contains(a))
        val newHost = checkNotNull(registry.resolve(owner.copy(generation = "generation-b", bridgeGeneration = "bridge-b")))
        assertNotSame(latest, newHost)
        assertEquals(listOf(a.host, latest.host), retired)
        registry.retireBridge("bridge-a")
        assertEquals(listOf(newHost), registry.entries.value)
        assertTrue(retired.containsAll(listOf(b.host, c.host, d.host, e.host)))
        assertFalse(retired.contains(newHost.host))
    }

    @Test fun lruEvictionRetiresOldestEvictableHost() = runBlocking {
        val retired = mutableListOf<TestHost>()
        var protectedConversation = ""
        val registry = OwnedWebPreviewRegistry(
            createHost = { scope, _ -> TestHost(scope) },
            retireHost = { retired += it },
            maxEntries = 2,
            canEvict = { it.owner.conversationId != protectedConversation },
        )
        val a = checkNotNull(registry.resolve(owner.copy(conversationId = "c1")))
        val b = checkNotNull(registry.resolve(owner.copy(conversationId = "c2")))
        // Touch c1 so c2 becomes the least-recently-used entry.
        assertSame(a, registry.resolve(owner.copy(conversationId = "c1")))
        val c = checkNotNull(registry.resolve(owner.copy(conversationId = "c3")))
        assertEquals(listOf(b.host), retired)
        assertEquals(listOf(a, c), registry.entries.value)
        // Protect c1 (oldest) so adding c4 evicts c3 instead.
        protectedConversation = "c1"
        val d = checkNotNull(registry.resolve(owner.copy(conversationId = "c4")))
        assertEquals(listOf(b.host, c.host), retired)
        assertEquals(listOf(a, d), registry.entries.value)
    }

    private class TestHost(val owner: BrowserSessionOwner): WebPreviewHost {
        override suspend fun navigate(url: String) = JSONObject().put("ok", true)
        override suspend fun reload() = JSONObject().put("ok", true)
        override suspend fun captureScreenshot(savePath: String?) = JSONObject().put("ok", true)
        override suspend fun setViewport(viewport: WebPreviewViewport) = JSONObject().put("ok", true)
        override suspend fun evaluateJson(script: String) = JSONObject().put("ok", true).put("receiver", owner.conversationId)
    }
}
