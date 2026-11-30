package ai.antigem.data.agent.codex

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class CodexEffectivePermissionTest {
    @Test fun startResponseUsesNativeProfileAndLegacySandbox() {
        val raw = Json.parseToJsonElement("""{"activePermissionProfile":{"id":":workspace","extends":null},"approvalPolicy":"on-request","sandbox":{"type":"workspaceWrite"}}""").jsonObject
        assertEquals(CodexEffectivePermission("thread", ":workspace", "on-request", "workspaceWrite"),
            CodexEffectivePermission.parse("thread", raw, false))
    }

    @Test fun settingsEventUsesSandboxPolicyAndGranularApproval() {
        val raw = Json.parseToJsonElement("""{"activePermissionProfile":null,"approvalPolicy":{"granular":{}},"sandboxPolicy":{"type":"readOnly"}}""").jsonObject
        assertEquals(CodexEffectivePermission("thread", null, "granular", "readOnly"),
            CodexEffectivePermission.parse("thread", raw, true))
    }

    @Test fun absentFieldsAreNotDefaulted() {
        assertNull(CodexEffectivePermission.parse("thread", Json.parseToJsonElement("{}").jsonObject, false))
        assertNull(CodexEffectivePermission.parse("thread", null, true))
    }
}
