package ai.antigem.data.session

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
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
    openCodeDraft: JsonObject?,
    resolvedCwd: String?,
    providerId: String?,
    focused: Conversation?,
    text: String,
    attachments: List<SessionAttachment>,
): JsonObject = buildJsonObject {
    if (selectedModel.isNotBlank()) put("model", selectedModel)
    openCodeDraft?.forEach { (id, value) -> put(id, value) }
    resolvedCwd?.let { put("cwd", it) }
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
    return Conversation(
        id = created.key.conversationId,
        title = text.ifEmpty { attachmentName ?: provider.wire }.take(40),
        modelId = modelId,
        sessionId = created.key.conversationId,
        agent = kind,
        workspaceUri = focused?.workspaceUri?.takeIf(String::isNotBlank) ?: createdCwd.orEmpty(),
        workingDirectory = createdCwd ?: focused?.workingDirectory,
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
