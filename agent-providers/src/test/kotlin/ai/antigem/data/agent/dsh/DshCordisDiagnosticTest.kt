package ai.antigem.data.agent.dsh

import ai.antigem.data.agent.RuntimeFailureJournal
import ai.antigem.data.agent.RuntimeFailureStage
import org.junit.Assert.*
import org.junit.Test

class DshCordisDiagnosticTest {
    private val journal = RuntimeFailureJournal()
    @Test fun missingCordisHostServiceIsClassifiedWithoutCopyingTheNativeError() {
        val raw = "[agent-preset/invalid] tool-cordis (@deepseek-ai/dsh-tool-cordis): waiting for cordisInspect /private/secret"
        journal.recordDshFailure("a", raw, "prepare", stage = RuntimeFailureStage.SEND)
        val failure = journal.entries.value.getValue("a")
        assertEquals(RuntimeFailureStage.SEND, failure.stage)
        assertEquals("CORDIS_INSPECT", failure.code)
        assertFalse(failure.toString().contains("/private/secret"))
    }

    @Test fun unrelatedPresetErrorsAreNotMislabeledAsTheCordisDependency() {
        val raw = "[agent-preset/invalid] tool-cordis (@deepseek-ai/dsh-tool-cordis): already registered"
        journal.recordDshFailure("a", raw, "prepare", stage = RuntimeFailureStage.SEND)
        assertEquals("UNKNOWN", journal.entries.value.getValue("a").code)
    }
}
