package ai.antigem.ui.chat

import android.content.Context
import ai.antigem.core.resources.R
import ai.antigem.data.remote.SlashCommandItem
import ai.antigem.domain.model.AgentKind
import java.util.Locale

/** Presentation only: a translated label can never change the command sent to an Agent. */
internal data class SlashCommandPresentation(val label: String?, val description: String) {
    fun matches(item: SlashCommandItem, query: String): Boolean {
        val term = query.trim().removePrefix("/")
        return term.isBlank() || sequenceOf(item.name, item.command, item.description, item.argumentHint,
            item.pluginName.orEmpty(), label.orEmpty(), description).any { it.contains(term, ignoreCase = true) }
    }
}

private data class SlashText(val label: Int, val description: Int)
private data class InlineSlashText(
    val zhLabel: String,
    val zhDescription: String,
    val enLabel: String,
    val enDescription: String,
)

private val slashTexts = mapOf(
    "compact" to SlashText(R.string.slash_compact_label, R.string.slash_compact_description),
    "plan" to SlashText(R.string.slash_plan_label, R.string.slash_plan_description),
    "review" to SlashText(R.string.slash_review_label, R.string.slash_review_description),
    "goal" to SlashText(R.string.slash_goal_label, R.string.slash_goal_description),
    "fork" to SlashText(R.string.slash_fork_label, R.string.slash_fork_description),
    "model" to SlashText(R.string.slash_model_label, R.string.slash_model_description),
    "effort" to SlashText(R.string.slash_effort_label, R.string.slash_effort_description),
    "permissions" to SlashText(R.string.slash_permissions_label, R.string.slash_permissions_description),
    "usage" to SlashText(R.string.slash_usage_label, R.string.slash_usage_description),
    "cost" to SlashText(R.string.slash_cost_label, R.string.slash_cost_description),
    "context" to SlashText(R.string.slash_context_label, R.string.slash_context_description),
    "status" to SlashText(R.string.slash_status_label, R.string.slash_status_description),
    "mcp" to SlashText(R.string.slash_mcp_label, R.string.slash_mcp_description),
    "plugins" to SlashText(R.string.slash_plugins_label, R.string.slash_plugins_description),
    "skills" to SlashText(R.string.slash_skills_label, R.string.slash_skills_description),
    "hooks" to SlashText(R.string.slash_hooks_label, R.string.slash_hooks_description),
    "memory" to SlashText(R.string.slash_memory_label, R.string.slash_memory_description),
    "new" to SlashText(R.string.slash_new_label, R.string.slash_new_description),
    "resume" to SlashText(R.string.slash_resume_label, R.string.slash_resume_description),
    "rename" to SlashText(R.string.slash_rename_label, R.string.slash_rename_description),
    "archive" to SlashText(R.string.slash_archive_label, R.string.slash_archive_description),
    "agents" to SlashText(R.string.slash_agents_label, R.string.slash_agents_description),
    "subagents" to SlashText(R.string.slash_subagents_label, R.string.slash_subagents_description),
    "ps" to SlashText(R.string.slash_ps_label, R.string.slash_ps_description),
    "codex_stop" to SlashText(R.string.slash_codex_stop_label, R.string.slash_codex_stop_description),
    "config" to SlashText(R.string.slash_config_label, R.string.slash_config_description),
    "login" to SlashText(R.string.slash_login_label, R.string.slash_login_description),
    "logout" to SlashText(R.string.slash_logout_label, R.string.slash_logout_description),
    "init" to SlashText(R.string.slash_init_label, R.string.slash_init_description),
    "undo" to SlashText(R.string.slash_undo_label, R.string.slash_undo_description),
    "redo" to SlashText(R.string.slash_redo_label, R.string.slash_redo_description),
    "rewind" to SlashText(R.string.slash_rewind_label, R.string.slash_rewind_description),
    "diff" to SlashText(R.string.slash_diff_label, R.string.slash_diff_description),
    "sessions" to SlashText(R.string.slash_sessions_label, R.string.slash_sessions_description),
    "btw" to SlashText(R.string.slash_btw_label, R.string.slash_btw_description),
    "boost" to SlashText(R.string.slash_boost_label, R.string.slash_boost_description),
    "swarm" to SlashText(R.string.slash_swarm_label, R.string.slash_swarm_description),
    "teamwork" to SlashText(R.string.slash_teamwork_label, R.string.slash_teamwork_description),
    "learn" to SlashText(R.string.slash_learn_label, R.string.slash_learn_description),
    "grill_me" to SlashText(R.string.slash_grill_me_label, R.string.slash_grill_me_description),
    "fast" to SlashText(R.string.slash_fast_label, R.string.slash_fast_description),
    "output_style" to SlashText(R.string.slash_output_style_label, R.string.slash_output_style_description),
    "doctor" to SlashText(R.string.slash_doctor_label, R.string.slash_doctor_description),
    "help" to SlashText(R.string.slash_help_label, R.string.slash_help_description),
    "export" to SlashText(R.string.slash_export_label, R.string.slash_export_description),
    "copy" to SlashText(R.string.slash_copy_label, R.string.slash_copy_description),
    "statusline" to SlashText(R.string.slash_statusline_label, R.string.slash_statusline_description),
    "agents_claude" to SlashText(R.string.slash_agents_claude_label, R.string.slash_agents_claude_description),
    "agents_codex" to SlashText(R.string.slash_agents_codex_label, R.string.slash_agents_codex_description)
)

