package com.agclio.data.local

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class RemoteRustCapabilitiesTest {
    private val url = "https://bridge.example.test"
    private val capability = "usage-ledger-v1"
    private val request = Request.Builder().url("$url/api/usage/get").build()

    @Test
    fun firstRequestJoinsConnectionPrewarmAndUsesTheSameCredentials() = runBlocking {
        val identity = RemoteRustCapabilities.Identity(url.toHttpUrl(), "X-Bridge-Test", "X-Edge-Test" to "edge-test")
        val started = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<Set<String>>()
        var calls = 0
        val bridge = RemoteRustCapabilities(this, { identity }, {
            assertEquals(identity, it)
            calls++
            started.complete(Unit)
            reply.await()
        })
        val scope = requireNotNull(bridge.scope())
        bridge.prewarm()
        started.await()

        val routed = async(start = CoroutineStart.UNDISPATCHED) { bridge.authorize(request, scope, capability) }
        assertFalse(routed.isCompleted)
        assertEquals(1, calls)
        reply.complete(setOf(capability))

        assertEquals("1", routed.await().header("X-Bridge-Test"))
        assertEquals("edge-test", routed.await().header("X-Edge-Test"))
        assertEquals(1, calls)
    }

    @Test
    fun credentialSwitchAtTheSameAddressRejectsQueuedWorkAndLateProbe() = runBlocking {
        var identity = RemoteRustCapabilities.Identity(url.toHttpUrl(), "X-Old-Test", null)
        val firstStarted = CompletableDeferred<Unit>()
        val firstReply = CompletableDeferred<Set<String>>()
        val bridge = RemoteRustCapabilities(this, { identity }, { probed ->
            if (probed.framedHeader == "X-Old-Test") {
                firstStarted.complete(Unit)
                firstReply.await()
            } else {
                setOf("conversation-catalog-v1")
            }
        })
        val oldScope = requireNotNull(bridge.scope())
        val oldRequest = async {
            runCatching { bridge.authorize(request, oldScope, capability) }
        }
        firstStarted.await()

        identity = identity.copy(framedHeader = "X-New-Test")
        val newScope = requireNotNull(bridge.scope())
        assertFalse(oldScope == newScope)
        assertEquals("1", bridge.authorize(request, newScope, "conversation-catalog-v1").header("X-New-Test"))

        firstReply.complete(setOf(capability))
        assertTrue(oldRequest.await().exceptionOrNull() is IOException)
        assertFalse(bridge.canAttempt(newScope, capability))
    }

    @Test
    fun acceptsOnlyCapabilitiesAdvertisedByRustStatus() {
        assertEquals(setOf(capability), RemoteRustCapabilities.parseCapabilities(
            """{"status":"ok","backend":"rust","capabilities":["$capability",null,17,""],"hub":{}}""",
        ))
        assertNull(RemoteRustCapabilities.parseCapabilities(
            """{"status":"ok","backend":"legacy","capabilities":["$capability"]}""",
        ))
        assertNull(RemoteRustCapabilities.parseCapabilities("invalid"))
    }
}
