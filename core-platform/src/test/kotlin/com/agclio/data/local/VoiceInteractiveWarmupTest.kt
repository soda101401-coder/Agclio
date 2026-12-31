package com.agclio.data.local

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceInteractiveWarmupTest {
    @Test fun cancelledOrSupersededCaptureDoesNotStartNativeLoadAfterLockWait() = runBlocking<Unit> {
        val mutex = Mutex(locked = true)
        var current = true
        var installedQueries = 0
        var loads = 0
        val stale = launch(start = CoroutineStart.UNDISPATCHED) {
            warmInteractiveModelIfOwned(mutex, { current }, { installedQueries++; true }) { loads++ }
        }
        val cancelled = launch(start = CoroutineStart.UNDISPATCHED) {
            warmInteractiveModelIfOwned(mutex, { true }, { installedQueries++; true }) { loads++ }
        }
        current = false
        cancelled.cancelAndJoin()
        mutex.unlock()
        stale.join()
        assertEquals(0, installedQueries)
        assertEquals(0, loads)
    }

    @Test fun captureChangedDuringInstalledCheckDoesNotStartNativeLoad() = runBlocking<Unit> {
        var current = true
        var loads = 0
        warmInteractiveModelIfOwned(Mutex(), { current }, {
            current = false
            true
        }) { loads++ }
        assertEquals(0, loads)
    }

    @Test fun missingModelDoesNotLoadOrInstallAnything() = runBlocking<Unit> {
        var loads = 0
        warmInteractiveModelIfOwned(Mutex(), { true }, { false }) { loads++ }
        assertEquals(0, loads)
    }

    @Test fun ownedInstalledModelUsesTheExistingLockedPreparePath() = runBlocking<Unit> {
        val mutex = Mutex()
        var loads = 0
        warmInteractiveModelIfOwned(mutex, { true }, { true }) {
            assertEquals(true, mutex.isLocked)
            loads++
        }
        assertEquals(1, loads)
        assertEquals(false, mutex.isLocked)
    }
}
