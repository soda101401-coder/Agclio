package com.agclio.ui.chat

import com.agclio.data.agent.AgentControlCategory
import com.agclio.data.agent.AgentControlType
import com.agclio.data.agent.AgentQuotaStatus
import com.agclio.data.session.AuthPhase
import com.agclio.data.session.RustAgentChatBackend
import com.agclio.data.session.RustBridgeControlStore
import com.agclio.data.session.SessionKey
import com.agclio.domain.model.AiModel
import com.agclio.domain.model.QuotaWindowUi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Display only. No operation, account link or pending write can survive a lost binding. */
private fun ComposerOptionGroup.displayOnly(): ComposerOptionGroup = copy(
    enabled = false,
    transition = null,
    options = options.map {
        // A prepared choice remains marked for the next turn. Never paint it as confirmed.
        it.copy(confirmedWrite = false, requested = it.prepared && it.requested, confirming = false, onSelect = {})
    },
    thinkingToggle = thinkingToggle?.displayOnly(),
)

internal data class PanelWindow(val value: QuotaWindowUi, val deadline: Long)
internal typealias PanelQuotas = List<Pair<String, List<PanelWindow>>>

internal fun panelQuotas(
    sections: List<Pair<String, List<QuotaWindowUi>>>,
    status: AgentQuotaStatus?,
    now: Long,
): PanelQuotas {
    return sections.map { (group, windows) ->
        group to windows.map { window ->
            val observed = (window.observedAtMs ?: status?.observedAtMs ?: now).takeIf { it in 1..now } ?: 0L
            val limit = if (observed == 0L) 0L else observed + AgentQuotaStatus.NATIVE_FRESHNESS_MS
            val reset = window.resetIso?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() }
            val seconds = status?.nativeBuckets?.firstOrNull {
                it.group == group && it.label == window.label
            }?.resetInSeconds
            val deadline = reset ?: seconds?.let { observed + it.coerceIn(0L, AgentQuotaStatus.NATIVE_FRESHNESS_MS / 1000) * 1000 }
            PanelWindow(window, minOf(limit, deadline ?: limit))
        }
    }
}

// Preserve order and duplicate labels. Missing windows keep their original expiry.
internal fun mergePanelQuotas(previous: PanelQuotas, current: PanelQuotas): PanelQuotas {
    if (previous.isEmpty()) return current
    if (current.isEmpty()) return previous
    val incoming = current.toMutableList()
    return previous.map { (title, windows) ->
        val index = incoming.indexOfFirst { it.first == title }
        if (index < 0) return@map title to windows
        val updates = incoming.removeAt(index).second.toMutableList()
        title to (windows.map { old ->
            val match = updates.indexOfFirst { it.value.label == old.value.label }
            if (match < 0) old else updates.removeAt(match)
        } + updates)
    } + incoming
}

internal data class ComposerPanelSnapshot(
    val model: AiModel,
    val groups: List<ComposerOptionGroup>,
    val quotas: PanelQuotas,
    val balance: ComposerBalanceUi?,
    val balanceDeadline: Long,
    val persistent: Boolean,
    val retiredControlIds: Set<String> = emptySet(),
) {
    fun displayOnly() = copy(
        groups = groups.map { it.displayOnly() },
        balance = balance?.copy(topUpUrl = null, usageUrl = null),
    )
}

/** Preserve the painted ordering and last visible choice when a native projection is
 * incomplete. A real observed value (including an unmatched value/rejection) wins.
 * All returning choices keep their current callback; only the explicitly bound draft
 * handoff may still operate a missing choice through its native rebind callback. */
private fun ComposerOptionGroup.reconcile(previous: ComposerOptionGroup, pendingChoice: String? = null): ComposerOptionGroup {
    val current = options.associateBy { it.id }
    val prior = previous.options.associateBy { it.id }
    val pending = pendingChoice?.takeIf { (it in prior || it in current) && transition == null && !unmatchedSelection &&
        options.none { option -> option.selected && option.id == it } }
    val observed = pending == null && (unmatchedSelection || transition != null || options.any { it.selected })
    val order = previous.options.map { it.id } + options.map { it.id }.filter { it !in prior }
    return copy(options = order.mapNotNull { id ->
        val old = prior[id]
        val live = current[id]
        if (live == null) old?.takeIf { !observed && previous.enabled }
        else if (pending != null) live.copy(selected = id == pending, confirmedWrite = false)
        else if (!observed && old?.selected == true) live.copy(selected = true, confirmedWrite = false)
        else live
    })
}

