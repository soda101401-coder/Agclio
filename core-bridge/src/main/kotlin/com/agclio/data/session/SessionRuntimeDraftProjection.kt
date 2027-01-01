package com.agclio.data.session

import com.agclio.data.agent.updateFocusedConversation
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.Conversation
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put

internal fun RustAgentChatBackend.DraftControlSelection.forModel(modelId: String): Map<String, JsonElement> =
    choices.filterValues { if (it.modelControl) it.id == modelId else !it.modelScoped || it.modelId == modelId }
        .mapValues { it.value.wireValue }

/** Ownership follows the concrete runtime directory, not its Android/guest spelling.
 * The caller must first establish the same runtime; never equate paths by basename. */
internal fun matchesDraftControlCwd(
    requested: String?, runtimeCwd: String?, confirmed: String?,
): Boolean = requested == confirmed || (runtimeCwd != null && runtimeCwd == confirmed)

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

}

// Immediate display seed mirrors Rust's automatic_title_seed; native and user titles remain authoritative.
internal fun automaticTitleSeed(raw: String): String {
    val line = raw.lineSequence().map(String::trim).firstOrNull(String::isNotEmpty).orEmpty()
    val clean = buildString(line.length) {
        var pendingSpace = false
        for (ch in line) {
            if (ch.isWhitespace()) {
                if (isNotEmpty()) pendingSpace = true
            } else {
                if (pendingSpace) {
                    append(' ')
                    pendingSpace = false
                }
                append(ch)
            }
        }
    }
    val points = clean.codePoints().toArray()
    val cjk = points.any { it in 0x3400..0x9fff || it in 0x3040..0x30ff || it in 0xac00..0xd7af || it in 0x20000..0x323af }
    fun asciiAlnum(value: Int) = value in 48..57 || value in 65..90 || value in 97..122
    if (cjk) {
        val title = StringBuilder()
        for ((index, point) in points.withIndex()) {
            if (index >= 12 && !(asciiAlnum(point) && asciiAlnum(points[index - 1]))) break
            if (index >= 36) break
            title.appendCodePoint(point)
        }
        return title.toString().trimEnd()
    }
    val title = StringBuilder()
    for (word in clean.split(' ').filter(String::isNotEmpty).take(4)) {
        val wordPoints = word.codePoints().toArray()
        val nextLength = title.codePointCount(0, title.length) + (if (title.isEmpty()) 0 else 1) + wordPoints.size
        if (title.isNotEmpty() && nextLength > 24) break
        if (title.isNotEmpty()) title.append(' ')
        wordPoints.take(36).forEach(title::appendCodePoint)
    }
    return title.toString()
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
    val cloudProject = if (provider == ProviderId.AGY || provider == ProviderId.CODEX) created.canonicalCloudProjectId() else null
    return Conversation(
        id = created.key.conversationId,
        title = automaticTitleSeed(com.agclio.data.remote.PromptExpansion.cleanTitle(text)).ifEmpty { attachmentName?.takeIf(String::isNotBlank) ?: "Conversation" },
        modelId = modelId,
        sessionId = created.key.conversationId,
        agent = kind,
        workspaceUri = if (cloudProject != null) "" else focused?.workspaceUri?.takeIf(String::isNotBlank).orEmpty(),
        workingDirectory = if (cloudProject != null) null else created.canonicalMeta.cwd?.takeIf(String::isNotBlank) ?: focused?.workingDirectory,
        cloudProjectId = cloudProject,
        acpProvider = if (provider == ProviderId.ACP) focused?.acpProvider ?: "acp" else null,
    )
}

internal fun turnConfigParams(modelId: String): JsonObject = buildJsonObject {
    if (modelId.isNotBlank()) put("model", modelId)
}

internal fun newSessionDraft(
    id: String,
    provider: ProviderId,
    kind: AgentKind,
    workspace: String,
    modelId: String,
    acpProvider: String?,
): Conversation {
    val cleanWorkspace = workspace.trim()
    return Conversation(
        id = id,
        title = "New Chat",
        modelId = modelId,
        sessionId = id,
        agent = kind,
        workspaceUri = com.agclio.data.local.RustPublicServices.workspaceIdentityUri(cleanWorkspace),
        workingDirectory = cleanWorkspace.removePrefix("file://").takeIf { it.isNotBlank() },
        acpProvider = if (provider == ProviderId.ACP) acpProvider ?: "acp" else null,
    )
}

internal fun unresolvedSessionConversation(id: String, provider: ProviderId, kind: AgentKind): Conversation =
    Conversation(
        id = id,
        title = "Conversation",
        sessionId = id,
        agent = kind,
        acpProvider = if (provider == ProviderId.ACP) "acp" else null,
    )

internal fun Conversation.withDraftWorkspace(workspace: String): Conversation {
    val cwd = workspace.removePrefix("file://")
    return copy(
        workspaceUri = com.agclio.data.local.RustPublicServices.workspaceIdentityUri(workspace),
        workingDirectory = cwd,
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

/** Empty project ID is a native cloud session whose project is not yet known, not a local workspace. */
internal fun SessionSnapshot.canonicalCloudProjectId(): String? {
    val presentation = canonicalMeta.providerPresentation ?: return null
    if (presentation.cloud != true) return null
    return presentation.cloudProjectId.orEmpty()
}

/** Apply only a native cloud/local declaration from Rust presentation. A partial frame must not drop existing cloud identity. */
internal fun Conversation.withAgyCloudSnapshot(presentation: SessionProviderPresentation?): Conversation {
    val cloud = presentation?.cloud ?: return this
    if (!cloud) return copy(cloudProjectId = null)
    val project = presentation.cloudProjectId.orEmpty()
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

fun RustAgentChatBackend.selectDraftCodexCloudEnvironment(envId: String?): Boolean {
    val current = currentConversation.value ?: return false
    if (provider != ProviderId.CODEX || current.toProviderId() != provider || !isDraft(current.id) || current.readOnly) return false
    val normalized = envId?.trim()?.ifBlank { "asenvcfg_base" }
    store.currentConversation.updateFocusedConversation(current.id) {
        if (normalized == null) it.copy(cloudProjectId = null)
        else it.copy(cloudProjectId = normalized, workspaceUri = "", workingDirectory = null)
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
