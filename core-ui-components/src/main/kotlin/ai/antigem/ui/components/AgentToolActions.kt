package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType

/** Keep shell wrappers intact; only explicit Python here-docs select Python syntax. */
internal fun toolCommandLanguage(command: String, shell: Boolean): String = when {
    !shell -> "text"
    Regex("""(?im)\bpython(?:3(?:\.\d+)?)?\s+(?:-\s*)?<<-?\s*['"]?\w+""").containsMatchIn(command) -> "python"
    else -> "bash"
}

private val OBSERVE_TOOL_NAMES = setOf(
    "command_status", "read_terminal", "bashoutput", "taskoutput",
    "monitor", "schedulewakeup", "sleep", "wait_agent", "wait"
)

private val SUBAGENT_TOOL_NAMES = setOf(
    "task", "agent", "spawn_agent", "invoke_subagent", "browser_subagent", "subagent"
)

fun isObserveToolCall(toolCall: ToolCall): Boolean {
    val name = toolCall.name.trim().lowercase()
    if (name in OBSERVE_TOOL_NAMES || name.contains("monitor") || name.contains("wakeup")) return true
    return toolCall.toolType == ToolType.BASH &&
        bashActionResource(toolCall.command, toolCall.name) == R.string.agclio_chat_tool_action_background_observe
}

fun isSubagentToolCall(toolCall: ToolCall): Boolean {
    val name = toolCall.name.trim().lowercase()
    return name in SUBAGENT_TOOL_NAMES || name.contains("subagent") || name.contains("collabagent")
}

/** Shared localized action label resource for any tool call across chat cards and voice call status. */
fun toolActionLabelResource(toolCall: ToolCall): Int {
    val isObserve = isObserveToolCall(toolCall)
    if (isObserve) return R.string.agclio_chat_tool_action_background_observe
    if (isSubagentToolCall(toolCall)) return R.string.agclio_chat_tool_action_subagent
    if (toolCall.toolType == ToolType.SYSTEM_NOTIFICATION || toolCall.name == "system_notice") {
        return R.string.agclio_chat_tool_action_system_event
    }
    return when (toolCall.toolType) {
        ToolType.BASH -> bashActionResource(toolCall.command, toolCall.name)
        ToolType.MCP -> R.string.agclio_chat_tool_action_mcp
        ToolType.EDIT_FILE -> R.string.agclio_chat_tool_action_edit
        ToolType.VIEW_FILE -> R.string.agclio_chat_tool_action_read
        ToolType.LIST_DIR -> R.string.agclio_chat_tool_action_directory_view
        ToolType.FIND, ToolType.GREP_SEARCH -> R.string.agclio_chat_tool_action_code_search
        ToolType.SEARCH_WEB -> R.string.agclio_chat_tool_action_web_search
        ToolType.READ_URL -> R.string.agclio_chat_tool_action_page_read
        ToolType.GENERATE_IMAGE -> R.string.agclio_chat_tool_action_image_generation
        ToolType.MATH -> R.string.agclio_chat_tool_action_calculation
        ToolType.ASK_CHOICE -> R.string.choice_questionnaire_card_questionnaire
        ToolType.SYSTEM_NOTIFICATION -> R.string.agclio_chat_tool_action_system_event
        ToolType.UNKNOWN -> R.string.agclio_chat_tool_action_tool
    }
}

