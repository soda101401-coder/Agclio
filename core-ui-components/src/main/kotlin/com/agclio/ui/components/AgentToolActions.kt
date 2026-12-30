package com.agclio.ui.components

import com.agclio.core.resources.R
import com.agclio.domain.model.ToolCall
import com.agclio.domain.model.ToolType

private val PYTHON_HEREDOC_REGEX = Regex("""(?im)\bpython(?:3(?:\.\d+)?)?\s+(?:-\s*)?<<-?\s*['"]?\w+""")
private val SHELL_PREFIX_CHAIN_REGEX = Regex("""^(?:cd\s+\S+\s*&&\s*|set\s+-[a-zA-Z]+\s*&&\s*|export\s+\S+\s*&&\s*)+""")
private val SHELL_ENV_PREFIX_REGEX = Regex("""^(?:env\s+)?(?:[A-Za-z_][A-Za-z0-9_]*=\S+\s+)+""")
private val SHELL_TIMEOUT_PREFIX_REGEX = Regex("""^timeout\s+(?:--\S+\s+|-\S+\s+)*\S+\s+""")
private val OBSERVE_SLEEP_WAIT_REGEX = Regex("""^(sleep|watch|wait)\b""")
private val OBSERVE_TAIL_FOLLOW_REGEX = Regex("""\btail\s+.*(-f|--follow)\b""")
private val OBSERVE_LOGCAT_REGEX = Regex("""\badb\s+logcat\b""")
private val OBSERVE_LOGS_FOLLOW_REGEX = Regex("""\b(docker(?:\s+compose)?\s+logs|journalctl)\b.*(-f|--follow)""")
private val BUILD_CMD_REGEX = Regex("""(^|\s)(\.?/?gradlew?|mvn|cargo\s+build|npm\s+run\s+build|yarn\s+build|pnpm\s+build|cmake|make|xcodebuild)\b""")
private val TEST_LINT_EXCLUDE_REGEX = Regex("""\b(test|check|lint|ktlint)\b""")
private val TEST_CMD_REGEX = Regex("""\b(pytest|jest|vitest|cargo\s+test|go\s+test|(?:npm|yarn|pnpm)\s+test|connectedandroidtest|testdebugunittest)\b""")
private val GRADLE_TEST_CHECK_REGEX = Regex("""\b(test|check)\b""")
private val DEP_INSTALL_REGEX = Regex("""^(npm|yarn|pnpm|pip|pip3|uv|brew|apt|apt-get|cargo)\s+(install|add|sync|update|upgrade)\b""")
private val GIT_PUSH_REGEX = Regex("""^git\s+push\b""")
private val GIT_SYNC_REGEX = Regex("""^git\s+(pull|fetch|clone)\b""")
private val GIT_COMMIT_REGEX = Regex("""^git\s+(commit|merge|rebase|cherry-pick|apply|format-patch)\b""")
private val GIT_INSPECT_REGEX = Regex("""^git\s+(status|diff|log|show|branch)\b""")
private val LINT_CMD_REGEX = Regex("""^(eslint|ktlint|detekt|ruff|mypy|tsc|prettier|checkstyle|flake8|golangci-lint)\b""")
private val GRADLE_LINT_REGEX = Regex("""\b(lint|ktlint)\b""")
private val SEARCH_CMD_REGEX = Regex("""^(rg|grep|ag|ack|find|fd)\b""")
private val READ_CMD_REGEX = Regex("""^(cat|head|tail|nl|wc|stat|bat)\b""")
private val SED_PRINT_REGEX = Regex("""^sed\s+-n\b""")
private val DIR_VIEW_REGEX = Regex("""^(ls|ll|la|tree|du|pwd)\b""")
private val ADB_CMD_REGEX = Regex("""^adb\b""")
private val NET_CMD_REGEX = Regex("""^(curl|wget|gh)\b""")

