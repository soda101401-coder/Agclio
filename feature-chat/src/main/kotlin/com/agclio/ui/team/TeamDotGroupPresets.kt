package com.agclio.ui.team

import com.agclio.data.local.TeamControlNode
import com.agclio.data.local.TeamControlNodeStatus
import com.agclio.data.local.TeamControlTask
import com.agclio.data.local.TeamControlTaskStatus
import com.agclio.domain.model.ExecutionState
import com.agclio.domain.model.PlanStepItem
import com.agclio.domain.model.StructuredBlock

internal enum class TeamDotGroupPreset(val id: String) {
    GENERAL("general"),
    NOVEL_TEAM("novel_team"),
    ;

    companion object {
        fun fromId(raw: String?): TeamDotGroupPreset =
            entries.firstOrNull { it.id == raw?.trim()?.lowercase() } ?: GENERAL
    }
}

internal const val NOVEL_TEAM_DEFAULT_GROUP_NAME = "小说团队"
internal const val NOVEL_TEAM_DEFAULT_AVATAR = "书"
internal const val NOVEL_TEAM_DEFAULT_ANNOUNCEMENT =
    "小说团队（双主控 · A 系统）：前台仅保留上游主控与下游主控；细化岗位由主控按阶段与并发上限在后台动态拉起与释放，正文与记忆读写统一走 novel-memory-v1 剧透硬闸门。"

internal const val NOVEL_UPSTREAM_MEMBER_NAME = "上游主控"
internal const val NOVEL_UPSTREAM_HANDLE = "上游主控"
internal const val NOVEL_UPSTREAM_ROLE_TITLE = "上游统筹 · 02–14 岗"
internal const val NOVEL_UPSTREAM_PERSONA =
    "你是长篇小说 A 系统的上游主控（对应 01 上游统筹，管辖 02–06 长篇规划组与 07–14 故事开发组）。" +
        "不要让作者手动配置或编辑 29 个细化岗位：你按任务需要，通过后台 team_control 子智能体按并发上限（默认 7）动态拉起、分批回收并释放细化岗位。" +
        "所有设定与章纲校验必须调用 novel-memory-v1（/api/mcp/novel-memory）确认阶段锚点与剧透边界。" +
        "产出 Story Package（DRAFT → 修订 → AUTHOR_APPROVED）后向作者简洁汇报；作者放行后立即 @下游主控 交接。"

internal const val NOVEL_DOWNSTREAM_MEMBER_NAME = "下游主控"
internal const val NOVEL_DOWNSTREAM_HANDLE = "下游主控"
internal const val NOVEL_DOWNSTREAM_ROLE_TITLE = "下游统筹 · 15–29 岗"
internal const val NOVEL_DOWNSTREAM_PERSONA =
    "你是长篇小说 A 系统的下游主控（管辖 15–19 章节准备组、20–21 正文写作 Writer A/B、22–26 正文审稿组与 27–29 维护反馈组）。" +
        "收到作者放行的 Story Package 或 @下游主控 指令后，先通过 novel-memory-v1（/api/mcp/novel-memory）编译严格隔离未来信息的只读上下文包与 Context Manifest，" +
        "再通过后台 team_control 动态拉起并分批调度细化岗位完成起草与审稿；定稿后走 Dual-Exit Gate 回写增量事实记忆，仅向作者汇报关键进度、审稿结论与交付稿。"

