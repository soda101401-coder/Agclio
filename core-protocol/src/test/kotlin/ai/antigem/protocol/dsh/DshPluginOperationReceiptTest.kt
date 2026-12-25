package ai.antigem.protocol.dsh

import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DshPluginOperationReceiptTest {
    private fun decode(value: String): DshPluginOperationResult {
        val envelope = """{"type":"server-response","result":{"ok":true,"value":$value}}"""
        return DshExtensionsProtocol.decodePluginOperationResult(
            DshProtocol.json.parseToJsonElement(envelope).jsonObject["result"]!!.jsonObject["value"]!!
        )
    }

    @Test
    fun nativeNoOpCanStillBeApplied() {
        assertTrue(decode("""{"changed":false,"application":"applied","stage":"enable","target":"demo"}""").applied)
    }

    @Test
    fun nativeFailurePreservesItsDiagnostic() {
        val receipt = decode(
            """{"changed":true,"application":"failed","stage":"enable","target":"demo",
                "error":{"code":"operation-error","diagnostic":"Host could not load bundle"}}"""
        )
        assertFalse(receipt.applied)
        assertEquals("operation-error", receipt.errorCode)
        assertEquals("Host could not load bundle", receipt.errorMessage)
    }

    @Test
    fun transportSuccessDoesNotConfirmCancelledOverriddenOrUnknownApplication() {
        for (state in listOf("cancelled", "overridden", "future-state")) {
            assertFalse(state, decode("""{"changed":true,"application":"$state","stage":"install","target":"demo"}""").applied)
        }
    }

    @Test
    fun nativePersistedChangeReportsThatEngineRestartIsRequired() {
        val receipt = decode(
            """{"changed":true,"application":"restart-required","restartReason":"no-hmr",
                "stage":"enable","target":"demo"}"""
        )
        assertTrue(receipt.applied)
        assertTrue(receipt.restartRequired)
        assertEquals("no-hmr", receipt.restartReason)
    }

    @Test
    fun updateRestoringPreviousVersionDoesNotConfirmTargetUpgrade() {
        val receipt = decode(
            """{"from":"1.0.0","to":"2.0.0","step":"install",
                "result":{"changed":false,"application":"failed","stage":"install","target":"demo@2.0.0",
                    "error":{"code":"operation-error","diagnostic":"Target install failed"}},
                "restore":{"changed":true,"application":"applied","stage":"install","target":"demo@1.0.0"}}"""
        )
        assertFalse(receipt.applied)
        assertEquals("Target install failed", receipt.errorMessage)
    }

    @Test
    fun updateRetainsTargetRestartEvenWithoutRestore() {
        val receipt = decode(
            """{"from":"1.0.0","to":"2.0.0","step":"install",
                "result":{"changed":true,"application":"restart-required","restartReason":"package-moved",
                    "stage":"install","target":"demo@2.0.0"}}"""
        )
        assertTrue(receipt.applied)
        assertTrue(receipt.restartRequired)
        assertEquals("package-moved", receipt.restartReason)
    }

    @Test
    fun existingLegacyOutcomesRemainCompatible() {
        assertTrue(decode("""{"status":"OK"}""").applied)
        assertFalse(decode("""{"applied":false}""").applied)
        assertFalse(decode("""{"error":{"code":"denied","message":"Refused"}}""").applied)
        assertTrue(decode("""{"applied":true,"restart":{"reason":"legacy"}}""").restartRequired)
        assertTrue(decode("null").applied)
    }
}
