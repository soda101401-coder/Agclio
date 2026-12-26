package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.core.voice.VoiceModeSessionController
import ai.antigem.data.agent.team.TeamSessionStatus
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.flow.collect

@Composable
internal fun PhoneCallTeamEffect(
    viewModel: ChatViewModel,
    controller: VoiceModeSessionController,
    active: Boolean,
    origin: SendOriginSnapshot?,
) {
    val context = LocalContext.current
    LaunchedEffect(active, origin, context) {
        val root = viewModel.currentConversation.value?.takeIf { it.id == origin?.conversationId }
        if (!active || root == null || origin == null) return@LaunchedEffect
        val team = viewModel.teamRuntime
        val runtimeId = viewModel.workspaceRuntimeId(root) ?: return@LaunchedEffect
        val receiptScope = team.receiptScope(root, runtimeId) ?: return@LaunchedEffect
        val previous = mutableMapOf<String, TeamSessionStatus>()
        team.sessions.collect { sessions ->
            if (!origin.matchesDestination(viewModel.currentSendOrigin().snapshot())) return@collect
            val current=sessions.filter{team.matchesNativeConversation(it, root, runtimeId)}.maxByOrNull{it.updatedAtMs}
            val children = sessions.filter {
                it.rootSessionId == current?.rootSessionId && it.parentSessionId != null && team.receiptBelongsTo(it, receiptScope)
            }
            val announcements = children.mapNotNull { child ->
                val before = previous.put(child.sessionId, child.status)
                if (before == null || before == child.status || before.isTerminal) return@mapNotNull null
                val label = child.title.ifBlank { child.agentKind.name }.take(60)
                when (child.status) {
                    TeamSessionStatus.COMPLETED -> context.getString(R.string.voice_call_team_finished, label)
                    TeamSessionStatus.FAILED -> context.getString(R.string.voice_call_team_failed, label)
                    else -> null
                }
            }
            controller.updatePhoneCallTeam(
                children.count { !it.status.isTerminal && it.status != TeamSessionStatus.PENDING },
                announcements.joinToString(" ").ifBlank { null }
            )
        }
    }
}
