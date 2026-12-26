package ai.antigem.ui.chat

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AgyLoginAdmissionTest {
    @Test fun stoppedHostAwakesBeforeOpeningTheExactNativeAuthAndBrowserReceipt() = runBlocking {
        val calls = mutableListOf<String>()
        var running = false
        var liveHub: String? = null
        val receipt = admitNativeAgyLogin(true, "app:linux:debian", { true },
            wakeHost = { calls += "wake Rust"; running = true },
            wakeHub = { runtime ->
                check(running)
                calls += "wake $runtime"
                liveHub = runtime
                liveHub
            },
            dispatchNative = {
                check(liveHub == "app:linux:debian")
                calls += "bind native auth"
                calls += "native auth URL"
                calls += "browser"
                "native-receipt"
            })
        assertEquals("native-receipt", receipt)
        assertEquals(listOf("wake Rust", "wake app:linux:debian", "bind native auth", "native auth URL", "browser"), calls)
    }

    @Test fun scopeChangeOrFailedWakeDoesNotDispatchNativeLogin() = runBlocking {
        var current = true
        var bound = false
        assertTrue(runCatching {
            admitNativeAgyLogin(true, "runtime", { current },
                wakeHost = { current = false },
                wakeHub = { error("must not start a different Hub") },
                dispatchNative = { bound = true })
        }.isFailure)
        current = true
        assertTrue(runCatching {
            admitNativeAgyLogin(true, "runtime", { current },
                wakeHost = {}, wakeHub = { "other-runtime" }, dispatchNative = { bound = true })
        }.isFailure)
        assertFalse(bound)
    }
}
