package ai.antigem.data.agent.codex

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class CodexPermissionParamsTest {
    @Test fun namedProfileNeverCarriesLegacySandbox() {
        val mode = CodexPreferences.nativeMode("project-profile")
        for (forTurn in listOf(false, true)) {
            val params = buildJsonObject { CodexPreferences.putPermissionParams(this, mode, forTurn) }
            assertEquals(JsonPrimitive("project-profile"), params["permissions"])
            assertEquals(JsonPrimitive("on-request"), params["approvalPolicy"])
            assertFalse(params.containsKey("sandbox"))
            assertFalse(params.containsKey("sandboxPolicy"))
        }
    }
    @Test fun legacyModesRetainTheirContract() {
        for (mode in CodexPreferences.MODES) {
            val start = buildJsonObject { CodexPreferences.putPermissionParams(this, mode, false) }
            val turn = buildJsonObject { CodexPreferences.putPermissionParams(this, mode, true) }
            assertFalse(start.containsKey("permissions"))
            assertFalse(turn.containsKey("permissions"))
            assertEquals(JsonPrimitive(CodexPreferences.sandboxMode(mode)), start["sandbox"])
            assertEquals(CodexPreferences.sandboxPolicy(mode), turn["sandboxPolicy"])
        }
    }
}
