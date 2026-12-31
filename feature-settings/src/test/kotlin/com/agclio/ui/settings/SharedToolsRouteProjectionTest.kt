package com.agclio.ui.settings

import com.agclio.data.local.RuntimeEnvironmentIdentity
import com.agclio.data.local.RuntimeEnvironmentType
import com.agclio.data.local.SharedTool
import com.agclio.data.local.SharedTools
import com.agclio.data.session.ScopedReadProjection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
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
    @Test fun simultaneousLaterReceiptsShareOneRefreshedInventoryAndKeepOldValueUntilConfirmed() = runBlocking {
        val projection = ScopedReadProjection<SharedToolsRouteOwner, SharedToolsRead<String>>()
        SharedToolsRouteProjection.read(projection, owner, stamp, false) { "v1" }
        val oldStarted = CompletableDeferred<Unit>()
        val oldDone = CompletableDeferred<Unit>()
        val old = async {
            SharedToolsRouteProjection.read(projection, owner, stamp, true) {
                oldStarted.complete(Unit)
                oldDone.await()
                "v1"
            }
        }
        oldStarted.await()
        val receipt = stamp.copy(cli = mapOf("codex" to 1L))
        val newStarted = CompletableDeferred<Unit>()
        val newDone = CompletableDeferred<Unit>()
        val reads = AtomicInteger()
        suspend fun load(): String {
            reads.incrementAndGet()
            newStarted.complete(Unit)
            newDone.await()
            return "v2"
        }
        val header = async(start = CoroutineStart.UNDISPATCHED) {
            SharedToolsRouteProjection.read(projection, owner, receipt, false, load = ::load)
        }
        val actions = async(start = CoroutineStart.UNDISPATCHED) {
            SharedToolsRouteProjection.read(projection, owner, receipt, false, load = ::load)
        }
        oldDone.complete(Unit)
        old.await()
        withTimeout(5000L) { newStarted.await() }
        yield()
        assertEquals("v1", projection.states.value[owner]?.snapshot?.value)
        newDone.complete(Unit)
        header.await()
        actions.await()
        assertEquals(1, reads.get())
        assertEquals(receipt, projection.states.value[owner]?.snapshot?.stamp)
        assertEquals("v2", projection.states.value[owner]?.snapshot?.value)
    }

    @Test fun newerReceiptStillRefreshesIfOlderInventoryReadFails() = runBlocking {
        val projection = ScopedReadProjection<SharedToolsRouteOwner, SharedToolsRead<String>>()
        SharedToolsRouteProjection.read(projection, owner, stamp, false) { "v1" }
        val started = CompletableDeferred<Unit>()
        val done = CompletableDeferred<Unit>()
        val old = async(start = CoroutineStart.UNDISPATCHED) {
            SharedToolsRouteProjection.read(projection, owner, stamp, true) {
                started.complete(Unit)
                done.await()
                error("older request failed")
            }
        }
        started.await()
        val receipt = stamp.copy(cli = mapOf("codex" to 1L))
        val latest = async(start = CoroutineStart.UNDISPATCHED) {
            SharedToolsRouteProjection.read(projection, owner, receipt, false) { "v2" }
        }
        done.complete(Unit)
        old.await()
        latest.await()
        assertEquals(receipt, projection.states.value[owner]?.snapshot?.stamp)
        assertEquals("v2", projection.states.value[owner]?.snapshot?.value)
        assertNull(projection.states.value[owner]?.error)
    }

    @Test fun providerVersionsUseOneConfirmedBatchAndNeverLeakOtherRoot() = runBlocking {
        val projection = ScopedReadProjection<SharedToolsRouteOwner, SharedToolsRead<SharedToolsEnvironmentRead>>()
        fun tool(id: String, version: String?, installed: Boolean = true, compatible: Boolean = true) =
            SharedTools.EnvToolStatus(owner.runtime.id, id, installed, null, version, compatible, false)
        val batch = SharedToolsEnvironmentRead(emptyList(), listOf(
            tool("codex", "0.180.0"),
            tool("claude", null),
            tool("opencode", "2.0", compatible = false),
        ))
        val reads = AtomicInteger()
        SharedToolsRouteProjection.read(projection, owner, stamp, false) { reads.incrementAndGet(); batch }
        SharedToolsRouteProjection.read(projection, owner, stamp, false) { error("duplicate provider inventory") }
        fun confirmedVersion(target: SharedToolsRouteOwner, agent: String) =
            projection.states.value[target]?.snapshot?.value?.installedCliVersion(agent)
        assertEquals("0.180.0", confirmedVersion(owner, "codex"))
        assertEquals("已安装", confirmedVersion(owner, "claude"))
        assertNull(confirmedVersion(owner, "opencode"))
        assertNull(confirmedVersion(owner.copy(environment = "replacement:9"), "codex"))
        val updated = stamp.copy(cli = mapOf("codex" to 1L))
        SharedToolsRouteProjection.read(projection, owner, updated, false) { error("read failed") }
        assertEquals("0.180.0", confirmedVersion(owner, "codex"))
        SharedToolsRouteProjection.read(projection, owner, updated, false) {
            batch.copy(selected = listOf(tool("codex", null, installed = false)))
        }
        assertNull(confirmedVersion(owner, "codex"))
        assertEquals(1, reads.get())
    }

}
