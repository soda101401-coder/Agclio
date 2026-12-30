package com.agclio.data.session

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NativeOutboxAvailabilityTest {
    @Test fun verifiesOnlyBindingChangesAndNeverBorrowsAnotherProfile() = runTest {
        val key = SessionKey("default", ProviderId.CODEX, "thread")
        val first = SessionSnapshot(key, bridgeEpoch = 1, canonicalMeta = SessionCanonicalMeta(runtimeId = "runtime"))
        val snapshots = MutableStateFlow<SessionSnapshot?>(null)
        val hosts = MutableStateFlow("offline")
        var checks = 0
        val values = mutableListOf<Boolean>()
        backgroundScope.launch {
            observeNativeOutboxAvailable(snapshots, hosts, key, { checks++; true },
                StandardTestDispatcher(testScheduler)).collect { values.add(it) }
        }
        runCurrent()
        assertEquals(listOf(false), values)
        snapshots.value = first
        runCurrent()
        assertEquals(1, checks)
        assertEquals(listOf(false, true), values)
        repeat(20) {
            snapshots.value = first.copy(revision = it.toLong() + 1)
            runCurrent()
        }
        assertEquals(1, checks)
        hosts.value = "running"
        runCurrent()
        assertEquals(2, checks)
        snapshots.value = first.copy(bridgeEpoch = 2)
        runCurrent()
        assertEquals(3, checks)
        snapshots.value = first.copy(key = key.copy(profile = "other"))
        runCurrent()
        assertEquals(3, checks)
        assertEquals(listOf(false, true, false), values)
    }
}
