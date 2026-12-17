package ai.antigem.ui.settings.root

import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RootUbuntuPtyTest {
    @Test fun receiptsRequireExactTypedFieldsAndValidOwnerIdentity() {
        val boot = UUID.randomUUID()
        val line = "AGCLIO_ROOT_V1 READY $boot 2048 702 88"
        assertEquals(NativeStatus(NativeRootEvent.READY, NativeRootReceipt(boot, 2048, 702, 88)), parseNativeStatus(line))
        assertNull(parseNativeStatus("hello from bash"))
        assertNull(parseNativeStatus("$line unexpected"))
        assertNull(parseNativeStatus(line.replace("2048", "1")))
        assertNull(parseNativeStatus(line.replace("702", "0")))
        assertNull(parseNativeStatus(line.replace("READY", "EXEC")))
    }

    @Test fun sameTypedCleanupReceiptIsRequiredEvenWhenSupervisorExitsZero() = runBlocking {
        val boot = UUID.randomUUID()
        val receipt = NativeRootReceipt(boot, 2048, 702, 88)
        for ((cleanPid, accepted) in listOf(2048 to true, 2049 to false)) {
            // This invokes only an ordinary host process, not a Root manager.
            val process = ProcessBuilder(
                "/bin/sh", "-c", "printf '%s\\n' \"$1\" >&2; cat >/dev/null; printf '%s\\n' \"$2\" >&2", "_",
                "AGCLIO_ROOT_V1 READY $boot 2048 702 88", "AGCLIO_ROOT_V1 CLEAN $boot $cleanPid 702 88"
            ).start()
            val terminal = RootUbuntuPty(process, this)
            try {
                assertEquals(receipt, terminal.awaitReady())
                assertEquals(accepted, terminal.stop(receipt))
                assertEquals(accepted, terminal.provedClean(receipt))
            } finally {
                if (process.isAlive) process.destroy()
            }
        }
    }
}