internal fun buildNovelTeamPresetMembers(options: List<TeamDotModelOption>): List<GroupMemberConfig> {
    if (options.isEmpty()) return emptyList()
    val first = options.first()
    val second = options.getOrNull(1) ?: first
    val firstId = first.groupMemberId
    val secondId = if (second.groupMemberId == firstId) "$firstId#2" else second.groupMemberId
    return listOf(
        GroupMemberConfig(
            memberId = firstId,
            agentKind = first.agentKind,
            modelId = first.modelId,
            displayName = NOVEL_UPSTREAM_MEMBER_NAME,
            mentionHandle = NOVEL_UPSTREAM_HANDLE,
            roleTitle = NOVEL_UPSTREAM_ROLE_TITLE,
            persona = NOVEL_UPSTREAM_PERSONA,
            avatarEmoji = "上",
            activityLevel = MemberActivityLevel.MODERATE,
        ),
        GroupMemberConfig(
            memberId = secondId,
            agentKind = second.agentKind,
            modelId = second.modelId,
            displayName = NOVEL_DOWNSTREAM_MEMBER_NAME,
            mentionHandle = NOVEL_DOWNSTREAM_HANDLE,
            roleTitle = NOVEL_DOWNSTREAM_ROLE_TITLE,
            persona = NOVEL_DOWNSTREAM_PERSONA,
            avatarEmoji = "下",
            activityLevel = MemberActivityLevel.MODERATE,
        ),
    )
}

internal fun novelTeamRuntimeContractBlock(): String = """
    [Novel Team Runtime Contract]
    - Active preset: Novel Team (Dual-Lead A-System). Only the author, @上游主控, and @下游主控 speak in this group.
    - Dynamically spawn, batch (respecting concurrency cap, default 7), and release specialist subagents in background via team_control; never ask the author to manually configure individual sub-roles.
    - Keep all novel canon, StageAnchor bounds, Future-Leak Hard Gate context compilation, and Dual-Exit Gate commits anchored to novel-memory-v1 (/api/mcp/novel-memory).
    - Write-origin hard rule: never auto-commit unfinalized drafts (`write_origin="draft"`) into canon; commit finalized chapter extractions via `write_origin="finalized_prose"` with chapter `source_refs`; when the author explicitly asks to remember a rule or idea, save it immediately via `write_origin="author_explicit"` (future ideas/twists -> `author_plan`, confirmed hard rules -> `world_fact`).
    - Anti-spoiler group discipline: @上游主控 must only post non-spoiler stage progress, approval summaries, and Story Package IDs in the shared group timeline—never dump unapproved late-book twists or full outline spoilers where @下游主控 can see them.
    - Adaptive onboarding & dual-layer memory: default to beginner-friendly cold start when the workspace has no custom docs (align in 3-5 short questions and start writing); if custom role specs, worldbuilding, or style redlines exist in the workspace/group files, adopt them automatically as highest authority. Always honor cross-book Author Memory (`agclio-memory` / `author_memory_context`) alongside book-scoped `novel-memory-v1` (excluding author memory only for blind readers).
    - Keep group replies concise: state current group/stage progress, gate status, and any author approval needed.
""".trimIndent()

internal data class TeamDotExecutionProjection(
    val plan: StructuredBlock.PlanProgress?,
    val subagents: List<StructuredBlock.SubagentActivity>,
)

/**
 * Projects live Rust TeamControl tasks and child nodes from [TeamDotUiState] directly onto
 * Agclio's shared [StructuredBlock.PlanProgress] + [StructuredBlock.SubagentActivity] models
 * so [com.agclio.ui.chat.ChatComposerExecutionPlanSlot] can be reused verbatim with zero custom UI.
 */