/** A partial native group cannot retire the old draft presentation yet. */
internal fun composerHandoffComplete(
    draft: List<ComposerOptionGroup>,
    native: List<ComposerOptionGroup>,
    pendingChoices: Map<String, String> = emptyMap(),
): Boolean {
    fun observed(row: ComposerOptionGroup): Boolean = row.unmatchedSelection || row.transition != null ||
        row.type == AgentControlType.READ_ONLY || row.options.any { it.selected && (pendingChoices[row.id]?.let { pending -> pending == it.id } != false) }
    return draft.all { old ->
        native.firstOrNull { it.category == old.category }?.let { row ->
            observed(row) && (old.thinkingToggle == null ||
                row.thinkingToggle?.let(::observed) == true)
        } == true
    }
}

internal fun mergeComposerSlots(
    previous: List<ComposerOptionGroup>,
    current: List<ComposerOptionGroup>,
    persistent: Boolean,
    pendingChoices: Map<String, String> = emptyMap(),
): List<ComposerOptionGroup> {
    val rows = previous.associateBy { it.category }.toMutableMap()
    if (persistent) rows.remove(AgentControlCategory.REASONING)
    for (row in current) {
        val prior = rows[row.category]
        rows[row.category] = when {
            prior == null -> if (pendingChoices[row.id] == null) row else row.reconcile(row, pendingChoices[row.id])
            prior.thinkingToggle?.id == row.id -> prior.copy(thinkingToggle = row.reconcile(checkNotNull(prior.thinkingToggle), pendingChoices[row.id]))
            prior.id == row.id -> row.reconcile(prior, pendingChoices[row.id]).copy(thinkingToggle = row.thinkingToggle?.let { toggle ->
                prior.thinkingToggle?.takeIf { it.id == toggle.id }?.let { toggle.reconcile(it, pendingChoices[toggle.id]) } ?: toggle
            } ?: prior.thinkingToggle)
            prior.type == AgentControlType.TOGGLE && row.type == AgentControlType.SELECT &&
                row.category == AgentControlCategory.REASONING && row.thinkingToggle == null ->
                row.copy(thinkingToggle = prior)
            else -> row
        }
    }
    return rows.values.sortedBy { cardCategoryOrder(it.category) }
}

internal fun ComposerPanelSnapshot.withPrevious(
    previous: ComposerPanelSnapshot?,
    showQuota: Boolean,
    pendingChoices: Map<String, String> = emptyMap(),
): ComposerPanelSnapshot {
    val pendingModel = pendingChoices["model"]
    val isUnresolvedModel = model.id.isBlank() ||
        (isInternalPlaceholderModelId(model.id) &&
            (model.displayName.isBlank() || isInternalPlaceholderModelId(model.displayName)))
    val visibleModel = previous?.model?.takeIf { it.id == pendingModel } ?:
        if (isUnresolvedModel) previous?.model ?: model else model
    val prior = previous?.takeIf { it.model.id == visibleModel.id }
    val visiblePersistent = pendingChoices["effort"]?.let { it == "persistent" } ?: persistent
    fun List<ComposerOptionGroup>.withoutRetired() = mapNotNull { row ->
        val nested = row.thinkingToggle?.takeUnless { it.id in retiredControlIds }
        if (row.id in retiredControlIds) nested else row.copy(thinkingToggle = nested)
    }
    val merged = mergeComposerSlots(prior?.groups.orEmpty().withoutRetired(), groups.withoutRetired(), visiblePersistent, pendingChoices)
    return copy(
        model = visibleModel,
        persistent = visiblePersistent,
        groups = if (pendingChoices["effort"] == "persistent") merged.filterNot { it.id == "effort" } else merged,
        quotas = if (showQuota) mergePanelQuotas(prior?.quotas.orEmpty(),
            if (model.id == visibleModel.id) quotas else emptyList()) else emptyList(),
        balanceDeadline = if (balance == null && prior != null) prior.balanceDeadline else balanceDeadline,
        balance = if (showQuota) balance ?: prior?.balance else null,
    )
}

