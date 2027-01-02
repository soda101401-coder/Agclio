package com.agclio.data.session

import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.Conversation
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgyCloudSessionProjectionTest {
    private val project = "project-from-native"
    private val owner = AgyCloudOwnerV2("host", "app:linux:debian", 8, "work", "native-account-hash")
    private val key = SessionKey("work", ProviderId.AGY, "native-cloud-conversation")
    private val draft = Conversation(id = "agy-new-test", agent = AgentKind.AGY,
        cloudProjectId = project, workspaceUri = "file:///wrong-local", workingDirectory = "/wrong-local")

    @Test
    fun realCloudPresentedReceiptDoesNotBecomeLocalEvenWithLocalLookingPaths() {
        val meta = buildJsonObject {
            put("notifyUser", true)
            put("presentedFiles", kotlinx.serialization.json.Json.parseToJsonElement("""[{"path":"/work/result.pdf","name":"result.pdf"}]"""))
        }
        val row = SessionMessage(id = "step:3", role = "assistant", text = "Delivered", meta = meta)
        val snapshot = SessionSnapshot(
            key = key,
            canonicalMeta = SessionCanonicalMeta(providerPresentation = SessionProviderPresentation(cloud = true)),
            messages = listOf(row),
        )
        val receipt = snapshot.projectChatMessages().single().structuredBlocks.single() as com.agclio.domain.model.StructuredBlock.ArtifactDelivery
        assertTrue(receipt.agyCloudPresentation)
        assertEquals("/work/result.pdf", receipt.uri)
        assertEquals(ArtifactDeliveryRoute.AGY_CLOUD_REFERENCE, presentedDeliveryRoute(ProviderId.AGY, receipt, false, true))
        val local = snapshot.copy(
            canonicalMeta = SessionCanonicalMeta(providerPresentation = SessionProviderPresentation(cloud = false)),
        )
            .projectChatMessages().single().structuredBlocks.single() as com.agclio.domain.model.StructuredBlock.ArtifactDelivery
        assertEquals(false, local.agyCloudPresentation)
        assertEquals(ArtifactDeliveryRoute.LOCAL_WORKSPACE, presentedDeliveryRoute(ProviderId.AGY, local, false, true))
        assertEquals(ArtifactDeliveryRoute.AGY_REMOTE_REFERENCE, presentedDeliveryRoute(ProviderId.AGY, local, false, false))
        assertEquals(ArtifactDeliveryRoute.AGY_CLOUD_REFERENCE, presentedDeliveryRoute(ProviderId.AGY, local, true, true))
        assertEquals(ArtifactDeliveryRoute.NATIVE_RESOURCE, presentedDeliveryRoute(ProviderId.AGY,
            local.copy(nativeAttachment = com.agclio.domain.model.ChatAttachment(name = "real.pdf", path = "", rustResourceId = "a".repeat(64))), true, false))
        assertNull(presentedDeliveryRoute(ProviderId.DSH, local, false, false))
    }

    @Test
    fun cloudDraftUsesNativeProjectAndOwnerRatherThanLocalWorkingDirectory() {
        val params = draftCreateParams(ProviderId.AGY, "MODEL_NATIVE", "/wrong-local", null, draft, owner)
        assertEquals(JsonPrimitive(true), params["cloud"])
        assertEquals(JsonPrimitive(project), params["cloudProjectId"])
        assertEquals(SessionRuntimeJson.encodeToJsonElement(AgyCloudOwnerV2.serializer(), owner), params["cloudOwner"])
        assertNull(params["cwd"])
        assertNull(params["workspaceUri"])
        val local = draftCreateParams(ProviderId.AGY, "", "/real-local", null, draft.copy(cloudProjectId = null))
        assertNull(local["cloudProjectId"])
        assertNull(local["cloud"])
        assertEquals(JsonPrimitive("/real-local"), local["cwd"])
    }

    @Test
    fun explicitCloudWithUnknownProjectNeverBecomesDefaultLocalStart() {
        val params = draftCreateParams(ProviderId.AGY, "", "/wrong-local", null, draft.copy(cloudProjectId = ""), owner)
        assertEquals(JsonPrimitive(true), params["cloud"])
        assertEquals(JsonPrimitive(""), params["cloudProjectId"])
        assertNull(params["cwd"])
    }

    @Test
    fun nativeReceiptPromotesCloudDraftWithoutPreservingLocalPath() {
        val created = SessionSnapshot(
            key = key,
            canonicalMeta = SessionCanonicalMeta(
                providerPresentation = SessionProviderPresentation(
                    cloud = true,
                    cloudProjectId = project,
                    cloudAccount = owner.account,
                ),
            ),
        )
        val promoted = promoteSessionDraft(created, ProviderId.AGY, AgentKind.AGY, draft, "MODEL_NATIVE", "hello", null)
        assertEquals(key.conversationId, promoted.id)
        assertEquals(project, promoted.cloudProjectId)
        assertTrue(promoted.isCloud)
        assertEquals("", promoted.workspaceUri)
        assertNull(promoted.workingDirectory)
    }

    @Test
    fun nativeCloudHistoryAndUnknownProjectStayCloudAndPartialFramesDoNotClearIdentity() {
        val summary = SessionSummary(
            key = key,
            title = "Cloud",
            cwd = "/guest/cloud",
            canonicalMeta = SessionCanonicalMeta(
                providerPresentation = SessionProviderPresentation(cloud = true, cloudProjectId = project),
            ),
        )
        val conversation = summary.toConversation()
        assertTrue(conversation.isCloud)
        assertEquals(project, conversation.cloudProjectId)
        assertNull(conversation.workingDirectory)
        val unknown = summary.copy(
            canonicalMeta = SessionCanonicalMeta(providerPresentation = SessionProviderPresentation(cloud = true)),
        ).toConversation()
        assertTrue(unknown.isCloud)
        assertEquals("", unknown.cloudProjectId)
        assertNull(unknown.workingDirectory)
        val local = summary.copy(
            canonicalMeta = SessionCanonicalMeta(
                providerPresentation = SessionProviderPresentation(cloud = false, cloudProjectId = "unrelated"),
            ),
        ).toConversation()
        assertEquals(false, local.isCloud)
        assertEquals("/guest/cloud", local.workingDirectory)
        assertEquals(project, conversation.withAgyCloudSnapshot(SessionProviderPresentation()).cloudProjectId)
        assertEquals(project, conversation.withAgyCloudSnapshot(SessionProviderPresentation(cloud = true)).cloudProjectId)
    }
}
