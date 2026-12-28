package com.agclio.ui.settings

import com.agclio.data.local.RuntimeEnvironmentIdentity
import com.agclio.data.local.RuntimeEnvironmentType
import com.agclio.data.local.SharedTool
import com.agclio.data.session.ScopedReadProjection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class SharedToolsRouteProjectionTest {
    private val owner = SharedToolsRouteOwner("/store", RuntimeEnvironmentIdentity("linux:a", RuntimeEnvironmentType.INDEPENDENT_LINUX), "root:1", 0)
    private val stamp = SharedToolsReadStamp(emptyMap(), emptyMap(), null)

    @Test fun routeAndMountedPageShareConfirmedInventoryWithoutDuplicateRead() = runBlocking {
        val projection = ScopedReadProjection<SharedToolsRouteOwner, SharedToolsRead<String>>()
        val started = CompletableDeferred<Unit>()
        val done = CompletableDeferred<Unit>()
        val route = async {
            SharedToolsRouteProjection.read(projection, owner, stamp, true) {
                started.complete(Unit)
                done.await()
                "actual-installed"
            }
        }
        started.await()
        val page = async {
            SharedToolsRouteProjection.read(projection, owner, stamp, false) {
                error("duplicate inventory read")
            }
        }
        yield()
        done.complete(Unit)
        route.await()
        page.await()
        assertEquals("actual-installed", projection.states.value[owner]?.snapshot?.value)
        SharedToolsRouteProjection.read(projection, owner, stamp, false) { error("reopen duplicated confirmed read") }
        assertEquals("actual-installed", projection.states.value[owner]?.snapshot?.value)
        assertNull(projection.states.value[owner]?.error)
    }

    @Test fun receiptChangesRefreshAndErrorsPreserveConfirmedOwnerOnly() = runBlocking {
        val projection = ScopedReadProjection<SharedToolsRouteOwner, SharedToolsRead<String>>()
        SharedToolsRouteProjection.read(projection, owner, stamp, true) { "v1" }
        val receipt = stamp.copy(shared = mapOf(SharedTool.NODE to 1L))
        SharedToolsRouteProjection.read(projection, owner, receipt, false) { "v2" }
        assertEquals("v2", projection.states.value[owner]?.snapshot?.value)
        SharedToolsRouteProjection.read(projection, owner, receipt, true) { error("native read failed") }
        assertEquals("v2", projection.states.value[owner]?.snapshot?.value)
        assertNotNull(projection.states.value[owner]?.error)
        val replaced = owner.copy(environment = "root:2")
        assertNull(projection.states.value[replaced]?.snapshot)
        val other = owner.copy(runtime = RuntimeEnvironmentIdentity("linux:b", RuntimeEnvironmentType.INDEPENDENT_LINUX))
        assertNull(projection.states.value[other]?.snapshot)
    }

    @Test fun completionDuringAnOlderReadGetsTheLatestInventory() = runBlocking {
        val projection = ScopedReadProjection<SharedToolsRouteOwner, SharedToolsRead<String>>()
        val started = CompletableDeferred<Unit>()
        val done = CompletableDeferred<Unit>()
        val old = async {
            SharedToolsRouteProjection.read(projection, owner, stamp, true) {
                started.complete(Unit)
                done.await()
                "old"
            }
        }
        started.await()
        val receipt = stamp.copy(cli = mapOf("codex" to 1L))
        val latest = async {
            SharedToolsRouteProjection.read(projection, owner, receipt, false) { "new" }
        }
        yield()
        done.complete(Unit)
        old.await()
        latest.await()
        assertEquals(receipt, projection.states.value[owner]?.snapshot?.stamp)
        assertEquals("new", projection.states.value[owner]?.snapshot?.value)
    }
}
