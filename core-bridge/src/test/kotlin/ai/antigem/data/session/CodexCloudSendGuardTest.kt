package ai.antigem.data.session

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CodexCloudSendGuardTest {
    @Test
    fun codexCloudDraftAlignsWithAgyCloudWireContractAndPromotion() {
        val policy = RustProviderSessionPolicy.forProvider(ProviderId.CODEX)
        assertNull(policy.rejectCloudSendMessage)
        assertTrue(policy.attachComposerWorkspaceFields)
        assertTrue(policy.syncCloudSnapshotFromNativeExt)

        val draft = Conversation(
            id = "draft-cloud-1",
            title = "Cloud",
            agent = AgentKind.CODEX,
            workspaceUri = "/should/not/be/sent",
            cloudProjectId = "env-prod",
        )
        val params = draftCreateParams(
            provider = ProviderId.CODEX,
            selectedModel = "gpt-5.4",
            resolvedCwd = "/should/not/be/sent",
            providerId = null,
            focused = draft,
            text = "fix tests",
            attachments = emptyList(),
        )
        assertEquals(true, params["cloud"]?.jsonPrimitive?.booleanOrNull)
        assertEquals("env-prod", params["cloudProjectId"]?.jsonPrimitive?.content)
        assertNull(params["cwd"])

        val created = SessionSnapshot(
            key = SessionKey(ProviderId.CODEX, "default", "codex-cloud-1"),
            nativeExt = buildJsonObject {
                put("cloud", true)
                put("cloudProjectId", "env-prod")
            },
        )
        val promoted = promoteSessionDraft(created, ProviderId.CODEX, AgentKind.CODEX, draft, "gpt-5.4", "fix tests", null)
        assertEquals("env-prod", promoted.cloudProjectId)
        assertEquals("", promoted.workspaceUri)
        assertNull(promoted.workingDirectory)
    }
}
