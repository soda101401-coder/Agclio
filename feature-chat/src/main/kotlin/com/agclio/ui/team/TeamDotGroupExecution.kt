package com.agclio.ui.team

import android.content.res.Resources
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.agclio.core.resources.R
import com.agclio.data.agent.team.DotGroupExecutionUpdate
import com.agclio.data.agent.team.DotGroupNativeRequest
import com.agclio.data.session.ToolRecord
import com.agclio.domain.model.ExecutionState
import com.agclio.theme.AgclioDesign
import com.agclio.ui.agents.ApprovalItem
import com.agclio.ui.chat.UnifiedChatRequest
import com.agclio.ui.chat.UnifiedChatRequestContent
import com.agclio.ui.chat.UnifiedChatRequestMapper
import com.agclio.ui.chat.UnifiedChatRequestPayloads
import com.agclio.ui.chat.toApprovalItem
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.components.ChatToastType
import com.agclio.ui.components.SecretMasking
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSquircleShape
import com.agclio.ui.designsystem.dsGroupedCardColor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import org.json.JSONArray
import org.json.JSONObject

internal data class GroupExecutionPublication(
    val roomId: String,
    val member: GroupMemberConfig,
    val state: DotGroupExecutionUpdate,
)

internal data class DotActiveExecutionSummary(
    val label: String,
    val icon: ImageVector?,
    val waitingApproval: Boolean,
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

internal fun resolveDotToolIcon(tool: ToolRecord): ImageVector {
    val norm = tool.name.ifBlank { tool.kind }.trim().lowercase()
    return when {
        isDotTerminalTool(tool) || norm.contains("bash") || norm.contains("shell") || norm.contains("terminal") ->
            DsRoundedIcons.Terminal
        norm.contains("video_") || norm.contains("listen_audio") || norm.contains("transcribe") || norm.contains("voiceover") ->
            DsRoundedIcons.Video
        norm.contains("search") || norm.contains("grep") || norm.contains("find") || norm.contains("list") ->
            DsRoundedIcons.Search
        norm.contains("edit") || norm.contains("write") || norm.contains("patch") ->
            DsRoundedIcons.Edit
        norm.contains("file") || norm.contains("dir") || norm.contains("read") ->
            DsRoundedIcons.Folder
        norm.contains("code") || norm.contains("git") ->
            DsRoundedIcons.Code
        else -> DsRoundedIcons.Mcp
    }
}

internal fun resolveDotToolNotoCodepoint(tool: ToolRecord): String {
    val norm = tool.name.ifBlank { tool.kind }.trim().lowercase()
    return when {
        norm.contains("browser") || norm.contains("web") || norm.contains("fetch") ||
            norm.contains("url") || norm.contains("http") || norm.contains("crawl") ||
            norm.contains("navigate") || norm.contains("playwright") || norm.contains("chrome") ->
            "1f30f"
        norm.contains("build") || norm.contains("pack") || norm.contains("bundle") ||
            norm.contains("compile") || norm.contains("apk") || norm.contains("gradle") ||
            norm.contains("cargo") || norm.contains("release") || norm.contains("zip") ||
            norm.contains("archive") ->
            "1f4e6"
        norm.contains("video_") || norm.contains("listen_audio") || norm.contains("transcribe") ||
            norm.contains("voiceover") || norm.contains("media") || norm.contains("render") ->
            "1f3ac"
        norm.contains("image") || norm.contains("photo") || norm.contains("vision") ||
            norm.contains("screenshot") || norm.contains("camera") || norm.contains("draw") ->
            "1f4f7"
        norm.contains("search") || norm.contains("grep") || norm.contains("find") ||
            norm.contains("query") || norm.contains("lookup") || norm.contains("list") ->
            "1f50e"
        norm.contains("phone") || norm.contains("device") || norm.contains("screen") ||
            norm.contains("tap") || norm.contains("swipe") || norm.contains("display") ||
            norm.contains("accessibility") ->
            "1f933"
        norm.contains("memory") || norm.contains("recall") || norm.contains("context") ||
            norm.contains("knowledge") || norm.contains("keep") ->
            "1f9e0"
        norm.contains("schedule") || norm.contains("timer") || norm.contains("cron") ||
            norm.contains("reminder") || norm.contains("calendar") || norm.contains("task") ->
            "23f0"
        norm.contains("subagent") || norm.contains("delegate") || norm.contains("team") ||
            norm.contains("peer") || norm.contains("collab") || norm.contains("chat") ||
            norm.contains("message") ->
            "1f91d"
        norm.contains("chart") || norm.contains("sheet") || norm.contains("excel") ||
            norm.contains("csv") || norm.contains("metric") || norm.contains("analytics") ->
            "1f4ca"
        norm.contains("approval") || norm.contains("confirm") || norm.contains("security") ||
            norm.contains("permission") || norm.contains("auth") ->
            "270b"
        norm.contains("edit") || norm.contains("write") || norm.contains("patch") ||
            norm.contains("refactor") || norm.contains("replace") || norm.contains("fix") ->
            "1f6e0_fe0f"
        isDotTerminalTool(tool) || norm.contains("bash") || norm.contains("shell") ||
            norm.contains("terminal") || norm.contains("exec") || norm.contains("test") ||
            norm.contains("lint") ->
            "1f4bb"
        norm.contains("file") || norm.contains("dir") || norm.contains("read") ||
            norm.contains("doc") || norm.contains("pdf") || norm.contains("note") ->
            "1f4da"
        norm.contains("git") || norm.contains("sync") || norm.contains("diff") ||
            norm.contains("merge") || norm.contains("branch") ->
            "2699_fe0f"
        else -> "2699_fe0f"
    }
}

/** Status animation follows real native pending requests or an active native tool only. */
internal fun resolveDotTypingNotoCodepoint(hasRequest: Boolean, activeTool: ToolRecord?): String? =
    when {
        hasRequest -> "270b"
        activeTool != null && ExecutionState.fromLegacyStatus(activeTool.status).isActive -> resolveDotToolNotoCodepoint(activeTool)
        else -> null
    }

private val DOT_IDLE_THINKING_POOL = listOf(
    "1f914",     // 🤔 Thinking
    "1f9d0",     // 🧐 Monocle
    "1f9e0",     // 🧠 Brain
    "270d_fe0f", // ✍️ Writing
    "1f440",     // 👀 Eyes
    "2728",      // ✨ Sparkles
)

private val DOT_IDLE_NIGHT_POOL = listOf(
    "1f989", // 🦉 Owl
    "2615",  // ☕ Coffee
    "1f31d", // 🌕 Full Moon
)

private val DOT_IDLE_EASTER_EGG_POOL = listOf(
    "1f92f", // 🤯 Mind Blown
    "1f47e", // 👾 Arcade
    "1f984", // 🦄 Unicorn
    "1fae0", // 🫠 Melting
    "1f409", // 🐉 Dragon
)

/**
 * Picks a deterministic animated Noto emoji for pure thinking / queued waiting bubbles
 * (when no real tool or approval request is active). Includes late-night (00:00-04:59)
 * flavor and a ~8% rare easter-egg chance, plus tap-to-cycle via [tapOffset].
 */
internal fun resolveDotIdleThinkingNotoCodepoint(
    seedKey: String,
    tapOffset: Int = 0,
    hourOfDay: Int = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY),
): String {
    val baseHash = (seedKey.hashCode().toLong() and 0x7fffffffL)
    val isLateNight = hourOfDay in 0..4
    if (tapOffset <= 0) {
        if ((baseHash % 100L) < 8L) {
            return DOT_IDLE_EASTER_EGG_POOL[((baseHash / 100L) % DOT_IDLE_EASTER_EGG_POOL.size).toInt()]
        }
        val pool = if (isLateNight) DOT_IDLE_THINKING_POOL + DOT_IDLE_NIGHT_POOL else DOT_IDLE_THINKING_POOL
        return pool[(baseHash % pool.size).toInt()]
    }
    val fullPool = if (isLateNight) {
        DOT_IDLE_THINKING_POOL + DOT_IDLE_NIGHT_POOL + DOT_IDLE_EASTER_EGG_POOL
    } else {
        DOT_IDLE_THINKING_POOL + DOT_IDLE_EASTER_EGG_POOL
    }
    val idx = ((baseHash + tapOffset.toLong()) % fullPool.size).toInt()
    return fullPool[idx]
}

