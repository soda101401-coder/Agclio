package com.agclio.data.session

import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.Conversation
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
        )
        assertEquals(true, params["cloud"]?.jsonPrimitive?.booleanOrNull)
        assertEquals("env-prod", params["cloudProjectId"]?.jsonPrimitive?.content)
        assertNull(params["cwd"])

        val created = SessionSnapshot(
            key = SessionKey(profile = "default", provider = ProviderId.CODEX, conversationId = "codex-cloud-1"),
            nativeExt = buildJsonObject {
                put("cloud", true)
                put("cloudProjectId", "env-prod")
            },
            canonicalMeta = SessionCanonicalMeta(
                providerPresentation = SessionProviderPresentation(cloud = true, cloudProjectId = "env-prod"),
            ),
        )
        val promoted = promoteSessionDraft(created, ProviderId.CODEX, AgentKind.CODEX, draft, "gpt-5.4", "fix tests", null)
        assertEquals("env-prod", promoted.cloudProjectId)
        assertEquals("", promoted.workspaceUri)
        assertNull(promoted.workingDirectory)

        // Raw provider fields are compatibility input, not canonical owner evidence.
        assertNull(created.copy(canonicalMeta = SessionCanonicalMeta()).canonicalCloudProjectId())
        assertNull(created.copy(canonicalMeta = SessionCanonicalMeta(
            providerPresentation = SessionProviderPresentation(cloud = false, cloudProjectId = "env-prod"),
        )).canonicalCloudProjectId())
        assertEquals("", created.copy(canonicalMeta = SessionCanonicalMeta(
            providerPresentation = SessionProviderPresentation(cloud = true),
        )).canonicalCloudProjectId())
    }
}
