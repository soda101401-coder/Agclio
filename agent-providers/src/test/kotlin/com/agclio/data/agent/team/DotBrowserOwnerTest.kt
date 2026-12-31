package com.agclio.data.agent.team

import com.agclio.data.local.RuntimeBridgeHooks.BrowserSessionOwner
import org.junit.Assert.*
import org.junit.Test

class DotBrowserOwnerTest {
    private val one = BrowserSessionOwner("profile", "codex", "runtime", "one", "owner-a", "bridge-a")
    private val two = one.copy(conversationId = "two")
    @Test fun nativeIdentityRequiresCurrentBridgeAndExactGeneration() {
        val native = TeamNativeOwner("profile", "codex", "one", "runtime", generation = "owner-a")
        assertEquals(one, native.browserOwner("bridge-a"))
        assertNull(native.browserOwner(""))
        assertNull(native.copy(generation = null).browserOwner("bridge-a"))
        assertEquals(one.copy(provider = "acp"), native.copy(provider = "acp", generation = null, executionId = "owner-a").browserOwner("bridge-a"))
    }

    @Test fun explicitMemberOrUniqueActiveOwnerNotMostRecent() {
        val candidates = listOf(DotBrowserCandidate("member-a", one, false), DotBrowserCandidate("member-b", two, true))
        assertEquals(one, chooseDotBrowserOwner(candidates, "member-a"))
        assertEquals(two, chooseDotBrowserOwner(candidates, null))
        assertNull(chooseDotBrowserOwner(candidates.map { it.copy(active = true) }, null))
        assertNull(chooseDotBrowserOwner(candidates.map { it.copy(active = false) }, null))
        assertNull(chooseDotBrowserOwner(candidates, "missing"))
    }
}
