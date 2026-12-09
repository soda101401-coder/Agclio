package ai.antigem.ui.dsh

import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChoiceOption
import ai.antigem.domain.model.ChoiceQuestion
import ai.antigem.domain.model.ChoiceQuestionnaire
import ai.antigem.protocol.dsh.DshApprovalRequest
import ai.antigem.protocol.dsh.DshUserQuestionRequest
import ai.antigem.ui.agents.ApprovalChoice
import ai.antigem.ui.agents.ApprovalItem
import ai.antigem.ui.designsystem.DsRoundedIcons
import androidx.compose.ui.graphics.vector.ImageVector
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Projects pending DeepSeek Harness (`dsh web`) tool approval requests into shared
 * [ApprovalItem] rows rendered by [ai.antigem.ui.agents.AgentApprovalPanel].
 */
internal fun dshApprovalItems(
    pending: List<DshApprovalRequest>,
    backend: DshChatBackend,
): List<ApprovalItem> = pending.map { req ->
    val (icon, title) = dshApprovalTitle(req.toolName)
    val command = (req.rawPayload["command"] as? JsonPrimitive)?.contentOrNull
    val path = (req.rawPayload["path"] as? JsonPrimitive)?.contentOrNull
        ?: (req.rawPayload["filePath"] as? JsonPrimitive)?.contentOrNull
    val preview = when {
        !command.isNullOrBlank() -> "$ $command"
        req.description.isBlank() && req.rawPayload.isNotEmpty() -> req.rawPayload.toString().take(240)
        else -> null
    }
    ApprovalItem(
        key = req.eventId,
        agent = AgentKind.DSH,
        icon = icon,
        title = title,
        subtitle = req.description.ifBlank { req.toolName }.takeIf { it.isNotBlank() },
        target = path?.takeIf { it.isNotBlank() },
        preview = preview,
        primary = ApprovalChoice("允许") {
            backend.respondApproval(req.eventId, allow = true)
        },
        always = emptyList(),
        denyPlaceholder = "告诉 DeepSeek 该怎么做（可选）",
        onDeny = { reason ->
            backend.respondApproval(
                eventId = req.eventId,
                allow = false,
                reason = reason?.takeIf { it.isNotBlank() }
            )
        }
    )
}

/**
 * Projects a `dsh web` `user-questions/request` waterfall prompt into the shared
 * [ChoiceQuestionnaire] model rendered by [ai.antigem.ui.agents.AgentQuestionPanel].
 */
internal fun dshQuestionToQuestionnaire(request: DshUserQuestionRequest): ChoiceQuestionnaire =
    ChoiceQuestionnaire(
        title = "DeepSeek 需要你的回复",
        questions = listOf(
            ChoiceQuestion(
                id = request.callId.ifBlank { request.eventId },
                prompt = request.question.ifBlank { "请选择或输入回复以继续当前任务。" },
                isMultiSelect = request.options.size > 1,
                options = request.options.map { opt -> ChoiceOption(id = opt, label = opt) },
                allowCustomAnswer = true,
            )
        ),
        allowCustomNote = true,
        isBlocking = true,
    )

private fun dshApprovalTitle(toolName: String): Pair<ImageVector, String> {
    val lower = toolName.lowercase()
    return when {
        lower.contains("bash") || lower.contains("shell") || lower.contains("exec") || lower.contains("command") ->
            DsRoundedIcons.Terminal to "要执行命令吗？"
        lower.contains("edit") || lower.contains("patch") || lower.contains("replace") ->
            DsRoundedIcons.Edit to "要修改文件吗？"
        lower.contains("write") || lower.contains("create") ->
            DsRoundedIcons.Add to "要写入文件吗？"
        lower.contains("fetch") || lower.contains("http") || lower.contains("url") ->
            DsRoundedIcons.Globe to "要访问网络吗？"
        lower.contains("search") ->
            DsRoundedIcons.Search to "要执行搜索吗？"
        lower.contains("read") || lower.contains("list") || lower.contains("glob") || lower.contains("grep") ->
            DsRoundedIcons.FolderOpen to "要读取文件吗？"
        else ->
            DsRoundedIcons.Security to "允许 ${toolName.ifBlank { "工具" }}？"
    }
}