private data class PanelOwner(
    val key: SessionKey,
    val host: String,
    val runtime: String?,
    val account: List<String?>,
    val workspace: String?,
    val directory: String?,
    val cloud: String?,
    val acp: String?,
)

private class PanelHistory {
    var owner: PanelOwner? = null
    var draft: RustAgentChatBackend.DraftControlOwner? = null
    var snapshot: ComposerPanelSnapshot? = null
    var presentationOwner: PanelOwner? = null
}

/** Called outside the popup's lifetime. One focused owner only, with a verified first-turn handoff. */
@Composable
internal fun rememberComposerPanel(
    viewModel: ChatViewModel,
    state: ChatComposerUiState,
    backend: RustAgentChatBackend,
    read: @Composable () -> ComposerPanelSnapshot?,
): ComposerPanelSnapshot? {
    val history = remember(viewModel, backend, LocalConfiguration.current.locales) { PanelHistory() }
    val chat = state.currentConv
    val session = viewModel.chatSessionKeyFor(chat)
    val catalog by RustBridgeControlStore.scopedAuthCatalog.collectAsStateWithLifecycle()
    val draft = backend.draftControlOwner(chat?.id)
    val owner = if (session == null || chat == null || state.isReadOnlyChat) null else {
        val runtime = draft?.runtimeId ?: backend.sessionRuntimeId(chat.id)
        val quotaProvider = if (chat.acpProvider == "agy" && !chat.isCloud) com.agclio.data.session.ProviderId.AGY else session.provider
        val auth = listOfNotNull(
            RustBridgeControlStore.currentAuthRow(catalog, quotaProvider, session.profile, runtime),
            state.rustAuthStatus,
        ).firstOrNull {
            it.provider == quotaProvider && it.runtimeId == runtime &&
                it.profile.removePrefix("shared:") == session.profile.removePrefix("shared:")
        }
        val ext = auth?.nativeExt as? JsonObject
        val account = (ext?.get("accountId") ?: ext?.get("serverId")) as? JsonPrimitive
        val cloudAccount = if (chat.isCloud) draft?.accountBinding ?:
            ((backend.nativeExt.value as? JsonObject)?.get("cloudAccount") as? JsonPrimitive)?.contentOrNull else null
        if (auth?.phase == AuthPhase.SIGNED_OUT || auth?.phase == AuthPhase.SIGNING_IN ||
            auth?.phase == AuthPhase.EXPIRED || auth?.isRevokedOrNonRetryable == true || (chat.isCloud && cloudAccount == null)) null
        else PanelOwner(session, backend.currentRunHost().scope, runtime,
            listOf(account?.contentOrNull, auth?.email, auth?.accountLabel, auth?.authMode, cloudAccount),
            chat.workspaceUri, chat.workingDirectory, chat.cloudProjectId, chat.acpProvider)
    }
    val same = owner != null && (history.owner == owner || history.owner != null && history.draft?.let {
        backend.isDraftControlPromotion(it, owner.key.conversationId)
    } == true)
    val previous = history.snapshot?.takeIf { same }
    // The exact first-turn promotion changes the native conversation key, not
    // the visible panel. Keep the inner draft painting alive through that handoff.
    val presentationOwner = if (same) history.presentationOwner ?: owner else owner
    val fresh = key(presentationOwner ?: session) { read() }
    val pendingSelection by backend.draftControlSelection.collectAsStateWithLifecycle()
    val pending = owner?.key?.conversationId?.let(backend::promotedDraftSelection)
        ?.takeIf { it == pendingSelection }?.choices.orEmpty().mapValues { it.value.id }
    val result = fresh?.withPrevious(previous, state.showModelQuota, pending)
    SideEffect {
        history.owner = owner
        history.presentationOwner = presentationOwner
        history.draft = draft
        history.snapshot = when {
            owner == null -> null
            result != null -> result.displayOnly()
            !state.showModelQuota -> previous?.copy(quotas = emptyList(), balance = null)
            else -> previous
        }
    }
    return result
}
