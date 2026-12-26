package ai.antigem.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import ai.antigem.core.resources.R
import ai.antigem.data.agent.team.TeamAttemptReceipt
import ai.antigem.data.agent.team.TeamResultDelivery
import ai.antigem.data.agent.team.TeamSessionNode
import ai.antigem.data.agent.team.TeamSessionStatus
import ai.antigem.data.agent.team.TeamStatusReceipt
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.components.LocalFileLinkHandler
import ai.antigem.ui.components.label
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusTone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

private data class TeamTreeRow(
    val node: TeamSessionNode,
    val relativeDepth: Int,
)

/** Mirrors live native team children (from root or intermediate parent) in DFS pre-order tree layout. */
@Composable
internal fun ChatLocalTeamStatus(
    viewModel: ChatViewModel,
    conversation: Conversation,
    showToast: (String, ChatToastType?) -> Unit,
) {
    val currentId = conversation.id
    val openConversation = LocalFileLinkHandler.current.onOpenConversation
    val team = viewModel.teamRuntime
    val sessions by team.sessions.collectAsStateWithLifecycle()
    val unconfirmedWakeRoots by team.unconfirmedWakeRoots.collectAsStateWithLifecycle()
    val runtimeId = viewModel.workspaceRuntimeId(conversation)
    val graphCurrent = sessions.filter { team.matchesNativeConversation(it, conversation, runtimeId) }
        .maxByOrNull { it.updatedAtMs }
    if(graphCurrent?.sessionId?.let { it in unconfirmedWakeRoots } == true) {
        DsHintBanner(
            text = stringResource(R.string.chat_local_team_wake_unconfirmed),
            tone = DsStatusTone.WARNING,
            modifier = Modifier.padding(horizontal = AgclioDesign.spacing.md),
        )
    }
    val scope = runtimeId?.let { team.receiptScope(conversation, it) }
    fun stillShowingOriginal(): Boolean = viewModel.store.currentConversation.value?.let {
        it.id == currentId && scope != null && viewModel.workspaceRuntimeId(it) == runtimeId &&
            runtimeId?.let { id -> team.receiptScope(it, id) } == scope
    } == true

    val treeRows = remember(sessions, graphCurrent, scope) {
        val currentNode = graphCurrent
        val pool = if (currentNode != null) {
            sessions.filter { it.rootSessionId == currentNode.rootSessionId && it.parentSessionId != null }
        } else {
            sessions.filter {
                it.rootSessionId == graphCurrent?.rootSessionId && it.parentSessionId != null && team.receiptBelongsTo(it, scope)
            }
        }
        val byParent = pool.groupBy { it.parentSessionId }
        val ordered = mutableListOf<TeamTreeRow>()
        val visited = hashSetOf<String>()
        fun visit(parentId: String, relativeDepth: Int) {
            val direct = byParent[parentId].orEmpty().sortedBy { it.createdAtMs }
            for (node in direct) {
                if (!visited.add(node.sessionId)) continue
                ordered.add(TeamTreeRow(node = node, relativeDepth = relativeDepth))
                visit(node.sessionId, relativeDepth + 1)
            }
        }
        graphCurrent?.sessionId?.let{visit(it,1)}
        if (currentNode == null) {
            pool.sortedBy { it.createdAtMs }.forEach { node ->
                if (visited.add(node.sessionId)) {
                    ordered.add(TeamTreeRow(node = node, relativeDepth = node.depth.coerceAtLeast(1)))
                }
            }
        }
        ordered
    }

    // Single source of truth for crash recovery: Rust team-control-v1 when active in local mode,
    // falling back to legacy team-attempts.json only when remote or on older bridges.
    val controlPlaneActive by team.isControlPlaneActive.collectAsStateWithLifecycle()
    val receiptRevision by team.attemptReceiptChanges.collectAsStateWithLifecycle()
    val loaded by produceState<Pair<String, List<TeamAttemptReceipt>>?>(null, scope, receiptRevision, controlPlaneActive) {
        value = if (controlPlaneActive) null else scope?.let { it to team.recoveredAttempts(it) }
    }
    val controlRecovered by team.recoveredNodes.collectAsStateWithLifecycle()
    val recovered = remember(loaded, scope, treeRows, controlPlaneActive) {
        if (controlPlaneActive) return@remember emptyList()
        val liveAttempts = treeRows.mapNotNull { it.node.attempt?.attemptId }.toSet()
        val liveSessionIds = treeRows.map { it.node.sessionId }.toSet()
        loaded?.takeIf { it.first == scope }?.second.orEmpty()
            .filterNot { it.attemptId in liveAttempts || (it.sessionId != null && it.sessionId in liveSessionIds) }
            .asReversed()
    }
    val controlInterrupted = remember(controlRecovered, graphCurrent, treeRows, controlPlaneActive) {
        if (!controlPlaneActive) return@remember emptyList()
        val liveSessionIds = treeRows.map { it.node.sessionId }.toSet()
        controlRecovered
            .filter { it.rootSessionId == graphCurrent?.rootSessionId && it.parentSessionId != null && it.isInterrupted }
            .filterNot { it.sessionId in liveSessionIds }
            .sortedByDescending { it.updatedAtMs }
    }
    if (treeRows.isEmpty() && recovered.isEmpty() && controlInterrupted.isEmpty()) return
    val statusFeedReady by team.statusFeedReady.collectAsStateWithLifecycle()

    var cancelingIds by remember(currentId) { mutableStateOf(emptySet<String>()) }
    val notConfirmed = stringResource(R.string.chat_local_team_cancel_unconfirmed)
    DsSettingsGroup(
        count = treeRows.size + recovered.size + controlInterrupted.size,
        modifier = Modifier.padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs)
            .heightIn(max = 192.dp).verticalScroll(rememberScrollState()),
        dividerStartIndent = 54.dp,
    ) { index ->
        if (index >= treeRows.size + recovered.size) {
            val rec = controlInterrupted[index - treeRows.size - recovered.size]
            key("ctrl-${rec.sessionId}") {
                val recAgentKind = AgentKind.entries.firstOrNull {
                    it.name.equals(rec.agentKind, ignoreCase = true)
                } ?: AgentKind.AGY
                val recTitle = rec.title.ifBlank { recAgentKind.label() }
                val recSubtitle = listOfNotNull(
                    recAgentKind.label(),
                    stringResource(R.string.chat_local_team_interrupted),
                    rec.error?.takeIf { it.isNotBlank() },
                ).joinToString(" · ")
                DsSettingsRow(
                    title = recTitle,
                    subtitle = recSubtitle,
                    leading = {
                        AgentBrandLogo(agent = recAgentKind, size = 18.dp)
                    },
                    trailing = {
                        DsIconButton(
                            icon = DsRoundedIcons.Close,
                            label = stringResource(R.string.team_dot_dismiss_node_cd),
                            onClick = {
                                viewModel.viewModelScope.launch {
                                    team.dismissRecoveredNode(rec.sessionId)
                                }
                            },
                        )
                    },
                    onClick = {
                        if (stillShowingOriginal()) {
                            openConversation(rec.sessionId)
                        }
                    },
                )
            }
            return@DsSettingsGroup
        }
        if (index >= treeRows.size) {
            val receipt = recovered[index - treeRows.size]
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
                    leading = {
                        AgentBrandLogo(agent = receipt.agentKind, size = 18.dp)
                    },
                    showChevron = childId != null,
                    onClick = childId?.let { id ->
                        { if (stillShowingOriginal()) openConversation(id) }
                    },
                )
            }
            return@DsSettingsGroup
        }
        val row = treeRows[index]
        val child = row.node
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
                                            team.cancelChild(child.rootSessionId, child.sessionId)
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

            val statusText = teamDeliveryText(
                lastKnown?.let { unconfirmedTeamStatus(it) } ?: stringResource(status.labelRes),
                child.attempt?.takeIf { status.isTerminal }?.delivery,
            )
            val depthBadge = if (child.depth >= 2) {
                stringResource(R.string.chat_local_team_depth_badge, child.depth)
            } else null
            val subtitle = listOfNotNull(
                child.agentKind.label(),
                depthBadge,
                statusText,
            ).joinToString(" · ")

            val indentDp = if (row.relativeDepth >= 2) ((row.relativeDepth - 1) * 14).dp else 0.dp
            DsSettingsRow(
                title = title,
                subtitle = subtitle,
                modifier = if (indentDp > 0.dp) Modifier.padding(start = indentDp) else Modifier,
                leading = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (row.relativeDepth >= 2) {
                            Text(
                                text = "└",
                                style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                            )
                        }
                        AgentBrandLogo(
                            agent = child.agentKind,
                            size = 18.dp,
                        )
                    }
                },
                showChevron = true,
                onClick = {
                    if (stillShowingOriginal()) {
                        openConversation(child.nativeOwner?.conversationId ?: child.sessionId)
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