internal fun resolveActiveDotExecution(
    publications: Map<String, GroupExecutionPublication>,
    roomId: String,
    resources: Resources,
): DotActiveExecutionSummary? {
    val roomPubs = publications.values.filter { it.roomId == roomId }
    if (roomPubs.isEmpty()) return null
    if (roomPubs.any { it.state.requests.isNotEmpty() }) {
        return DotActiveExecutionSummary(
            label = resources.getString(R.string.team_dot_header_status_approval),
            icon = DsRoundedIcons.Security,
            waitingApproval = true,
        )
    }
    val activeTool = roomPubs.asReversed().firstNotNullOfOrNull { pub ->
        visibleDotExecutionTools(pub.state.tools).lastOrNull {
            ExecutionState.fromLegacyStatus(it.status).isActive
        }
    } ?: return null
    return DotActiveExecutionSummary(
        label = formatDotToolDisplayName(activeTool, resources),
        icon = resolveDotToolIcon(activeTool),
        waitingApproval = false,
    )
}

/** The header observes only its room's public summary, not every terminal-output update. */
internal fun Flow<Map<String, GroupExecutionPublication>>.forDotExecutionHeader(
    roomId: String,
    summarize: (Map<String, GroupExecutionPublication>) -> DotActiveExecutionSummary?,
): Flow<DotActiveExecutionSummary?> =
    forDotExecutionRoom(roomId).map(summarize).distinctUntilChanged()

