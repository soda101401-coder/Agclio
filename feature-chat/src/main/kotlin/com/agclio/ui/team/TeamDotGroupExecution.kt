package com.agclio.ui.team

import android.content.res.Resources
import com.agclio.core.resources.R
import com.agclio.data.agent.team.DotGroupExecutionUpdate
import com.agclio.data.agent.team.DotGroupNativeRequest
import com.agclio.data.session.ToolRecord
import com.agclio.domain.model.ExecutionState
import com.agclio.theme.AgclioDesign
import com.agclio.ui.agents.AgentApprovalPanel
import com.agclio.ui.chat.UnifiedChatRequest
import com.agclio.ui.chat.UnifiedChatRequestContent
import com.agclio.ui.chat.UnifiedChatRequestMapper
import com.agclio.ui.chat.UnifiedChatRequestPayloads
import com.agclio.ui.chat.toApprovalItem
import com.agclio.ui.components.AgentExecutionGroup
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.components.ChatToastType
import com.agclio.ui.components.SecretMasking
import com.agclio.ui.components.executionStateLabel
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import org.json.JSONArray
import org.json.JSONObject

internal data class GroupExecutionPublication(
    val roomId: String,
    val member: GroupMemberConfig,
    val state: DotGroupExecutionUpdate,
)

// The Dot transcript stores only a display summary; native command, result and approval ownership
// stay in the underlying CLI session. Never persist live approval callbacks or duplicate full logs.
internal fun encodeDotExecutionTools(tools: List<ToolRecord>): JSONArray = JSONArray().apply {
    tools.forEach { tool ->
        put(JSONObject().apply {
            put("id", tool.id); put("kind", tool.kind); put("name", tool.name); put("status", tool.status)
        })
    }
}

internal fun decodeDotExecutionTools(raw: JSONArray?): List<ToolRecord> =
    (0 until (raw?.length() ?: 0)).mapNotNull { index ->
        val row = raw?.optJSONObject(index) ?: return@mapNotNull null
        val id = row.optString("id").takeIf(String::isNotBlank) ?: return@mapNotNull null
        ToolRecord(id, row.optString("kind"), row.optString("name"), row.optString("status"))
    }

@Composable
internal fun TeamDotGroupNativeRequests(controller: TeamDotController, roomId: String) {
    val publications by controller.group.executions.collectAsStateWithLifecycle()
    val publication = publications.entries.firstOrNull {
        it.value.roomId == roomId && it.value.state.requests.isNotEmpty()
    } ?: return
    key(publication.key) {
        val member = publication.value.member
        val pending = publication.value.state.requests
        val requests = remember(pending) { pending.map { UnifiedChatRequestMapper.classify(it.item) } }
        val scope = rememberCoroutineScope()
        val context = LocalContext.current
        val resources = context.resources
        var submitted by remember { mutableStateOf(emptyMap<String, DotGroupNativeRequest>()) }
        LaunchedEffect(pending) {
            submitted = submitted.filter { (id, old) -> pending.any { it.item.requestId == id && it === old } }
        }
        val submitting = submitted.filter { (id, old) -> pending.any { it.item.requestId == id && it === old } }.keys
        fun submit(req: UnifiedChatRequest, result: JsonElement? = null, error: JsonElement? = null): Boolean {
            val displayed = pending.singleOrNull { it.item == req.raw } ?: return false
            val exact = controller.group.executions.value[publication.key]?.state?.requests
                ?.singleOrNull { it === displayed } ?: return false
            if (submitted[req.requestId] === exact) return false
            submitted += (req.requestId to exact)
            scope.launch {
                exact.respond(result, error).onFailure { failure ->
                    if (failure is CancellationException) throw failure
                    // Keep the native publication until the driver resolves it. A transport failure
                    // must not cause a second approval or retry in another member's conversation.
                    AppToastHelper.showToast(SecretMasking.mask(failure.message.orEmpty()).maskedText, ChatToastType.ERROR)
                }
            }
            return true
        }
        Text(
            text = member.displayName,
            modifier = Modifier.padding(horizontal = AgclioDesign.spacing.screenHorizontal),
            style = AgclioDesign.typography.rowSubtitle,
        )
        val approvals = requests.filterIsInstance<UnifiedChatRequest.Approval>()
        if (approvals.isNotEmpty()) {
            AgentApprovalPanel(
                items = approvals.map { req ->
                    req.approval.toApprovalItem(member.agentKind, resources, req.raw.kind) { _, choice ->
                        if (choice != null) submit(req, result = UnifiedChatRequestPayloads.approvalResult(choice))
                        else submit(req, error = UnifiedChatRequestPayloads.approvalCancelError())
                    }
                },
                submissionPending = { it in submitting },
            )
        } else {
            UnifiedChatRequestContent(
                requests = requests,
                submittingIds = submitting,
                onRespondQuestion = { req, responses ->
                    if (responses == null) submit(req, error = UnifiedChatRequestPayloads.questionCancelError())
                    else submit(req, result = UnifiedChatRequestPayloads.questionResult(req.questionnaire, responses))
                },
                onRespondElicitation = { req, action, content ->
                    if (req is UnifiedChatRequest.Unsupported) submit(req, error = UnifiedChatRequestPayloads.questionCancelError())
                    else submit(req, result = UnifiedChatRequestPayloads.elicitationResult(action, content))
                },
            )
        }
    }
}

