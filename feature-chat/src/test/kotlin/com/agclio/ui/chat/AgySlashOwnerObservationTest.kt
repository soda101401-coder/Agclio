package com.agclio.ui.chat

import com.agclio.data.session.ProviderId
import com.agclio.data.session.SessionCanonicalMeta
import com.agclio.data.session.SessionKey
import com.agclio.data.session.SessionMessage
import com.agclio.data.session.SessionSnapshot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AgySlashOwnerObservationTest {
    @Test fun tokenOnlySnapshotsDoNotInvalidateAgyCommandScope() = runTest {
        val base = SessionSnapshot(
            SessionKey("work", ProviderId.AGY, "cascade"), bridgeEpoch = 1, revision = 1,
            canonicalMeta = SessionCanonicalMeta(runtimeId = "runtime"),
        )
        val snapshots = MutableStateFlow<SessionSnapshot?>(base)
        val owners = mutableListOf<AgySlashOwnerSignal?>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            observeAgySlashOwnerChanges(snapshots).collect { owners += it }
        }
        runCurrent()
        repeat(600) { i ->
            snapshots.value = base.copy(
                revision = i + 2L, updatedAtMs = i + 1L,
                messages = listOf(SessionMessage("reply", "assistant", "token $i", streaming = true)),
            )
            runCurrent()
        }
        // Before the projection, the UI subscribed directly to all 601 snapshots.
        assertEquals(1, owners.size)

        snapshots.value = base.copy(canonicalMeta = SessionCanonicalMeta(runtimeId = "other"))
        runCurrent()
        assertEquals("other", owners.last()!!.runtimeId)
        snapshots.value = snapshots.value!!.copy(bridgeEpoch = 2)
        runCurrent()
        assertEquals(2L, owners.last()!!.bridgeEpoch)
        snapshots.value = snapshots.value!!.copy(key = base.key.copy(profile = "new-profile"))
        runCurrent()
        assertEquals("new-profile", owners.last()!!.key.profile)
        snapshots.value = null
        runCurrent()
        assertNull(owners.last())
        assertEquals(5, owners.size)
    }

    @Test fun bootstrapRevisionTransitionCanResolveAnExistingRuntimeOwner() = runTest {
        val base = SessionSnapshot(SessionKey("work", ProviderId.AGY, "cascade"))
        val snapshots = MutableStateFlow<SessionSnapshot?>(base)
        val owners = mutableListOf<AgySlashOwnerSignal?>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            observeAgySlashOwnerChanges(snapshots).collect { owners += it }
        }
        runCurrent()
        snapshots.value = base.copy(revision = 1)
        runCurrent()
        snapshots.value = base.copy(revision = 2)
        runCurrent()
        assertEquals(2, owners.size)
    }
}