@Composable
internal fun rememberDotActiveExecution(
    controller: TeamDotController, roomId: String,
): DotActiveExecutionSummary? {
    val resources = LocalContext.current.resources
    val configuration = LocalConfiguration.current
    val projection = remember(controller, roomId, resources, configuration) {
        controller.group.executions.forDotExecutionHeader(roomId) {
            resolveActiveDotExecution(it, roomId, resources)
        }
    }
    val initial = remember(controller, roomId, resources, configuration) {
        resolveActiveDotExecution(controller.group.executions.value, roomId, resources)
    }
    val summary by key(roomId, configuration) {
        projection.collectAsStateWithLifecycle(initialValue = initial)
    }
    return summary
}

@Composable
internal fun TeamDotGroupNativeRequests(
    controller: TeamDotController,
    roomId: String,
    modifier: Modifier = Modifier,
) {
    val scopedPublicationsFlow = remember(controller, roomId) {
        controller.group.executions.forDotExecutionRoom(roomId)
    }
    val initialPublications = remember(controller, roomId) {
        controller.group.executions.value.filterValues { it.roomId == roomId }
    }
    val publications by key(roomId) {
        scopedPublicationsFlow.collectAsStateWithLifecycle(initialValue = initialPublications)
    }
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
        val approvals = requests.filterIsInstance<UnifiedChatRequest.Approval>()
        if (approvals.isNotEmpty()) {
            val approvalItems = approvals.map { req ->
                req.approval.toApprovalItem(member.agentKind, resources, req.raw.kind) { _, choice ->
                    if (choice != null) submit(req, result = UnifiedChatRequestPayloads.approvalResult(choice))
                    else submit(req, error = UnifiedChatRequestPayloads.approvalCancelError())
                }
            }
            val firstApproval = approvalItems.first()
            TeamDotApprovalBubble(
                senderName = member.displayName,
                item = firstApproval,
                isSubmitting = firstApproval.key in submitting,
                modifier = modifier,
            )
        } else {
            Column(modifier = modifier.fillMaxWidth()) {
                Text(
                    text = member.displayName,
                    modifier = Modifier.padding(bottom = AgclioDesign.spacing.xxs),
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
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
}

/**
 * Fused single-bubble permission approval for DOT: plain chat bubble surface
 * (no alert border or dialog chrome) with two solid pill buttons embedded inside.
 */
@Composable
private fun TeamDotApprovalBubble(
    senderName: String,
    item: ApprovalItem,
    isSubmitting: Boolean,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val spacing = AgclioDesign.spacing
    val bubbleShape = DsSquircleShape(AgclioDesign.radii.lg)
    val denyLabel = item.denyLabel?.takeIf { it.isNotBlank() }
        ?: stringResource(R.string.team_dot_approval_deny)

    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.Start,
    ) {
        if (senderName.isNotBlank()) {
            Text(
                text = senderName,
                style = MaterialTheme.typography.labelSmall,
                color = scheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = spacing.sm, bottom = spacing.xxs),
            )
        }
        Column(
            modifier = Modifier
                .widthIn(max = 296.dp)
                .fillMaxWidth(0.84f)
                .clip(bubbleShape)
                .background(dsGroupedCardColor())
                .padding(horizontal = 14.dp, vertical = 11.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = item.title,
                    style = teamDotMessageTextStyle(),
                    color = scheme.onSurface,
                )
                val detail = item.preview?.trim()?.takeIf { it.isNotEmpty() }
                    ?: item.target?.trim()?.takeIf { it.isNotEmpty() }
                    ?: item.subtitle?.trim()?.takeIf { it.isNotEmpty() }
                if (detail != null) {
                    Text(
                        text = detail,
                        style = AgclioDesign.typography.rowSubtitle,
                        color = scheme.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            // The common mapper already projects native choices. Preserve every
            // offered decision (including scoped grants) instead of silently forcing once.
            val nativeActions = item.nativeActions
            if (nativeActions != null) {
                nativeActions.forEach { (choice, kind) ->
                    DsButton(
                        text = choice.label,
                        onClick = choice.onClick,
                        kind = kind,
                        enabled = !isSubmitting,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    choice.description?.takeIf { it.isNotBlank() }?.let {
                        Text(it, style = AgclioDesign.typography.rowSubtitle, color = scheme.onSurfaceVariant)
                    }
                }
            } else {
                (listOfNotNull(item.sessionChoice) + item.always + item.secondary).forEach { choice ->
                    DsButton(
                        text = choice.label,
                        onClick = choice.onClick,
                        kind = DsButtonKind.SECONDARY,
                        enabled = !isSubmitting,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    choice.description?.takeIf { it.isNotBlank() }?.let {
                        Text(it, style = AgclioDesign.typography.rowSubtitle, color = scheme.onSurfaceVariant)
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .alpha(if (isSubmitting) 0.55f else 1f),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(36.dp)
                            .clip(CircleShape)
                            .background(scheme.primary)
                            .clickable(
                                enabled = !isSubmitting,
                                role = Role.Button,
                                onClickLabel = item.primary.label,
                                onClick = item.primary.onClick,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = item.primary.label,
                            style = AgclioDesign.typography.rowTitle.copy(fontWeight = FontWeight.SemiBold),
                            color = scheme.onPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(36.dp)
                            .clip(CircleShape)
                            .background(scheme.surfaceContainerHighest)
                            .clickable(
                                enabled = !isSubmitting,
                                role = Role.Button,
                                onClickLabel = denyLabel,
                                onClick = { item.onDeny(null) },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = denyLabel,
                            style = AgclioDesign.typography.rowTitle.copy(fontWeight = FontWeight.Medium),
                            color = scheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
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