internal fun formatDotToolDisplayName(tool: ToolRecord, resources: Resources): String {
    if (isDotTerminalTool(tool)) return resources.getString(R.string.agclio_execution_cat_tool)
    val raw = tool.name.ifBlank { tool.kind }.trim()
    val norm = raw.lowercase()
    val cmd = tool.command.orEmpty().lowercase()
    return when {
        norm.contains("video_inspect") -> resources.getString(R.string.team_dot_tool_video_inspect)
        norm.contains("listen_audio") || (norm.contains("video_session") && cmd.contains("listen_audio")) ->
            resources.getString(R.string.team_dot_tool_video_listen_audio)
        norm.contains("transcribe_media") || (norm.contains("video_session") && cmd.contains("transcribe_media")) ->
            resources.getString(R.string.team_dot_tool_video_transcribe)
        norm.contains("synthesize_voiceover") || (norm.contains("video_session") && cmd.contains("synthesize_voiceover")) ->
            resources.getString(R.string.team_dot_tool_video_voiceover)
        norm.contains("list_bgm") || (norm.contains("video_session") && cmd.contains("list_bgm")) ->
            resources.getString(R.string.team_dot_tool_video_bgm)
        norm.contains("list_sfx") || (norm.contains("video_session") && cmd.contains("list_sfx")) ->
            resources.getString(R.string.team_dot_tool_video_sfx)
        norm.contains("video_storyboard") -> resources.getString(R.string.team_dot_tool_video_storyboard)
        norm.contains("video_export") -> resources.getString(R.string.team_dot_tool_video_export)
        norm.contains("video_plan") -> resources.getString(R.string.team_dot_tool_video_plan)
        norm.contains("video_transcript") -> resources.getString(R.string.team_dot_tool_video_transcript)
        norm.contains("video_trends") -> resources.getString(R.string.team_dot_tool_video_trends)
        norm.contains("video_session") -> resources.getString(R.string.team_dot_tool_video_session)
        else -> SecretMasking.mask(raw).maskedText
    }
}

@Composable
internal fun TeamDotGroupExecutionSteps(controller: TeamDotController, item: TeamDotThreadItem.DotBubble) {
    if (item.groupMemberId == null) return
    val publications by controller.group.executions.collectAsStateWithLifecycle()
    val nativeTools = publications[item.id]?.state?.tools ?: item.executionTools
    val tools = remember(nativeTools) { visibleDotExecutionTools(nativeTools) }
    if (tools.isEmpty()) return
    val resources = LocalContext.current.resources
    val phases = tools.map { ExecutionState.fromLegacyStatus(it.status) }
    var expanded by remember(item.stableKey) { mutableStateOf(false) }
    val activeTool = tools.lastOrNull { ExecutionState.fromLegacyStatus(it.status).isActive }
    val groupTitle = activeTool?.let { formatDotToolDisplayName(it, resources) }
        ?: executionStateLabel(ExecutionState.worstOf(phases))
    AgentExecutionGroup(
        title = groupTitle,
        summary = tools.size.toString(),
        expanded = expanded,
        onToggle = { expanded = !expanded },
        active = phases.any { it.isActive } && item.groupStatus == GroupBubbleStatus.STREAMING,
        compact = true,
        modifier = Modifier.fillMaxWidth(),
    ) {
        tools.forEachIndexed { index, tool ->
            key(tool.id) {
                Column {
                    Text(
                        text = formatDotToolDisplayName(tool, resources) +
                            " · " + executionStateLabel(phases[index]),
                        style = AgclioDesign.typography.rowSubtitle,
                    )
                    tool.command?.takeIf { !isDotTerminalTool(tool) && it.isNotBlank() }?.let { command ->
                        Text(SecretMasking.mask(command).maskedText, style = AgclioDesign.typography.rowSubtitle)
                    }
                    tool.output.takeIf { it.isNotBlank() }?.let { output ->
                        Text(SecretMasking.mask(output).maskedText, style = AgclioDesign.typography.rowSubtitle)
                    }
                }
            }
        }
    }
}