private val inlineSlashTexts = mapOf(
    "record" to InlineSlashText(
        zhLabel = "语音录制",
        zhDescription = "录制语音并转写为输入内容",
        enLabel = "Voice dictation",
        enDescription = "Record voice dictation into the prompt",
    ),
    "voice" to InlineSlashText(
        zhLabel = "语音模式",
        zhDescription = "配置或切换语音听写与对话模式",
        enLabel = "Voice mode",
        enDescription = "Configure or toggle voice dictation and conversation mode",
    ),
    "credentials" to InlineSlashText(
        zhLabel = "凭据管理",
        zhDescription = "查看和管理插件与服务凭据",
        enLabel = "Credentials",
        enDescription = "View and manage plugin and service credentials",
    ),
    "thinking" to InlineSlashText(
        zhLabel = "思考过程",
        zhDescription = "切换或配置模型思考过程展示",
        enLabel = "Thinking",
        enDescription = "Toggle or configure model thinking display",
    ),
    "projects" to InlineSlashText(
        zhLabel = "项目管理",
        zhDescription = "查看、创建或切换工作区与云端项目",
        enLabel = "Projects",
        enDescription = "View, create, or switch workspace and cloud projects",
    ),
)

private val slashKeys = mapOf(
    AgentKind.AGY to mapOf(
        "compact" to "compact",
        "plan" to "plan",
        "goal" to "goal",
        "boost" to "boost",
        "swarm" to "swarm",
        "teamwork" to "teamwork",
        "learn" to "learn",
        "grill-me" to "grill_me",
        "model" to "model",
        "effort" to "effort",
        "thinking" to "thinking",
        "usage" to "usage",
        "quota" to "usage",
        "context" to "context",
        "mcp" to "mcp",
        "plugin" to "plugins",
        "plugins" to "plugins",
        "skills" to "skills",
        "hooks" to "hooks",
        "credentials" to "credentials",
        "projects" to "projects",
        "agents" to "agents",
        "config" to "config",
        "diff" to "diff",
        "btw" to "btw",
        "rewind" to "rewind",
        "record" to "record",
        "voice" to "voice",
        "fork" to "fork",
        "resume" to "resume",
        "rename" to "rename",
        "help" to "help"
    ),
    AgentKind.CODEX to mapOf(
        "compact" to "compact",
        "plan" to "plan",
        "review" to "review",
        "goal" to "goal",
        "fork" to "fork",
        "model" to "model",
        "models" to "model",
        "permissions" to "permissions",
        "usage" to "usage",
        "limits" to "usage",
        "status" to "status",
        "mcp" to "mcp",
        "plugins" to "plugins",
        "skills" to "skills",
        "hooks" to "hooks",
        "memories" to "memory",
        "new" to "new",
        "clear" to "new",
        "resume" to "resume",
        "rename" to "rename",
        "archive" to "archive",
        "agents" to "agents_codex",
        "subagents" to "subagents",
        "ps" to "ps",
        "stop" to "codex_stop",
        "clean" to "codex_stop",
        "config" to "config",
        "login" to "login",
        "logout" to "logout",
        "init" to "init",
        "diff" to "diff",
        "btw" to "btw",
        "side" to "btw",
        "export" to "export",
        "copy" to "copy",
        "statusline" to "statusline"
    ),
    AgentKind.CLAUDE to mapOf(
        "compact" to "compact",
        "plan" to "plan",
        "review" to "review",
        "model" to "model",
        "effort" to "effort",
        "permissions" to "permissions",
        "allowed-tools" to "permissions",
        "usage" to "usage",
        "cost" to "cost",
        "context" to "context",
        "status" to "status",
        "mcp" to "mcp",
        "plugin" to "plugins",
        "plugins" to "plugins",
        "skills" to "skills",
        "hooks" to "hooks",
        "memory" to "memory",
        "clear" to "new",
        "new" to "new",
        "resume" to "resume",
        "rename" to "rename",
        "fork" to "fork",
        "agents" to "agents_claude",
        "config" to "config",
        "login" to "login",
        "logout" to "logout",
        "init" to "init",
        "rewind" to "rewind",
        "fast" to "fast",
        "output-style" to "output_style",
        "doctor" to "doctor",
        "help" to "help",
        "export" to "export",
        "copy" to "copy",
        "btw" to "btw",
        "statusline" to "statusline"
    ),
    AgentKind.OPENCODE to mapOf(
        "compact" to "compact",
        "summarize" to "compact",
        "init" to "init",
        "review" to "review",
        "model" to "model",
        "models" to "model",
        "agents" to "agents",
        "sessions" to "sessions",
        "new" to "new",
        "clear" to "new",
        "fork" to "fork",
        "rename" to "rename",
        "undo" to "undo",
        "redo" to "redo",
        "diff" to "diff",
        "btw" to "btw",
        "help" to "help",
        "mcp" to "mcp",
        "skills" to "skills",
        "export" to "export",
        "context" to "context",
        "status" to "status",
        "permissions" to "permissions"
    ),
    AgentKind.DSH to mapOf(
        "compact" to "compact",
        "plan" to "plan",
        "goal" to "goal",
        "model" to "model",
        "models" to "model",
        "effort" to "effort",
        "permission" to "permissions",
        "permissions" to "permissions",
        "usage" to "usage",
        "status" to "status",
        "mcp" to "mcp",
        "plugin" to "plugins",
        "plugins" to "plugins",
        "skills" to "skills",
        "new" to "new",
        "clear" to "new",
        "fork" to "fork",
        "rename" to "rename",
        "help" to "help"
    )
)

