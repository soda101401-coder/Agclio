package com.agclio.data.session

import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.Conversation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Provider-native voice follows the same session, not mutable title/run-state projections. */
fun nativeVoiceConversationMatches(original: Conversation, current: Conversation?, draft: Boolean): Boolean =
    current != null && current.id == original.id && current.agent == original.agent &&
        !current.isCloud && !current.readOnly && current.acpProvider == null &&
        (!draft || (current.workspaceUri == original.workspaceUri && current.workingDirectory == original.workingDirectory))

/** Voice needs a real session before the first text turn. Share First Send's creation claim. */
suspend fun RustAgentChatBackend.prepareAgyVoiceConversation(
    id: String,
    runtimeId: String?,
    onCreated: (String) -> Unit,
): String = prepareNativeVoiceConversation(id, runtimeId, ProviderId.AGY, { true }, onCreated)

suspend fun RustAgentChatBackend.prepareCodexVoiceConversation(
    id: String,
    runtimeId: String,
    mayBind: () -> Boolean,
    onCreated: (String) -> Unit,
): String = prepareNativeVoiceConversation(id, runtimeId, ProviderId.CODEX, mayBind, onCreated)

private suspend fun RustAgentChatBackend.prepareNativeVoiceConversation(
    id: String,
    runtimeId: String?,
    expectedProvider: ProviderId,
    mayBind: () -> Boolean,
    onCreated: (String) -> Unit,
): String {
    val original = checkNotNull(currentConversation.value?.takeIf {
        it.id == id && it.agent == kind && !it.isCloud && !it.readOnly && it.acpProvider == null
    }) { "The original voice conversation is no longer active." }
    check(provider == expectedProvider && mayBind()) { "The original voice conversation is no longer active." }
    if (!isDraft(id)) return id
    check(claimDraftNativeCreation(id)) { "The voice conversation is already being created." }
    try {
        val route = currentRoute()
        val owner = checkNotNull(draftControlOwner(id))
        check(owner.runtimeId == runtimeId) { "The original voice runtime changed." }
        val model = selectedModelId.value
        val selection = draftControlSelection.value?.takeIf { it.owner == owner }
        val params = draftCreateParams(provider, model, owner.cwd, null, original)
            .withDraftNativeControls(selection?.forModel(model).orEmpty())
        val headers = sessionCommandHeaders(id).filterKeys {
            !it.equals(AgclioSessionClient.INSTANCE_ID_HEADER, ignoreCase = true)
        }
        fun current(): Boolean {
            val currentOwner = draftControlOwner(id) ?: return false
            return mayBind() && isCurrentRoute(route) &&
                nativeVoiceConversationMatches(original, currentConversation.value, draft = true) && isDraft(id) &&
                owner.copy(
                    host = owner.host.copy(generation = owner.host.generation ?: currentOwner.host.generation),
                    accountBinding = owner.accountBinding ?: currentOwner.accountBinding,
                ) == currentOwner && selectedModelId.value == model
        }
        check(current()) { "The original voice conversation changed." }
        val created = client.createSession(route.profile, provider, params, headers, runtimeId).getOrThrow()
        check(created.key.profile == route.profile && created.key.provider == provider &&
            created.key.conversationId.isNotBlank() && created.key.conversationId != id &&
            created.canonicalMeta.runtimeId == runtimeId) { "Native voice creation did not confirm the conversation owner." }
        return withContext(Dispatchers.Main.immediate) {
            val nativeId = created.key.conversationId
            val promoted = promoteSessionDraft(created, provider, kind, original, model, "", null)
            // A real creation receipt belongs in its own catalogue even if focus moved;
            // never make it the current conversation or start audio after departure.
            if (isCurrentRoute(route)) upsertCatalogConversation(promoted, route, created.canonicalMeta.runtimeId)
            check(current()) { "The original voice conversation changed." }
            draftId = null
            val focus = selectFocus(created.key, route)
            store.currentConversation.value = promoted
            onCreated(nativeId)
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
        applyFocusedSnapshot(focus, snapshot)
        isCurrentFocus(focus)
    }
}
