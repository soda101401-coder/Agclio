package ai.antigem.ui.chat

import android.app.Application
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import ai.antigem.core.resources.R
import ai.antigem.data.agent.team.TeamAttemptReceipt
import ai.antigem.data.agent.team.TeamResultDelivery
import ai.antigem.data.agent.team.TeamSessionStatus
import ai.antigem.data.agent.team.TeamStatusReceipt
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.components.LocalFileLinkHandler
import ai.antigem.ui.components.label
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.dsStatusContentColor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

/** Select only through the existing run-mode picker, before the first native Codex turn. */
internal fun ChatViewModel.chooseLocalTeam(expectedId: String?, enabled: Boolean): Boolean {
    val current = store.currentConversation.value
    if (current?.id != expectedId) return false
    val isEligibleDraft = current == null || (current.agent == AgentKind.CODEX &&
        !current.paseo && current.acpProvider == null && !current.isCloud &&
        current.id.startsWith("codex-new-"))
    if (!isEligibleDraft || messages.value.isNotEmpty() || isCurrentChatActivelyRunning.value ||
        isLoadingConversation.value || _attachments.value.isNotEmpty() || _isUploadingAttachment.value) {
        agentUiHooks.onErrorMessage(getApplication<Application>().getString(R.string.chat_local_team_new_draft))
        return false
    }
    val team = codexBackend.localTeam
    if (enabled && (!team.available() || !team.hasEnabledMemberKind(enabledAgents.value))) {
        agentUiHooks.onErrorMessage(getApplication<Application>().getString(R.string.chat_local_team_unavailable))
        return false
    }
    if (current == null && enabled) startNewChatInternal(AgentKind.CODEX, nativeOnly = true)
    val draft = store.currentConversation.value?.id ?: return false
    return team.choose(draft, enabled)
}

/** The root chat mirrors native child state; approvals and questions stay in the child conversation. */
@Composable
internal fun ChatLocalTeamStatus(
    viewModel: ChatViewModel,
    conversation: Conversation,
    showToast: (String, ChatToastType?) -> Unit,
) {
    val rootId = conversation.id
    val openConversation = LocalFileLinkHandler.current.onOpenConversation
    val team = viewModel.codexBackend.localTeam
    val sessions by team.sessions.collectAsStateWithLifecycle()
    val unconfirmedWakeRoots by team.unconfirmedWakeRoots.collectAsStateWithLifecycle()
    if (rootId in unconfirmedWakeRoots) {
        DsHintBanner(
            text = stringResource(R.string.chat_local_team_wake_unconfirmed),
            tone = DsStatusTone.WARNING,
            modifier = Modifier.padding(horizontal = AgclioDesign.spacing.md),
        )
    }
    val scope = team.receiptScope(conversation)
    fun stillShowingOriginal(): Boolean = viewModel.store.currentConversation.value?.let {
        it.id == rootId && scope != null && team.receiptScope(it) == scope
    } == true
    val children = remember(sessions, rootId, scope) {
        sessions.filter {
            it.rootSessionId == rootId && it.parentSessionId != null && team.receiptBelongsTo(it, scope)
        }
    }
    // Pair each result with its requested scope so recomposition never flashes another project's rows.
    val receiptRevision by team.attemptReceiptChanges.collectAsStateWithLifecycle()
    val loaded by produceState<Pair<String, List<TeamAttemptReceipt>>?>(null, scope, receiptRevision) {
        value = scope?.let { it to team.recoveredAttempts(it) }
    }
    val recovered = remember(loaded, scope, children) {
        val liveAttempts = children.mapNotNull { it.attempt?.attemptId }.toSet()
        loaded?.takeIf { it.first == scope }?.second.orEmpty()
            .filterNot { it.attemptId in liveAttempts }.asReversed()
    }
    if (children.isEmpty() && recovered.isEmpty()) return
    val statusFeedReady by team.statusFeedReady.collectAsStateWithLifecycle()

    var cancelingIds by remember(rootId) { mutableStateOf(emptySet<String>()) }
    val notConfirmed = stringResource(R.string.chat_local_team_cancel_unconfirmed)
    DsSettingsGroup(
        count = children.size + recovered.size,
        modifier = Modifier.padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs)
            .heightIn(max = 192.dp).verticalScroll(rememberScrollState()),
    ) { index ->
        if (index >= children.size) {
            val receipt = recovered[index - children.size]
            key(receipt.attemptId) {
                val subtitle = if (receipt.status == TeamSessionStatus.PENDING && receipt.sessionId == null) {
                    stringResource(R.string.chat_local_team_dispatch_unconfirmed)
                } else if (!receipt.status.isTerminal) {
                    unconfirmedTeamStatus(TeamStatusReceipt(receipt.status, receipt.observedAtMs))
                } else {
                    stringResource(R.string.chat_local_team_recovered_status, stringResource(receipt.status.labelRes))
                }
                val childId = receipt.sessionId.takeUnless { receipt.status == TeamSessionStatus.PENDING }
                DsSettingsRow(
                    title = receipt.agentKind.label(),
                    subtitle = teamDeliveryText(subtitle, receipt.delivery),
                    icon = DsRoundedIcons.Agent,
                    showChevron = childId != null,
                    onClick = childId?.let { id ->
                        { if (stillShowingOriginal()) openConversation(id) }
                    },
                )
            }
            return@DsSettingsGroup
        }
        val child = children[index]
        key(child.sessionId) {
            val title = child.title.ifBlank { child.agentKind.label() }
            val status = child.endReceiptAfterClose?.status ?: child.status
            val lastKnown = when {
                child.endReceiptAfterClose != null -> null
                child.unconfirmedReceipt != null -> child.unconfirmedReceipt
                !status.isTerminal && !statusFeedReady -> TeamStatusReceipt(status, child.updatedAtMs)
                else -> null
            }
            val canCancel = lastKnown == null && status.canRequestCancel
            val canceling = child.sessionId in cancelingIds
            val cancelAction: (@Composable () -> Unit)? = if (canCancel) {
                {
                    DsIconButton(
                        icon = DsRoundedIcons.Stop,
                        label = stringResource(R.string.chat_local_team_cancel_child, title),
                        loading = canceling,
                        onClick = {
                            if (stillShowingOriginal() &&
                                child.sessionId !in cancelingIds) {
                                cancelingIds = cancelingIds + child.sessionId
                                viewModel.viewModelScope.launch {
                                    try {
                                        val confirmed = try {
                                            team.cancelChild(rootId, child.sessionId)
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (_: Exception) {
                                            false
                                        }
                                        if (!confirmed && stillShowingOriginal()) {
                                            showToast(notConfirmed, ChatToastType.ERROR)
                                        }
                                    } finally {
                                        cancelingIds = cancelingIds - child.sessionId
                                    }
                                }
                            }
                        },
                    )
                }
            } else null
            DsSettingsRow(
                title = title,
                subtitle = teamDeliveryText(
                    lastKnown?.let { unconfirmedTeamStatus(it) } ?: stringResource(status.labelRes),
                    child.attempt?.takeIf { status.isTerminal }?.delivery,
                ),
                leading = {
                    val tone = if (lastKnown != null) DsStatusTone.WARNING else status.tone
                    Icon(DsRoundedIcons.Agent, contentDescription = null, tint = dsStatusContentColor(tone))
                },
                showChevron = true,
                onClick = {
                    if (stillShowingOriginal()) {
                        openConversation(child.sessionId)
                    }
                },
                trailing = cancelAction,
            )
        }
    }
}

