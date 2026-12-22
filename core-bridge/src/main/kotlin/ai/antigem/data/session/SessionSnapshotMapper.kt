package ai.antigem.data.session

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.MetricSource
import ai.antigem.domain.model.MetricValue
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType

fun ProviderId.toAgentKind(): AgentKind = when (this) {
    ProviderId.CODEX -> AgentKind.CODEX
    ProviderId.CLAUDE -> AgentKind.CLAUDE
    ProviderId.OPENCODE -> AgentKind.OPENCODE
    ProviderId.AGY, ProviderId.ACP, ProviderId.PASEO -> AgentKind.AGY
    ProviderId.DSH -> AgentKind.DSH
}

fun RunPhase.toAgentRunPhase(): AgentRunPhase = when (this) {
    RunPhase.IDLE -> AgentRunPhase.IDLE
    RunPhase.STARTING -> AgentRunPhase.WAITING_MODEL
    RunPhase.RUNNING -> AgentRunPhase.GENERATING
    RunPhase.WAITING_APPROVAL -> AgentRunPhase.WAITING_APPROVAL
    RunPhase.CANCELLING -> AgentRunPhase.INTERRUPTED
    RunPhase.ERROR -> AgentRunPhase.FAILED
}

fun ToolRecord.toToolCall(): ToolCall {
    val mappedType = when (kind.lowercase()) {
        "bash" -> ToolType.BASH
        "edit_file" -> ToolType.EDIT_FILE
        "view_file" -> ToolType.VIEW_FILE
        "search_web" -> ToolType.SEARCH_WEB
        "mcp", "hook" -> ToolType.MCP
        else -> ToolType.UNKNOWN
    }
    return ToolCall(
        id = id,
        name = name,
        toolType = mappedType,
        command = command.orEmpty(),
        status = status,
        output = output,
        exitCode = exitCode,
    )
}

fun SessionMessage.toChatMessage(conversationId: String): ChatMessage {
    val mappedRole = when (role.lowercase()) {
        "user" -> MessageRole.USER
        "tool" -> MessageRole.TOOL
        "system" -> MessageRole.SYSTEM
        "summary" -> MessageRole.SUMMARY
        else -> MessageRole.ASSISTANT
    }
    return ChatMessage(
        id = id,
        conversationId = conversationId,
        role = mappedRole,
        content = text,
        thoughtText = thought,
        toolCalls = toolCalls.map { it.toToolCall() },
        isStreaming = streaming,
        createdAt = updatedAtMs,
        nativeTurnId = turnId,
    )
}

fun SessionSummary.toConversation(): Conversation = Conversation(
    id = key.conversationId,
    title = title.ifBlank { key.provider.wire },
    sessionId = key.conversationId,
    workingDirectory = cwd,
    updatedAt = updatedAtMs,
    agent = key.provider.toAgentKind(),
)

fun SessionSnapshot.toAgentRunSnapshot(): AgentRunSnapshot {
    val phase = runState.phase.toAgentRunPhase()
    return AgentRunSnapshot(
        conversationId = key.conversationId,
        agent = key.provider.toAgentKind(),
        displayName = key.provider.wire,
        phase = phase,
        label = runState.statusText ?: phase.defaultLabel(),
        updatedAtMs = updatedAtMs,
        notice = runState.error,
        foregroundActive = phase.isActive,
        allTasksIdle = !phase.isActive,
        pendingApprovalCount = pendingApprovals.size,
        turnId = runState.activeTurnId,
        terminalConfirmed = phase == AgentRunPhase.FAILED || phase == AgentRunPhase.IDLE,
        isCanceling = runState.phase == RunPhase.CANCELLING,
    )
}

fun SessionSnapshot.toContextWindowState(): ContextWindowState {
    if (contextState.usedTokens <= 0L && contextState.maxTokens <= 0L) {
        return ContextWindowState.EMPTY
    }
    return ContextWindowState(
        currentTokens = if (contextState.usedTokens > 0L) {
            MetricValue.exact(contextState.usedTokens.toInt(), updatedAtMs)
        } else {
            MetricValue.unknown()
        },
        maxContextTokens = if (contextState.maxTokens > 0L) {
            MetricValue.exact(contextState.maxTokens.toInt(), updatedAtMs)
        } else {
            MetricValue.unknown()
        },
        updatedAtMs = updatedAtMs,
    )
}

fun SessionSnapshot.toSessionUsageSummary(): SessionUsageSummary {
    if (usage.totalTokens <= 0L && usage.inputTokens <= 0L && usage.outputTokens <= 0L) {
        return SessionUsageSummary.EMPTY
    }
    return SessionUsageSummary(
        conversationId = key.conversationId,
        totalInputTokens = usage.inputTokens,
        totalOutputTokens = usage.outputTokens,
        totalCacheReadTokens = usage.cachedInputTokens,
        source = MetricSource.EXACT,
        updatedAtMs = updatedAtMs,
    )
}
