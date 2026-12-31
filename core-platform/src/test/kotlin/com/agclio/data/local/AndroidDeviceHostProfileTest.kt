package com.agclio.data.local

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test

class AndroidDeviceHostProfileTest {
    @Test fun sameOwnerRecoversBothSocketsAndBrowserDoesNotNeedAccessibility() = runBlocking {
        val profile = MutableStateFlow<String?>("default")
        val status = MutableStateFlow<LocalServerStatus>(LocalServerStatus.Running())
        val nativeOwner = MutableStateFlow<String?>("original")
        val remote = MutableStateFlow(false)
        val endpoint = MutableStateFlow("local")
        val accessibility = MutableStateFlow(true)
        val owned = deviceHostProfileFlow(profile, status, nativeOwner, remote, endpoint) {
            status.value is LocalServerStatus.Running && nativeOwner.value == "original" &&
                !remote.value && endpoint.value == "local"
        }
        val browserEvents = Channel<String?>(Channel.UNLIMITED)
        val phoneEvents = Channel<String?>(Channel.UNLIMITED)
        val browser = launch { owned.collect { browserEvents.send(it) } }
        val phone = launch { phoneDeviceHostProfile(owned, accessibility).collect { phoneEvents.send(it) } }
        suspend fun both(expected: String?) {
            withTimeout(2_000) {
                assertEquals(expected, browserEvents.receive())
                assertEquals(expected, phoneEvents.receive())
            }
        }
        try {
            both("default")
            status.value = LocalServerStatus.Stopping
            both(null)
            status.value = LocalServerStatus.Error("Stop unconfirmed")
            status.value = LocalServerStatus.Running()
            both("default")
            // Loss/reappearance of the Binder receipt with the same service owner.
            nativeOwner.value = null
            both(null)
            nativeOwner.value = "original"
            both("default")
            accessibility.value = false
            assertEquals(null, withTimeout(2_000) { phoneEvents.receive() })
            status.value = LocalServerStatus.Stopping
            assertEquals(null, withTimeout(2_000) { browserEvents.receive() })
            status.value = LocalServerStatus.Running()
            assertEquals("default", withTimeout(2_000) { browserEvents.receive() })
            assertEquals(null, phoneEvents.tryReceive().getOrNull())
            // A different live native owner cannot restart these old sockets.
            nativeOwner.value = "new-owner"
            assertEquals(null, withTimeout(2_000) { browserEvents.receive() })
            accessibility.value = true
            nativeOwner.value = "original"
            both("default")
        } finally {
            browser.cancel()
            phone.cancel()
        }
    }
}