internal fun slashTextKey(agent: AgentKind?, item: SlashCommandItem): String? {
    if ((item.type != "command" && item.type != "app") || item.pluginName != null) return null
    return agent?.let { slashKeys[it] }?.get(item.command.removePrefix("/").lowercase())
}

/** Native descriptions are current session data. Local text is a fallback, not a replacement. */
internal fun slashDisplayDescription(item: SlashCommandItem, fallback: String): String =
    item.description.ifBlank { fallback }

private fun Context.prefersChineseLocale(): Boolean {
    val locale = resources.configuration.locales.takeIf { !it.isEmpty }?.get(0) ?: Locale.getDefault()
    return locale.language.equals("zh", ignoreCase = true)
}

internal fun slashCommandPresentation(context: Context, agent: AgentKind?, item: SlashCommandItem): SlashCommandPresentation {
    val key = slashTextKey(agent, item)
    val localized = key?.let(slashTexts::get)
    if (localized != null) {
        return SlashCommandPresentation(
            context.getString(localized.label),
            slashDisplayDescription(item, context.getString(localized.description))
        )
    }
    val inline = key?.let(inlineSlashTexts::get)
    if (inline != null) {
        val zh = context.prefersChineseLocale()
        val label = if (zh) inline.zhLabel else inline.enLabel
        val desc = if (zh) inline.zhDescription else inline.enDescription
        return SlashCommandPresentation(label, slashDisplayDescription(item, desc))
    }
    return SlashCommandPresentation(null, slashDisplayDescription(item, ""))
}
