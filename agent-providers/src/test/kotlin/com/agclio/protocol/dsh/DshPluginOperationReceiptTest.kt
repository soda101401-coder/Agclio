package com.agclio.protocol.dsh

import kotlinx.serialization.json.JsonNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Android consumes Rust's confirmed projection; native ChangeResult normalization is tested in Rust. */
class DshPluginOperationReceiptTest {
    private fun decode(value: String): DshPluginOperationResult =
        DshExtensionsProtocol.decodePluginOperationResult(DshProtocol.json.parseToJsonElement(value))

    @Test fun consumesConfirmedAppliedOutcome() {
        assertTrue(decode("""{"applied":true,"restartRequired":false}""").applied)
    }

    @Test fun preservesFailureAndRestartReceipt() {
        val failed = decode("""{"applied":false,"errorCode":"operation-error","errorMessage":"Host could not load bundle"}""")
        assertFalse(failed.applied)
        assertEquals("operation-error", failed.errorCode)
        assertEquals("Host could not load bundle", failed.errorMessage)
        val restart = decode("""{"applied":true,"restartRequired":true,"restartReason":"no-hmr"}""")
        assertTrue(restart.applied)
        assertTrue(restart.restartRequired)
        assertEquals("no-hmr", restart.restartReason)
    }

    @Test fun missingRustProjectionCannotConfirmWrite() {
        assertFalse(DshExtensionsProtocol.decodePluginOperationResult(JsonNull).applied)
        assertFalse(decode("""{"application":"applied"}""").applied)
        assertFalse(decode("{}").applied)
    }
}
