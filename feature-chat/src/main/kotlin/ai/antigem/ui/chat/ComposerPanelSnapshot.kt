package ai.antigem.ui.chat

import ai.antigem.data.agent.AgentControlCategory
import ai.antigem.data.agent.AgentControlType
import ai.antigem.data.agent.AgentQuotaStatus
import ai.antigem.data.session.AuthPhase
import ai.antigem.data.session.RustAgentChatBackend
import ai.antigem.data.session.RustBridgeControlStore
import ai.antigem.data.session.SessionKey
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.QuotaWindowUi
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
    val observed = status?.observedAtMs ?: now
    val limit = observed + AgentQuotaStatus.NATIVE_FRESHNESS_MS
    return sections.map { (group, windows) ->
        group to windows.map { window ->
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
) {
    fun displayOnly() = copy(
        groups = groups.map { it.displayOnly() },
        balance = balance?.copy(topUpUrl = null, usageUrl = null),
    )
}

internal fun mergeComposerSlots(
    previous: List<ComposerOptionGroup>,
    current: List<ComposerOptionGroup>,
    persistent: Boolean,
): List<ComposerOptionGroup> {
    val rows = previous.associateBy { it.category }.toMutableMap()
    if (persistent) rows.remove(AgentControlCategory.REASONING)
    for (row in current) {
        val prior = rows[row.category]
        rows[row.category] = when {
            prior == null -> row
            prior.thinkingToggle?.id == row.id -> prior.copy(thinkingToggle = row)
            prior.id == row.id && row.thinkingToggle == null -> row.copy(thinkingToggle = prior.thinkingToggle)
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
): ComposerPanelSnapshot {
    val visibleModel = if (model.id.isBlank() || isInternalPlaceholderModelId(model.id)) previous?.model ?: model else model
    val prior = previous?.takeIf { it.model.id == visibleModel.id }
    return copy(
        model = visibleModel,
        groups = mergeComposerSlots(prior?.groups.orEmpty(), groups, persistent),
        quotas = if (showQuota) mergePanelQuotas(prior?.quotas.orEmpty(), quotas) else emptyList(),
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
        val auth = listOfNotNull(
            RustBridgeControlStore.currentAuthRow(catalog, session.provider, session.profile, runtime),
            state.rustAuthStatus,
        ).firstOrNull {
            it.provider == session.provider && it.runtimeId == runtime &&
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
    val fresh = key(session, owner) { read() }
    val result = fresh?.withPrevious(previous, state.showModelQuota)
    SideEffect {
        history.owner = owner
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
