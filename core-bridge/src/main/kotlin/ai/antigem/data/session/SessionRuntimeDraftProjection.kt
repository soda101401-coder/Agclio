package ai.antigem.data.session

import ai.antigem.data.agent.updateFocusedConversation
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put

/** Preserve scoped native option IDs and their JSON types until the Rust driver installs them. */
internal fun JsonObject.withDraftNativeControls(values: Map<String, JsonElement>): JsonObject =
    if (values.isEmpty()) this else JsonObject(this + ("agclioDraftControls" to JsonObject(values)))

/** ACP preview negotiates real options; the first actual create adopts the same native session. */
internal fun JsonObject.withAcpDraftReceipt(draftId: String, preview: Boolean): JsonObject =
    JsonObject(this + ("agclioAcpDraft" to buildJsonObject {
        put("id", draftId)
        put("preview", preview)
    }))

/** Explicitly abandon an unsubmitted preview within the original route, never on panel close. */
internal fun JsonObject.withAcpDraftRelease(draftId: String): JsonObject =
    JsonObject(this + ("agclioAcpDraft" to buildJsonObject {
        put("id", draftId)
        put("preview", true)
        put("discard", true)
    }))

internal fun draftCreateParams(
    provider: ProviderId,
    selectedModel: String,
    resolvedCwd: String?,
    providerId: String?,
    focused: Conversation?,
    text: String,
    attachments: List<SessionAttachment>,
    cloudOwner: AgyCloudOwnerV2? = null,
): JsonObject = buildJsonObject {
    if (selectedModel.isNotBlank()) put("model", selectedModel)
    val cloudProject = focused?.cloudProjectId?.takeIf { provider == ProviderId.AGY || provider == ProviderId.CODEX }
    if (cloudProject != null) {
        put("cloud", true)
        put("cloudProjectId", cloudProject)
        if (provider == ProviderId.AGY) cloudOwner?.let { put("cloudOwner", SessionRuntimeJson.encodeToJsonElement(it)) }
    } else resolvedCwd?.let { put("cwd", it) }
    if (provider == ProviderId.ACP) {
        providerId?.let { put("providerId", it) }
    }
    if (provider == ProviderId.PASEO) {
        focused?.paseoProvider?.takeIf(String::isNotBlank)?.let { put("provider", it) }
        focused?.paseoWorkspaceId?.takeIf(String::isNotBlank)?.let { put("workspaceId", it) }
        if (text.isNotEmpty()) put("initialPrompt", text)
        if (attachments.isNotEmpty()) put("attachments", SessionRuntimeJson.encodeToJsonElement(attachments))
    }
}

