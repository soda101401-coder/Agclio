package ai.antigem.data.session

import ai.antigem.domain.model.AgentKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Voice requires a real native conversation even before the first text turn.
 * Share First Send's draft creation claim and promote only the Rust receipt.
 */
suspend fun RustAgentChatBackend.prepareAgyVoiceConversation(
    id: String,
    runtimeId: String?,
    onCreated: (String) -> Unit,
): String {
    val draft = checkNotNull(currentConversation.value?.takeIf {
        it.id == id && it.agent == AgentKind.AGY && !it.isCloud && it.acpProvider == null
    }) { "The original AGY voice conversation is no longer active." }
    if (!isDraft(id)) return id
    check(claimDraftNativeCreation(id)) { "The AGY voice conversation is already being created." }
    try {
        val route = currentRoute()
        val owner = checkNotNull(draftControlOwner(id))
        check(owner.runtimeId == runtimeId && provider == ProviderId.AGY) { "The original AGY runtime changed." }
        val model = selectedModelId.value
        val selection = draftControlSelection.value?.takeIf { it.owner == owner }
        val params = draftCreateParams(provider, model, owner.cwd, null, draft)
            .withDraftNativeControls(selection?.forModel(model).orEmpty())
        val headers = sessionCommandHeaders(id).filterKeys {
            !it.equals(AgclioSessionClient.INSTANCE_ID_HEADER, ignoreCase = true)
        }
        fun current(): Boolean {
            val currentOwner = draftControlOwner(id) ?: return false
            return isCurrentRoute(route) && currentConversation.value == draft && isDraft(id) &&
                currentOwner.runtimeId == owner.runtimeId && currentOwner.profile == owner.profile &&
                (owner.accountBinding == null || currentOwner.accountBinding == owner.accountBinding) &&
                selectedModelId.value == model
        }
        check(current()) { "The original AGY voice conversation changed." }
        val created = client.createSession(route.profile, provider, params, headers, runtimeId)
            .getOrThrow()
        check(created.key.profile == route.profile && created.key.provider == provider &&
            created.key.conversationId.isNotBlank() && created.key.conversationId != id &&
            created.canonicalMeta.runtimeId == runtimeId) { "AGY did not confirm the native voice conversation." }
        return withContext(Dispatchers.Main.immediate) {
            check(current()) { "The original AGY voice conversation changed." }
            val nativeId = created.key.conversationId
            onCreated(nativeId)
            draftId = null
            val focus = selectFocus(created.key, route)
            store.currentConversation.value = promoteSessionDraft(
                created, provider, kind, draft, model, "", null
            )
            attachStream(focus)
            applySnapshot(created)
            nativeId
        }
    } finally {
        releaseDraftNativeCreation(id)
    }
}

/** Accept a different Cascade only when the current authenticated native call moved to it. */
suspend fun RustAgentChatBackend.followAgyVoiceConversation(
    from: String,
    to: String,
    mayBind: () -> Boolean,
    onBound: (String) -> Unit,
): Boolean {
    val original = currentConversation.value?.takeIf {
        it.id == from && it.agent == AgentKind.AGY && !it.isCloud && it.acpProvider == null
    } ?: return false
    if (to.isBlank() || provider != ProviderId.AGY || isDraft(from)) return false
    val route = currentRoute()
    val runtime = sessionRuntimeId(from)
    fun current(): Boolean {
        val focused = currentConversation.value
        return mayBind() && isCurrentRoute(route) && focused != null && focused.id == original.id &&
            focused.agent == AgentKind.AGY && !focused.isCloud && focused.acpProvider == null &&
            focused.workspaceUri == original.workspaceUri
    }
    if (from == to) return current()
    if (!current()) return false
    val key = SessionKey(route.profile, provider, to)
    val snapshot = client.resumeSession(
        key, buildJsonObject { runtime?.let { put("runtimeId", it) } },
        sessionCommandHeaders(from, start = false),
    ).getOrThrow()
    check(snapshot.key == key && snapshot.canonicalMeta.runtimeId == runtime &&
        snapshot.nativeExt.agyCloudProjectId() == null) { "AGY voice conversation owner changed." }
    return withContext(Dispatchers.Main.immediate) {
        if (!current()) return@withContext false
        onBound(to)
        val focus = selectFocus(key, route)
        store.currentConversation.value = promoteSessionDraft(
            snapshot, provider, kind, original, selectedModelId.value, "", null
        )
        attachStream(focus)
        applySnapshot(snapshot)
        true
    }
}
