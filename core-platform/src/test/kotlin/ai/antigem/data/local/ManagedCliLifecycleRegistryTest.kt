package ai.antigem.data.local

import ai.antigem.domain.model.AgentKind
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ManagedCliLifecycleRegistryTest {

    @Test
    fun registryDeclaresAllCorePlatformCliHostsWithUniqueKeys() {
        val keys = ManagedCliLifecycleRegistry.hosts.map { it.key }
        assertEquals(listOf("agy", "codex", "opencode", "claude", "dsh", "paseo"), keys)
        assertEquals(keys.size, keys.toSet().size)

        val agentKinds = ManagedCliLifecycleRegistry.hosts.mapNotNull { it.agentKind }.toSet()
        assertEquals(AgentKind.entries.toSet(), agentKinds)

        val recoveryKeys = ManagedCliLifecycleRegistry.hosts.mapNotNull { it.inventoryRecoveryKey }.toSet()
        assertEquals(setOf("agy", "codex", "opencode", "dsh"), recoveryKeys)
    }

    @Test
    fun retiredLocalServicesMatchesAnyRegisteredProviderRuntime() {
        val empty = LocalServerManager.RetiredLocalServices()
        assertFalse(empty.containsRuntime("app:linux:debian"))

        val retired = LocalServerManager.RetiredLocalServices(
            mapOf(
                "codex" to setOf("app:linux:ubuntu"),
                "dsh" to setOf("app:linux:debian"),
            )
        )
        assertTrue(retired.containsRuntime("app:linux:ubuntu"))
        assertTrue(retired.containsRuntime("app:linux:debian"))
        assertFalse(retired.containsRuntime("app:termux"))
    }

    @Test
    fun processLeaseRedactsSensitiveTokensAndExtractsQueryToken() {
        val redacted = RustHostProcessLease.redactSensitive(
            "GET http://127.0.0.1:3080/?token=abc123&mode=1 Bearer xyz.999 api_key=sk-live-secret"
        )
        assertFalse(redacted.contains("abc123"))
        assertFalse(redacted.contains("xyz.999"))
        assertFalse(redacted.contains("sk-live-secret"))
        assertTrue(redacted.contains("?token=[REDACTED]"))
        assertTrue(redacted.contains("Bearer [REDACTED]"))
        assertTrue(redacted.contains("api_key=[REDACTED]"))

        assertEquals(
            "hello world",
            RustHostProcessLease.extractLaunchToken("http://127.0.0.1:3080/?foo=1&token=hello%20world"),
        )
        assertNull(RustHostProcessLease.extractLaunchToken("http://127.0.0.1:3080/?foo=1"))
    }

    @Test
    fun redactedLogRingBoundsCapacityAndRedactsEntries() {
        val ring = RustHostProcessLease.RedactedLogRing(maxLines = 2)
        ring.append("   ")
        ring.append("first token=secret1")
        ring.append("second")
        ring.append("third")

        assertEquals(listOf("second", "third"), ring.snapshot())
        ring.clear()
        assertTrue(ring.snapshot().isEmpty())
    }

    @Test
    fun enrichStartupFailureAppendsRedactedLogTail() = runBlocking {
        val log = Files.createTempFile("agclio-lease-test-", ".log").toFile()
        try {
            log.writeText(
                "boot line 1\nauth Bearer secret-token-value\nfinal crash reason\n",
                Charsets.UTF_8,
            )
            val enriched = RustHostProcessLease.enrichStartupFailure(
                IOException("Daemon failed. Startup log: ${log.absolutePath}"),
                log,
            )
            val message = enriched.message.orEmpty()
            assertTrue(message.contains("Daemon failed"))
            assertTrue(message.contains("final crash reason"))
            assertTrue(message.contains("Bearer [REDACTED]"))
            assertFalse(message.contains("secret-token-value"))
        } finally {
            log.delete()
        }
    }
}