internal fun promoteSessionDraft(
    created: SessionSnapshot,
    provider: ProviderId,
    kind: AgentKind,
    focused: Conversation?,
    modelId: String,
    text: String,
    attachmentName: String?,
): Conversation {
    val paseoMetadata = (created.nativeExt as? JsonObject)?.takeIf { provider == ProviderId.PASEO }
    val createdCwd = (paseoMetadata?.get("cwd") as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
    val createdWorkspace = (paseoMetadata?.get("workspaceId") as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
    val cloudProject = if (provider == ProviderId.AGY || provider == ProviderId.CODEX) created.nativeExt.agyCloudProjectId() else null
    return Conversation(
        id = created.key.conversationId,
        title = text.ifEmpty { attachmentName ?: provider.wire }.take(40),
        modelId = modelId,
        sessionId = created.key.conversationId,
        agent = kind,
        workspaceUri = if (cloudProject != null) "" else focused?.workspaceUri?.takeIf(String::isNotBlank) ?: createdCwd.orEmpty(),
        workingDirectory = if (cloudProject != null) null else createdCwd ?: focused?.workingDirectory,
        cloudProjectId = cloudProject,
        paseo = provider == ProviderId.PASEO,
        paseoProvider = if (provider == ProviderId.PASEO) focused?.paseoProvider else null,
        paseoWorkspaceId = if (provider == ProviderId.PASEO) createdWorkspace ?: focused?.paseoWorkspaceId else null,
        acpProvider = if (provider == ProviderId.ACP) focused?.acpProvider ?: "acp" else null,
    )
}

internal fun turnConfigParams(
    provider: ProviderId,
    modelId: String,
    paseoTurnBehavior: String?,
    deliveryMode: String? = null,
): JsonObject =
    buildJsonObject {
        if (modelId.isNotBlank()) put("model", modelId)
        if (provider == ProviderId.PASEO) {
            val behavior = paseoTurnBehavior?.takeIf(String::isNotBlank)
                ?: deliveryMode?.takeIf { it == "steer" || it == "queue" }
            behavior?.let { put("activeTurnBehavior", it) }
        }
    }

internal fun newSessionDraft(
    id: String,
    provider: ProviderId,
    kind: AgentKind,
    workspace: String,
    modelId: String,
    acpProvider: String?,
    paseoProvider: String?,
    paseoWorkspaceId: String?,
): Conversation {
    val cleanWorkspace = workspace.trim()
    return Conversation(
        id = id,
        title = "New Chat",
        modelId = modelId,
        sessionId = id,
        agent = kind,
        workspaceUri = cleanWorkspace,
        workingDirectory = cleanWorkspace.removePrefix("file://").takeIf { it.isNotBlank() },
        paseo = provider == ProviderId.PASEO,
        paseoProvider = if (provider == ProviderId.PASEO) paseoProvider else null,
        paseoWorkspaceId = if (provider == ProviderId.PASEO) paseoWorkspaceId else null,
        acpProvider = if (provider == ProviderId.ACP) acpProvider ?: "acp" else null,
    )
}

internal fun unresolvedSessionConversation(id: String, provider: ProviderId, kind: AgentKind): Conversation =
    Conversation(
        id = id,
        title = provider.wire,
        sessionId = id,
        agent = kind,
        paseo = provider == ProviderId.PASEO,
        acpProvider = if (provider == ProviderId.ACP) "acp" else null,
    )

internal fun Conversation.withDraftWorkspace(workspace: String): Conversation {
    val cwd = workspace.removePrefix("file://")
    return copy(
        workspaceUri = workspace,
        workingDirectory = cwd,
        paseoWorkspaceId = if (workingDirectory == cwd) paseoWorkspaceId else null,
    )
}

internal fun claudeTurnParams(
    target: Conversation?,
    modelId: String?,
    options: Map<String, String>,
): JsonObject = buildJsonObject {
    (target?.workingDirectory ?: target?.workspaceUri?.removePrefix("file://"))
        ?.takeIf(String::isNotBlank)?.let { put("cwd", it) }
    modelId?.takeIf(String::isNotBlank)?.let { put("model", it) }
    options.forEach { (id, value) -> put(id, value) }
}

/** Empty project ID is a native cloud session whose project is not yet known, not a local workspace. */
internal fun JsonElement.agyCloudProjectId(): String? {
    val ext = this as? JsonObject ?: return null
    if ((ext["cloud"] as? JsonPrimitive)?.booleanOrNull != true) return null
    return (ext["cloudProjectId"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull.orEmpty()
}

/** Apply only a native cloud/local declaration. A partial frame must not drop the existing cloud identity. */
internal fun Conversation.withAgyCloudSnapshot(ext: JsonElement): Conversation {
    val cloud = ((ext as? JsonObject)?.get("cloud") as? JsonPrimitive)?.booleanOrNull ?: return this
    if (!cloud) return copy(cloudProjectId = null)
    val project = ext.agyCloudProjectId().orEmpty()
    return copy(cloudProjectId = project.ifBlank { cloudProjectId.orEmpty() }, workspaceUri = "", workingDirectory = null)
}

/** Retain the selected native project owner only as the pending draft's dispatch receipt. */
fun RustAgentChatBackend.selectDraftAgyCloudProject(
    projectId: String?,
    nativeOwner: AgyCloudOwnerV2? = RustBridgeControlStore.currentAgyCloudOwner(),
): Boolean {
    val current = currentConversation.value ?: return false
    if (provider != ProviderId.AGY || current.toProviderId() != provider || !isDraft(current.id) || current.readOnly) return false
    val owner = if (projectId == null) null else {
        if (projectId.isBlank()) return false
        nativeOwner ?: return false
    }
    agyCloudDraftOwner = owner?.let { current.id to it }
    store.currentConversation.updateFocusedConversation(current.id) {
        if (projectId == null) it.copy(cloudProjectId = null)
        else it.copy(cloudProjectId = projectId, workspaceUri = "", workingDirectory = null)
    }
    return true
}

internal fun RustAgentChatBackend.draftAgyCloudOwner(conversation: Conversation?): AgyCloudOwnerV2? =
    agyCloudDraftOwner?.takeIf { conversation?.isCloud == true && conversation.id == it.first }?.second

internal fun Conversation?.agyCloudControlScope(): String? =
    this?.cloudProjectId?.let { "agy-cloud:$it" }

/** Only the selected Cloud's existing Hub transport is used; its workspace stays in the native cloud. */
fun RustAgentChatBackend.draftCloudTransportRuntimeId(id: String): String? =
    currentConversation.value?.takeIf { it.id == id && isDraft(id) }?.let { draftAgyCloudOwner(it) }?.runtimeId

/** Identity of the user's frozen Cloud draft selection, not the live project list or a local Hub port. */
fun RustAgentChatBackend.draftCloudDispatchScope(id: String): String? =
    currentConversation.value?.takeIf { it.id == id && isDraft(id) }
        ?.let { draftAgyCloudOwner(it) }
        ?.let { "${it.profile}:${it.runtimeId}:${it.account}" }
