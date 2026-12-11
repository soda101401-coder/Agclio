package ai.antigem.data.memory

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryRecallScopeTest {
    @Test fun acceptsSharedLocalAndPreviouslySupportedSessionScopes() {
        assertTrue(isLocalRecallScope("shared-local:http://127.0.0.1:1240:default"))
        assertTrue(isLocalRecallScope("session:local:http://127.0.0.1:1240:termux:true:1:2"))
    }

    @Test fun rejectsRemoteUnavailableAndUnboundScopes() {
        for (scope in listOf(
            "remote:https://example.invalid",
            "session:remote:https://example.invalid",
            "local:http://127.0.0.1:1240:termux:true:1:2",
            "session:local:http://127.0.0.1:1240:termux:true:unavailable",
            "unavailable",
        )) assertFalse(scope, isLocalRecallScope(scope))
    }
}