@Composable
private fun teamDeliveryText(status: String, delivery: TeamResultDelivery?): String = when (delivery) {
    TeamResultDelivery.QUEUED -> stringResource(R.string.chat_local_team_result_queued, status)
    TeamResultDelivery.UNCONFIRMED -> stringResource(R.string.chat_local_team_result_unconfirmed, status)
    else -> status
}

@Composable
private fun unconfirmedTeamStatus(receipt: TeamStatusReceipt): String {
    val locale = LocalConfiguration.current.locales.get(0)
    val lastSeen = remember(receipt.observedAtMs, locale) {
        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, locale)
            .format(Date(receipt.observedAtMs))
    }
    return stringResource(
        R.string.chat_local_team_status_unconfirmed, stringResource(receipt.status.labelRes), lastSeen,
    )
}

private val TeamSessionStatus.canRequestCancel: Boolean
    get() = when (this) {
        TeamSessionStatus.PENDING, TeamSessionStatus.RUNNING, TeamSessionStatus.IDLE,
        TeamSessionStatus.WAITING_APPROVAL, TeamSessionStatus.WAITING_INPUT -> true
        TeamSessionStatus.CANCEL_REQUESTED, TeamSessionStatus.CANCELLED, TeamSessionStatus.COMPLETED,
        TeamSessionStatus.FAILED, TeamSessionStatus.REJECTED, TeamSessionStatus.UNCONFIRMED -> false
    }

private val TeamSessionStatus.labelRes: Int
    get() = when (this) {
        TeamSessionStatus.PENDING -> R.string.agclio_execution_state_queued
        TeamSessionStatus.RUNNING -> R.string.agclio_execution_state_running
        TeamSessionStatus.IDLE -> R.string.chat_local_team_idle
        TeamSessionStatus.WAITING_APPROVAL -> R.string.agclio_execution_state_waiting_approval
        TeamSessionStatus.WAITING_INPUT -> R.string.agclio_execution_state_waiting_input
        TeamSessionStatus.CANCEL_REQUESTED -> R.string.chat_local_team_cancel_requested
        TeamSessionStatus.CANCELLED -> R.string.agclio_execution_state_canceled
        TeamSessionStatus.COMPLETED -> R.string.agclio_execution_state_success
        TeamSessionStatus.UNCONFIRMED -> R.string.chat_local_team_stop_unconfirmed
        TeamSessionStatus.FAILED -> R.string.agclio_execution_state_failed
        TeamSessionStatus.REJECTED -> R.string.agclio_execution_state_rejected
    }

private val TeamSessionStatus.tone: DsStatusTone
    get() = when (this) {
        TeamSessionStatus.WAITING_APPROVAL, TeamSessionStatus.WAITING_INPUT, TeamSessionStatus.UNCONFIRMED -> DsStatusTone.WARNING
        TeamSessionStatus.FAILED -> DsStatusTone.DANGER
        TeamSessionStatus.COMPLETED -> DsStatusTone.SUCCESS
        else -> DsStatusTone.NEUTRAL
    }