/** Keep shell wrappers intact; only explicit Python here-docs select Python syntax. */
internal fun toolCommandLanguage(command: String, shell: Boolean): String = when {
    !shell -> "text"
    PYTHON_HEREDOC_REGEX.containsMatchIn(command) -> "python"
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

/** These are transport item kinds, not actual user/plugin tool identifiers. */
internal fun isFixedToolProtocolName(toolCall: ToolCall): Boolean = when (toolCall.toolType) {
    ToolType.BASH -> toolCall.name in setOf("commandExecution", "command_execution")
    ToolType.EDIT_FILE -> toolCall.name in setOf("fileChange", "file_change")
    ToolType.SEARCH_WEB -> toolCall.name in setOf("webSearch", "web_search")
    ToolType.VIEW_FILE -> toolCall.name in setOf("imageView", "image_view")
    ToolType.GENERATE_IMAGE -> toolCall.name in setOf("imageGeneration", "generate_image")
    ToolType.MCP -> toolCall.name in setOf("mcpToolCall", "dynamicToolCall")
    ToolType.UNKNOWN -> toolCall.name in setOf("autoApprovalReview", "auto_approval_review")
    else -> false
}

/** Shared localized action label resource for any tool call across chat cards and voice call status. */
fun toolActionLabelResource(toolCall: ToolCall): Int {
    val isObserve = isObserveToolCall(toolCall)
    if (isObserve) return R.string.agclio_chat_tool_action_background_observe
    if (isSubagentToolCall(toolCall)) return R.string.agclio_chat_tool_action_subagent
    if (toolCall.toolType == ToolType.UNKNOWN && isFixedToolProtocolName(toolCall))
        return R.string.agclio_chat_tool_action_approval_review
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
        .replace(SHELL_PREFIX_CHAIN_REGEX, "")
        .replace(SHELL_ENV_PREFIX_REGEX, "")
        .replace(SHELL_TIMEOUT_PREFIX_REGEX, "")
        .trim()
        .lowercase()
    return when {
        OBSERVE_SLEEP_WAIT_REGEX.containsMatchIn(core) ||
            core.startsWith("command status") ||
            OBSERVE_TAIL_FOLLOW_REGEX.containsMatchIn(core) ||
            OBSERVE_LOGCAT_REGEX.containsMatchIn(core) ||
            OBSERVE_LOGS_FOLLOW_REGEX.containsMatchIn(core) ->
            R.string.agclio_chat_tool_action_background_observe
        BUILD_CMD_REGEX.containsMatchIn(core) &&
            !TEST_LINT_EXCLUDE_REGEX.containsMatchIn(core) -> R.string.agclio_chat_tool_action_project_build
        TEST_CMD_REGEX.containsMatchIn(core) ||
            (core.contains("gradle") && GRADLE_TEST_CHECK_REGEX.containsMatchIn(core)) -> R.string.agclio_chat_tool_action_test_run
        DEP_INSTALL_REGEX.containsMatchIn(core) ->
            R.string.agclio_chat_tool_action_dependency_install
        GIT_PUSH_REGEX.containsMatchIn(core) -> R.string.agclio_chat_tool_action_code_push
        GIT_SYNC_REGEX.containsMatchIn(core) -> R.string.agclio_chat_tool_action_code_sync
        GIT_COMMIT_REGEX.containsMatchIn(core) -> R.string.agclio_chat_tool_action_change_commit
        GIT_INSPECT_REGEX.containsMatchIn(core) ||
            LINT_CMD_REGEX.containsMatchIn(core) ||
            (core.contains("gradle") && GRADLE_LINT_REGEX.containsMatchIn(core)) -> R.string.agclio_chat_tool_action_code_inspect
        SEARCH_CMD_REGEX.containsMatchIn(core) -> R.string.agclio_chat_tool_action_code_search
        READ_CMD_REGEX.containsMatchIn(core) ||
            SED_PRINT_REGEX.containsMatchIn(core) -> R.string.agclio_chat_tool_action_read
        DIR_VIEW_REGEX.containsMatchIn(core) -> R.string.agclio_chat_tool_action_directory_view
        ADB_CMD_REGEX.containsMatchIn(core) -> R.string.agclio_chat_tool_action_device_debug
        NET_CMD_REGEX.containsMatchIn(core) -> R.string.agclio_chat_tool_action_network_request
        else -> R.string.agclio_chat_tool_action_command
    }
}
