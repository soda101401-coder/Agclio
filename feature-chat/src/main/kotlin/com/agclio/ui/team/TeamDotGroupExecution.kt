package com.agclio.ui.team

import com.agclio.data.agent.team.DotGroupExecutionUpdate
import com.agclio.data.agent.team.DotGroupNativeRequest
import com.agclio.data.session.ProviderId
import com.agclio.data.session.SessionRuntimeJson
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
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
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
                    else if (pending.singleOrNull { it.item == req.raw }?.provider == ProviderId.AGY &&
                        req.raw.kind == "ask_question") {
                        val native = SessionRuntimeJson.encodeToJsonElement(
                            ListSerializer(com.agclio.data.remote.dto.AskQuestionResponseItemDto.serializer()), responses,
                        )
                        submit(req, result = JsonObject(mapOf("responses" to native)))
                    } else submit(req, result = UnifiedChatRequestPayloads.questionResult(req.questionnaire, responses))
                },
                onRespondElicitation = { req, action, content ->
                    if (req is UnifiedChatRequest.Unsupported) submit(req, error = UnifiedChatRequestPayloads.questionCancelError())
                    else submit(req, result = UnifiedChatRequestPayloads.elicitationResult(action, content))
                },
            )
        }
    }
}

@Composable
internal fun TeamDotGroupExecutionSteps(controller: TeamDotController, item: TeamDotThreadItem.DotBubble) {
    if (item.groupMemberId == null) return
    val publications by controller.group.executions.collectAsStateWithLifecycle()
    val tools = publications[item.id]?.state?.tools ?: item.executionTools
    if (tools.isEmpty()) return
    val phases = tools.map { ExecutionState.fromLegacyStatus(it.status) }
    var expanded by remember(item.stableKey) { mutableStateOf(false) }
    AgentExecutionGroup(
        title = executionStateLabel(ExecutionState.worstOf(phases)),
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
                        text = SecretMasking.mask(tool.name.ifBlank { tool.kind }).maskedText +
                            " · " + executionStateLabel(phases[index]),
                        style = AgclioDesign.typography.rowSubtitle,
                    )
                    tool.command?.takeIf { it.isNotBlank() }?.let { command ->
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