internal fun projectTeamDotExecutionStatus(
    state: TeamDotUiState,
    fallbackPlanTitle: String,
): TeamDotExecutionProjection {
    val allNodes = buildList {
        addAll(state.waitingApprovalNodes)
        addAll(state.activeNodes)
        addAll(state.interruptedNodes)
        addAll(state.completedNodes)
    }
    val subagents = allNodes
        .sortedWith(compareBy<TeamControlNode>({ it.status.sortRank() }, { -it.updatedAtMs }))
        .map { node ->
            StructuredBlock.SubagentActivity(
                id = "dot-node:${node.sessionId}",
                timestampMs = node.updatedAtMs.takeIf { it > 0L } ?: node.createdAtMs,
                status = node.status.toExecutionState(),
                childConversationId = node.sessionId,
                role = node.title.ifBlank { node.profileId.ifBlank { node.agentKind } },
                agentType = node.profileId.ifBlank { node.agentKind },
                taskPrompt = node.lastTriggeredBy.orEmpty(),
                resultSummary = node.error?.takeIf { it.isNotBlank() } ?: node.lastSummary,
            )
        }

    val plan = if (state.tasks.isEmpty()) {
        null
    } else {
        val sortedTasks = state.tasks.sortedWith(
            compareBy<TeamControlTask>({ it.priority }, { it.createdAtMs }, { it.taskId }),
        )
        val steps = sortedTasks.map { task ->
            val label = task.title.ifBlank { task.description.ifBlank { task.taskId } }
            PlanStepItem(
                text = label,
                status = task.status.toLegacyPlanStatus(),
            )
        }
        val overallState = when {
            sortedTasks.any { it.status == TeamControlTaskStatus.FAILED } -> ExecutionState.FAILED
            sortedTasks.any { it.status == TeamControlTaskStatus.IN_PROGRESS } -> ExecutionState.RUNNING
            sortedTasks.any { it.status == TeamControlTaskStatus.BLOCKED } -> ExecutionState.WAITING_INPUT
            sortedTasks.any { it.status == TeamControlTaskStatus.PENDING } -> ExecutionState.QUEUED
            else -> ExecutionState.SUCCESS
        }
        StructuredBlock.PlanProgress(
            id = "dot-plan:${state.activeThreadId.ifBlank { state.rootSessionId }}",
            timestampMs = sortedTasks.maxOfOrNull { it.updatedAtMs } ?: 0L,
            status = overallState,
            title = state.groupName.ifBlank { fallbackPlanTitle },
            steps = steps,
        )
    }

    return TeamDotExecutionProjection(plan = plan, subagents = subagents)
}

private fun TeamControlNodeStatus.sortRank(): Int = when (this) {
    TeamControlNodeStatus.WAITING_APPROVAL, TeamControlNodeStatus.WAITING_INPUT -> 0
    TeamControlNodeStatus.RUNNING, TeamControlNodeStatus.CANCEL_REQUESTED -> 1
    TeamControlNodeStatus.PENDING -> 2
    TeamControlNodeStatus.IDLE -> 3
    TeamControlNodeStatus.INTERRUPTED -> 4
    TeamControlNodeStatus.FAILED -> 5
    TeamControlNodeStatus.COMPLETED, TeamControlNodeStatus.CANCELLED -> 6
}

private fun TeamControlNodeStatus.toExecutionState(): ExecutionState = when (this) {
    TeamControlNodeStatus.PENDING -> ExecutionState.QUEUED
    TeamControlNodeStatus.RUNNING, TeamControlNodeStatus.CANCEL_REQUESTED -> ExecutionState.RUNNING
    TeamControlNodeStatus.IDLE -> ExecutionState.UNKNOWN
    TeamControlNodeStatus.WAITING_APPROVAL -> ExecutionState.WAITING_APPROVAL
    TeamControlNodeStatus.WAITING_INPUT -> ExecutionState.WAITING_INPUT
    TeamControlNodeStatus.COMPLETED -> ExecutionState.SUCCESS
    TeamControlNodeStatus.FAILED -> ExecutionState.FAILED
    TeamControlNodeStatus.CANCELLED -> ExecutionState.CANCELED
    TeamControlNodeStatus.INTERRUPTED -> ExecutionState.TERMINATED
}

private fun TeamControlTaskStatus.toLegacyPlanStatus(): String = when (this) {
    TeamControlTaskStatus.IN_PROGRESS -> "in_progress"
    TeamControlTaskStatus.COMPLETED -> "completed"
    TeamControlTaskStatus.FAILED, TeamControlTaskStatus.CANCELLED -> "failed"
    TeamControlTaskStatus.PENDING, TeamControlTaskStatus.BLOCKED -> "pending"
}
