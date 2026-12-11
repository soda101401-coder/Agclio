package ai.antigem.data.agent.paseo

import org.json.JSONObject
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class PaseoInstanceLockTest {
    private fun readyLock() = JSONObject("""
        {"pid":42,"uid":0,"hostname":"localhost","listen":"127.0.0.1:6800",
        "startedAt":"2026-01-01T00:00:00Z","bootId":"guest-boot"}
    """.trimIndent())

    @Test fun managedGuestUsesRegisteredOwnerRatherThanHostProcessMetadata() {
        val lock = readyLock()
        assertSame(lock, validatedPaseoLock(lock, 42) { it == 42 })
        assertNull(validatedPaseoLock(lock, 42) { false })
    }

    @Test fun incompleteOrDifferentNativeLockCannotBeAttached() {
        val lock = readyLock()
        assertNull(validatedPaseoLock(lock, 43) { error("Wrong PID must not be queried") })
        lock.put("listen", JSONObject.NULL)
        assertNull(validatedPaseoLock(lock, 42) { error("Not ready must not be queried") })
    }
}
