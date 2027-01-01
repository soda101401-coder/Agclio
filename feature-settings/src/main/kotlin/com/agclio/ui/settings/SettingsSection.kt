package com.agclio.ui.settings




import com.agclio.core.resources.R
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

enum class SettingsSection(
    val title: String,
    val subtitle: String,
    @StringRes val titleRes: Int,
    @StringRes val subtitleRes: Int
) {
    MAIN("Settings & Preferences", "Configure your Agclio experience", R.string.settings_section_main_title, R.string.settings_section_main_subtitle),
    APPEARANCE("Appearance", "Theme, colors and chat text size", R.string.settings_section_appearance_title, R.string.settings_section_appearance_subtitle),
    CHAT("Chat", "Chat display, context placement, notifications & Dynamic Island", R.string.settings_section_chat_title, R.string.settings_section_chat_subtitle),
    VOICE("Voice", "Voice input, read aloud and calls", R.string.settings_section_voice_title, R.string.settings_section_voice_subtitle),
    STEM_RENDERING("STEM & diagrams", "Chat diagrams, interactive previews and chemical equations", R.string.settings_section_stem_rendering_title, R.string.settings_section_stem_rendering_subtitle),
    SERVERS("Where agents run", "This phone or your server, and how the app reaches it", R.string.settings_section_servers_title, R.string.settings_section_servers_subtitle),
    SERVICE_CONNECTION("Service connection", "Local bridge status and remote server endpoint", R.string.settings_section_service_connection_title, R.string.settings_section_service_connection_subtitle),
    EXTERNAL_MCP_GATEWAY("External MCP gateway", "Expose Agclio tools to desktop or LAN clients", R.string.settings_section_external_mcp_title, R.string.settings_section_external_mcp_subtitle),
    PASEO_HOSTS("Paseo desktop hosts", "Pair and remotely control desktop agents", R.string.settings_section_paseo_hosts_title, R.string.settings_section_paseo_hosts_subtitle),
    SHARED_MCP("MCP", "Manage MCP servers shared across agents", R.string.settings_section_shared_mcp_title, R.string.settings_section_shared_mcp_subtitle),
    SHARED_SKILLS("Skills", "Install and manage skills shared across agents", R.string.extension_skills, R.string.settings_section_shared_skills_subtitle),
    SLASH_COMMANDS("Slash Commands", "Your own / commands and what they expand to", R.string.settings_section_slash_commands_title, R.string.settings_section_slash_commands_subtitle),
    MCP("MCP Servers", "Model Context Protocol tools & integrations", R.string.settings_section_mcp_title, R.string.settings_section_mcp_subtitle),
    SKILLS_PLUGINS("Skills & Plugins", "Agent capabilities, Google plugins, and extensions", R.string.settings_section_skills_plugins_title, R.string.settings_section_skills_plugins_subtitle),
    TERMINAL("Terminal", "Local shell and SSH connection for terminal tabs", R.string.settings_section_terminal_title, R.string.settings_section_terminal_subtitle),
    WEB_PREVIEW("Web Preview", "Interactive overlays, HMR feedback and diagnostics", R.string.settings_section_web_preview_title, R.string.settings_section_web_preview_subtitle),
    BACKUPS("Backups & Restore", "Backup rootfs environment and AGY chat histories", R.string.settings_section_backups_title, R.string.settings_section_backups_subtitle),
    DATA_PROTECTION("Data Loss Protection", "Uninstall shield & App Info clear data protection", R.string.settings_section_data_protection_title, R.string.settings_section_data_protection_subtitle),
    TOKEN_STATS("Token statistics", "Daily, weekly and monthly token usage across models and engines", R.string.settings_section_token_stats_title, R.string.settings_section_token_stats_subtitle),
    TOKEN_STATS_DETAIL("All models", "Full ranked token and cost breakdown", R.string.token_stats_all_models, R.string.settings_section_token_stats_subtitle),
    STORAGE_MANAGEMENT("Space manager", "Storage breakdown, one-click cache cleanup, redundant tools & history", R.string.settings_dialog_open_space_manager_preview, R.string.manage_space_activity_total_app_footprint),
    PROJECT_CHECKPOINTS("Project checkpoints", "Go back to before any chat message: files restored with a preview", R.string.settings_section_project_checkpoints_title, R.string.settings_section_project_checkpoints_subtitle),
    COMMANDS("Commands & Permissions", "Auto-run policy, sandbox mode, and tool approvals", R.string.settings_section_commands_title, R.string.settings_section_commands_subtitle),
    ANTIGRAVITY("Antigravity", "Account & CLI, MCP servers, skills & plugins, commands & permissions", R.string.settings_section_antigravity_title, R.string.settings_section_antigravity_subtitle),
    AGY_CLI("Account & CLI", "Google sign-in, agy version and install, on this device or the server", R.string.settings_section_agy_cli_title, R.string.settings_section_agy_cli_subtitle),
    AGY_CLI_SETTINGS("CLI Settings", "Edit native antigravity-cli settings.json and per-tool options", R.string.settings_section_agy_cli_settings_title, R.string.settings_section_agy_cli_settings_subtitle),
    AGY_HOOKS_RULES("Native extensions", "Native customizations, plugins and Agent definitions", R.string.agent_management_native_extensions, R.string.settings_section_agy_hooks_rules_subtitle),
    CLAUDE("Claude Code", "Account, models, permissions, MCP, plugins & memory", R.string.settings_section_claude_title, R.string.settings_section_claude_subtitle),
    /** One Claude Code page (which one: the dialog's claudePage). */
    CLAUDE_PAGE("Claude Code", "Account, models, permissions, MCP, plugins & memory", R.string.settings_section_claude_title, R.string.settings_section_claude_subtitle),
    OPENCODE("OpenCode", "CLI, providers, custom OpenAI-compatible endpoints & approvals", R.string.settings_section_opencode_title, R.string.settings_section_opencode_subtitle),
    /** One OpenCode page (which one: the dialog's openCodePage). */
    OPENCODE_PAGE("OpenCode", "CLI, providers, endpoints, MCP & approvals", R.string.settings_section_opencode_title, R.string.settings_section_opencode_page_subtitle),
    CODEX("Codex", "Account & CLI, usage limits, permissions, MCP", R.string.settings_section_codex_title, R.string.settings_section_codex_subtitle),
    /** One Codex page (which one: the dialog's codexPage). */
    CODEX_PAGE("Codex", "Account & CLI, usage limits, permissions, MCP", R.string.settings_section_codex_title, R.string.settings_section_codex_subtitle),
    DSH("DeepSeek DSH", "DeepSeek official OAuth sign-in, local engine, models & skills", R.string.settings_section_dsh_title, R.string.settings_section_dsh_subtitle),
    /** One DeepSeek DSH page (which one: the dialog's dshPage). */
    DSH_PAGE("DeepSeek DSH", "DeepSeek official OAuth sign-in, local engine, models & skills", R.string.settings_section_dsh_title, R.string.settings_section_dsh_subtitle),
    DSH_ACCOUNT_SERVER("Engine & connection", "Configure the DSH engine for sign-in", R.string.agclio_settings_dsh_page_server, R.string.settings_section_dsh_subtitle),
    AGENTS("Agent Management", "Enable or disable agents and configure ACP runtime modes", R.string.settings_section_agents_title, R.string.settings_section_agents_subtitle),
    AGENT_TEAM("Agent Team", "Manage team roles, sync status, and standalone Markdown job descriptions", R.string.settings_section_agent_team_title, R.string.settings_section_agent_team_subtitle),
    GLOBAL_CONTEXT("Global context", "App message prefixes and user-level CLI global instructions", R.string.settings_section_global_context_title, R.string.settings_section_global_context_subtitle),
    AGENT_MEMORY("Agent memory", "Built-in Memory MCP, native agent memory, knowledge distribution & shared memories", R.string.settings_section_agent_memory_title, R.string.settings_section_agent_memory_subtitle),
    AGENT_HISTORY("Preserved legacy chats", "View, edit or remove preserved legacy chat copies", R.string.settings_section_agent_history_title, R.string.settings_section_agent_history_subtitle),
    SHARED_TOOLS("Components & tools", "Manage versioned dev toolchains mounted into compatible independent Linux sessions", R.string.shared_tools_title, R.string.shared_tools_description),
    GITHUB("GitHub", "Sign in with the GitHub CLI, your repositories and git credentials", R.string.settings_section_github_title, R.string.settings_section_github_subtitle),
    ADB_CONNECT("ADB & Shizuku", "Run Android shell commands from Linux or connect ADB", R.string.settings_section_adb_connect_title, R.string.settings_section_adb_connect_subtitle),
    ANDROID_AUTOMATION("Android Automation", "Let AI agents see and control this phone", R.string.settings_section_android_automation_title, R.string.settings_section_android_automation_subtitle),
    ROOT_ACCESS("Root Full Access", "Grant Root to unlock full Linux chroot and Android host control", R.string.settings_section_root_access_title, R.string.settings_section_root_access_subtitle),
    LOCAL_AUTOMATIONS("Local Automations", "On-device scheduled agent tasks without cloud servers", R.string.settings_section_local_automations_title, R.string.settings_section_local_automations_subtitle),
    ABOUT("About", "App version, updates & repository", R.string.settings_section_about_title, R.string.settings_section_about_subtitle);

    /** Where Back goes from this section. */
    val parent: SettingsSection get() = when (this) {
        AGY_CLI, COMMANDS, AGY_CLI_SETTINGS -> ANTIGRAVITY
        MCP, SKILLS_PLUGINS, AGY_HOOKS_RULES -> ANTIGRAVITY
        ANTIGRAVITY, CLAUDE, CODEX, OPENCODE, DSH -> AGENTS
        CLAUDE_PAGE -> CLAUDE
        OPENCODE_PAGE -> OPENCODE
        CODEX_PAGE -> CODEX
        DSH_PAGE -> DSH
        DSH_ACCOUNT_SERVER -> DSH_PAGE
        TOKEN_STATS_DETAIL -> TOKEN_STATS
        else -> MAIN
    }
}
