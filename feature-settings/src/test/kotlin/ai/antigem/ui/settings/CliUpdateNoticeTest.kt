package ai.antigem.ui.settings

import ai.antigem.data.local.SharedTools
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CliUpdateNoticeTest {
    private val codex = SharedTools.CliToolDescriptor("codex", "Codex CLI", "openai/codex")
    private val agy = SharedTools.CliToolDescriptor("agy", "AGY CLI", "Antigravity")
    private val installed = SharedTools.EnvToolStatus(
        environmentId = "debian", toolId = "codex", installed = true, path = null,
        compatible = true, version = "1.2.3", managedImport = false,
    )

    @Test fun onlyProvenNewerInstalledCliIsEligible() {
        assertEquals(
            CliUpdateNotice(codex, "1.2.3", "1.2.4"),
            confirmedCliUpdate(codex, installed, "1.2.4"),
        )
        assertNull(confirmedCliUpdate(codex, null, "1.2.4"))
        assertNull(confirmedCliUpdate(codex, installed.copy(installed = false), "1.2.4"))
        assertNull(confirmedCliUpdate(codex, installed.copy(compatible = false), "1.2.4"))
        assertNull(confirmedCliUpdate(codex, installed.copy(version = null), "1.2.4"))
        assertNull(confirmedCliUpdate(codex, installed.copy(version = "local-build"), "1.2.4"))
        assertNull(confirmedCliUpdate(codex, installed, null))
        assertNull(confirmedCliUpdate(codex, installed, "not comparable"))
        assertNull(confirmedCliUpdate(codex, installed, "v1.2.3"))
        assertNull(confirmedCliUpdate(codex, installed, "1.2.2"))
    }

    @Test fun groupsDifferentCliAndDoesNotRepeatTheSameRelease() {
        val codexUpdate = CliUpdateNotice(codex, "1.2.3", "1.2.4")
        val agyUpdate = CliUpdateNotice(agy, "1.2.3", "1.2.5")
        val available = listOf(codexUpdate, agyUpdate)
        assertEquals(available, unseenCliUpdates(available, emptyMap()))
        assertEquals(listOf(agyUpdate), unseenCliUpdates(available, mapOf("codex" to "v1.2.4")))
        assertEquals(emptyList<CliUpdateNotice>(), unseenCliUpdates(
            available, mapOf("codex" to "1.2.4", "agy" to "1.2.5"),
        ))
        val newer = codexUpdate.copy(latest = "1.2.6")
        assertEquals(listOf(newer), unseenCliUpdates(listOf(newer), mapOf("codex" to "1.2.4")))
    }
}