/** Maps common shell commands to the shared, localized action description. */
fun bashActionResource(command: String, toolName: String = ""): Int {
    val normalizedTool = toolName.trim().lowercase()
    if (normalizedTool in OBSERVE_TOOL_NAMES || normalizedTool.contains("monitor") || normalizedTool.contains("wakeup")) {
        return R.string.agclio_chat_tool_action_background_observe
    }
    val firstLine = command.lineSequence()
        .map { it.trim() }
        .firstOrNull { it.isNotBlank() && !it.startsWith("#") }
        .orEmpty()
    if (firstLine.isBlank()) return R.string.agclio_chat_tool_action_command
    val core = firstLine
        .replace(Regex("""^(?:cd\s+\S+\s*&&\s*|set\s+-[a-zA-Z]+\s*&&\s*|export\s+\S+\s*&&\s*)+"""), "")
        .replace(Regex("""^(?:env\s+)?(?:[A-Za-z_][A-Za-z0-9_]*=\S+\s+)+"""), "")
        .replace(Regex("""^timeout\s+(?:--\S+\s+|-\S+\s+)*\S+\s+"""), "")
        .trim()
        .lowercase()
    return when {
        Regex("""^(sleep|watch|wait)\b""").containsMatchIn(core) ||
            core.startsWith("command status") ||
            Regex("""\btail\s+.*(-f|--follow)\b""").containsMatchIn(core) ||
            Regex("""\badb\s+logcat\b""").containsMatchIn(core) ||
            Regex("""\b(docker(?:\s+compose)?\s+logs|journalctl)\b.*(-f|--follow)""").containsMatchIn(core) ->
            R.string.agclio_chat_tool_action_background_observe
        Regex("""(^|\s)(\.?/?gradlew?|mvn|cargo\s+build|npm\s+run\s+build|yarn\s+build|pnpm\s+build|cmake|make|xcodebuild)\b""").containsMatchIn(core) &&
            !Regex("""\b(test|check|lint|ktlint)\b""").containsMatchIn(core) -> R.string.agclio_chat_tool_action_project_build
        Regex("""\b(pytest|jest|vitest|cargo\s+test|go\s+test|(?:npm|yarn|pnpm)\s+test|connectedandroidtest|testdebugunittest)\b""").containsMatchIn(core) ||
            (core.contains("gradle") && Regex("""\b(test|check)\b""").containsMatchIn(core)) -> R.string.agclio_chat_tool_action_test_run
        Regex("""^(npm|yarn|pnpm|pip|pip3|uv|brew|apt|apt-get|cargo)\s+(install|add|sync|update|upgrade)\b""").containsMatchIn(core) ->
            R.string.agclio_chat_tool_action_dependency_install
        Regex("""^git\s+push\b""").containsMatchIn(core) -> R.string.agclio_chat_tool_action_code_push
        Regex("""^git\s+(pull|fetch|clone)\b""").containsMatchIn(core) -> R.string.agclio_chat_tool_action_code_sync
        Regex("""^git\s+(commit|merge|rebase|cherry-pick|apply|format-patch)\b""").containsMatchIn(core) -> R.string.agclio_chat_tool_action_change_commit
        Regex("""^git\s+(status|diff|log|show|branch)\b""").containsMatchIn(core) ||
            Regex("""^(eslint|ktlint|detekt|ruff|mypy|tsc|prettier|checkstyle|flake8|golangci-lint)\b""").containsMatchIn(core) ||
            (core.contains("gradle") && Regex("""\b(lint|ktlint)\b""").containsMatchIn(core)) -> R.string.agclio_chat_tool_action_code_inspect
        Regex("""^(rg|grep|ag|ack|find|fd)\b""").containsMatchIn(core) -> R.string.agclio_chat_tool_action_code_search
        Regex("""^(cat|head|tail|nl|wc|stat|bat)\b""").containsMatchIn(core) ||
            Regex("""^sed\s+-n\b""").containsMatchIn(core) -> R.string.agclio_chat_tool_action_read
        Regex("""^(ls|ll|la|tree|du|pwd)\b""").containsMatchIn(core) -> R.string.agclio_chat_tool_action_directory_view
        Regex("""^adb\b""").containsMatchIn(core) -> R.string.agclio_chat_tool_action_device_debug
        Regex("""^(curl|wget|gh)\b""").containsMatchIn(core) -> R.string.agclio_chat_tool_action_network_request
        else -> R.string.agclio_chat_tool_action_command
    }
}
