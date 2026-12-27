package ai.antigem.data.session

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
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
    private val nativeCloud = buildJsonObject {
        put("cloud", true)
        put("cloudProjectId", project)
        put("cloudEnvironmentId", "native-cloud-environment")
        put("cloudAccount", owner.account)
    }

    @Test
    fun cloudDraftUsesNativeProjectAndOwnerRatherThanLocalWorkingDirectory() {
        val params = draftCreateParams(ProviderId.AGY, "MODEL_NATIVE", "/wrong-local", null, draft, "hello", emptyList(), owner)
        assertEquals(JsonPrimitive(true), params["cloud"])
        assertEquals(JsonPrimitive(project), params["cloudProjectId"])
        assertEquals(SessionRuntimeJson.encodeToJsonElement(AgyCloudOwnerV2.serializer(), owner), params["cloudOwner"])
        assertNull(params["cwd"])
        assertNull(params["workspaceUri"])
        val local = draftCreateParams(ProviderId.AGY, "", "/real-local", null, draft.copy(cloudProjectId = null), "", emptyList())
        assertNull(local["cloudProjectId"])
        assertNull(local["cloud"])
        assertEquals(JsonPrimitive("/real-local"), local["cwd"])
    }

    @Test
    fun explicitCloudWithUnknownProjectNeverBecomesDefaultLocalStart() {
        val params = draftCreateParams(ProviderId.AGY, "", "/wrong-local", null, draft.copy(cloudProjectId = ""), "", emptyList(), owner)
        assertEquals(JsonPrimitive(true), params["cloud"])
        assertEquals(JsonPrimitive(""), params["cloudProjectId"])
        assertNull(params["cwd"])
    }

    @Test
    fun nativeReceiptPromotesCloudDraftWithoutPreservingLocalPath() {
        val created = SessionSnapshot(key = key, nativeExt = nativeCloud)
        val promoted = promoteSessionDraft(created, ProviderId.AGY, AgentKind.AGY, draft, "MODEL_NATIVE", "hello", null)
        assertEquals(key.conversationId, promoted.id)
        assertEquals(project, promoted.cloudProjectId)
        assertTrue(promoted.isCloud)
        assertEquals("", promoted.workspaceUri)
        assertNull(promoted.workingDirectory)
    }

    @Test
    fun nativeCloudHistoryAndUnknownProjectStayCloudAndPartialFramesDoNotClearIdentity() {
        val summary = SessionSummary(key = key, title = "Cloud", cwd = "/guest/cloud", nativeExt = nativeCloud)
        val conversation = summary.toConversation()
        assertTrue(conversation.isCloud)
        assertEquals(project, conversation.cloudProjectId)
        assertNull(conversation.workingDirectory)
        val unknown = summary.copy(nativeExt = buildJsonObject { put("cloud", true) }).toConversation()
        assertTrue(unknown.isCloud)
        assertEquals("", unknown.cloudProjectId)
        assertNull(unknown.workingDirectory)
        val local = summary.copy(nativeExt = buildJsonObject { put("cloud", false); put("cloudProjectId", "unrelated") }).toConversation()
        assertEquals(false, local.isCloud)
        assertEquals("/guest/cloud", local.workingDirectory)
        assertEquals(project, conversation.withAgyCloudSnapshot(buildJsonObject {}).cloudProjectId)
        assertEquals(project, conversation.withAgyCloudSnapshot(buildJsonObject { put("cloud", true) }).cloudProjectId)
    }
}
