package com.agclio.data.session

import org.junit.Assert.*
import org.junit.Test

class AuthCatalogObservationTest {
    private val owner = AuthCatalogOwner("scope" to "generation-1", "work")
    private val generic = ProviderAuthStatus(ProviderId.CODEX,"work",AuthPhase.SIGNED_OUT)
    private val runtime = generic.copy(runtimeId = "rt", phase = AuthPhase.SIGNED_IN, email = "one@example.invalid", updatedAtMs = 100)
    private fun frame(rev: Long, vararg rows: ProviderAuthStatus) = AuthCatalogFrame("work", 10, rev, rows.toList())

    @Test fun currentNativeRowsReplaceImmediatelyWithoutTimestampGuessing() {
        val first = reduceAuthCatalogFrame(ScopedRustAuthCatalog(), owner, frame(1,generic,runtime))!!
        val switched = runtime.copy(email = "two@example.invalid", updatedAtMs = 100)
        val next = reduceAuthCatalogFrame(first, owner, frame(2,generic,switched))!!
        assertEquals(switched,next.visibleRow("scope","generation-1",ProviderId.CODEX,"work","rt"))
        assertNull(reduceAuthCatalogFrame(next,owner,frame(1,generic,runtime)))
        assertNull(reduceAuthCatalogFrame(next,owner,frame(2,generic,runtime)))
        val removed = reduceAuthCatalogFrame(next,owner,frame(3,generic))!!
        assertNull(removed.visibleRow("scope","generation-1",ProviderId.CODEX,"work","rt"))
    }

    @Test fun disconnectRetainsEvidenceButNotLiveAndNewOwnerDoesNotBorrow() {
        val first = reduceAuthCatalogFrame(ScopedRustAuthCatalog(),owner,frame(1,generic,runtime))!!
        val offline = first.copy(liveTransport=false)
        assertFalse(offline.liveTransport)
        assertEquals(runtime,offline.visibleRow("scope","generation-1",ProviderId.CODEX,"work","rt"))
        val reconnected = reduceAuthCatalogFrame(offline,owner,frame(1,generic,runtime))!!
        assertTrue(reconnected.liveTransport)
        assertNull(reduceAuthCatalogFrame(reconnected,owner,frame(2,runtime.copy(profile="personal"))))
        val replacement = AuthCatalogOwner("scope" to "generation-2","work")
        val newHost = reduceAuthCatalogFrame(reconnected,replacement,AuthCatalogFrame("work",11,0,emptyList()))!!
        assertTrue(newHost.rows.isEmpty())
        assertTrue(newHost.runtimeRows.isEmpty())
    }

    @Test fun failedNativeProbeDoesNotTurnIntoSuccessOnUnrelatedFrame() {
        val first = reduceAuthCatalogFrame(ScopedRustAuthCatalog(),owner,frame(1,generic,runtime))!!
        val key = Triple("work",ProviderId.CODEX,"rt")
        val failed = first.copy(runtimeRows=emptyMap(),failedNativeRows=mapOf(key to runtime))
        val unrelated = generic.copy(phase=AuthPhase.SIGNING_IN)
        val next = reduceAuthCatalogFrame(failed,owner,frame(2,unrelated,runtime))!!
        assertNull(next.runtimeRows[key])
        val nativeRead = runtime.copy(updatedAtMs=200)
        val restored = reduceAuthCatalogFrame(next,owner,frame(3,unrelated,nativeRead))!!
        assertEquals(nativeRead,restored.runtimeRows[key])
        assertTrue(restored.failedNativeRows.isEmpty())
    }

    @Test fun authCatalogFrameDecodesOptionalEmbeddedPreflightSnapshot() {
        val withPreflight = SessionRuntimeJson.decodeFromString(
            AuthCatalogFrame.serializer(),
            """{"profile":"work","bridgeEpoch":7,"revision":2,"statuses":[],"preflight":{"success":true,"profile":"work","runtimeId":"rt-ubuntu","providers":[{"provider":"dsh","protocol":"dsh-native","binaryInstalled":true,"authPhase":"signedIn","nextAction":"ready"}]}}""",
        )
        assertEquals("work", withPreflight.profile)
        assertEquals("rt-ubuntu", withPreflight.preflight?.runtimeId)
        assertEquals(true, withPreflight.preflight?.providers?.single()?.binaryInstalled)

        val legacyWithoutPreflight = SessionRuntimeJson.decodeFromString(
            AuthCatalogFrame.serializer(),
            """{"profile":"work","bridgeEpoch":7,"revision":1,"statuses":[]}""",
        )
        assertNull(legacyWithoutPreflight.preflight)
    }
}
