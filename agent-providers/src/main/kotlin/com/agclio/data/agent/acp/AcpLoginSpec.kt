package com.agclio.data.agent.acp

/**
 * Structured terminal-login and credential-env resolution for ACP providers.
 *
 * Aligns Android's ACP login entry with Zed's ACP auth flow so opening a terminal login
 * session runs the CLI's real interactive authentication command instead of launching a
 * headless `--acp` JSON-RPC stdio server.
 */
data class AcpTerminalLoginPlan(
    val executable: String,
    val args: List<String> = emptyList(),
    val expectedEnvKeys: List<String> = emptyList(),
    val automatic: Boolean = true,
) {
    val argv: List<String> get() = listOf(executable) + args
    val displayCommand: String get() = if(automatic) argv.joinToString(" ") else ""
}

object AcpLoginSpec {
    private val ACP_SERVER_FLAGS = setOf(
        "--acp",
        "acp",
        "--experimental-acp",
        "--stdio",
        "serve",
    )

    private val AUTH_ENV_SUFFIXES = listOf("_API_KEY", "_TOKEN", "_KEY", "_SECRET")

    private data class KnownCliRule(
        val executable: String,
        val loginArgs: List<String>,
        val envKeys: List<String>,
    )

    private val RULES_BY_ID: Map<String, KnownCliRule> = mapOf(
        "claude" to KnownCliRule("claude", listOf("auth", "login"), listOf("ANTHROPIC_API_KEY")),
        "claude-acp" to KnownCliRule("claude", listOf("auth", "login"), listOf("ANTHROPIC_API_KEY")),
        "claude-agent-acp" to KnownCliRule("claude", listOf("auth", "login"), listOf("ANTHROPIC_API_KEY")),
        "claude-code" to KnownCliRule("claude", listOf("auth", "login"), listOf("ANTHROPIC_API_KEY")),
        "codex" to KnownCliRule("codex", listOf("login"), listOf("OPENAI_API_KEY")),
        "codex-acp" to KnownCliRule("codex", listOf("login"), listOf("OPENAI_API_KEY")),
        "gemini" to KnownCliRule("gemini", emptyList(), listOf("GEMINI_API_KEY", "GOOGLE_API_KEY")),
        "gemini-cli" to KnownCliRule("gemini", emptyList(), listOf("GEMINI_API_KEY", "GOOGLE_API_KEY")),
        "qwen" to KnownCliRule("qwen", emptyList(), listOf("DASHSCOPE_API_KEY", "OPENAI_API_KEY")),
        "qwen-code" to KnownCliRule("qwen", emptyList(), listOf("DASHSCOPE_API_KEY", "OPENAI_API_KEY")),
        "agy" to KnownCliRule("agy", listOf("acp", "--login"), emptyList()),
        "antigravity-acp" to KnownCliRule("agy", listOf("acp", "--login"), emptyList()),
        "opencode" to KnownCliRule("opencode", listOf("auth", "login"), listOf("OPENAI_API_KEY", "ANTHROPIC_API_KEY")),
        "dsh" to KnownCliRule("dsh", listOf("login"), listOf("DEEPSEEK_API_KEY")),
        "goose" to KnownCliRule("goose", listOf("configure"), listOf("ANTHROPIC_API_KEY", "OPENAI_API_KEY")),
        "amp" to KnownCliRule("amp", listOf("login"), listOf("AMP_API_KEY")),
        "vibe" to KnownCliRule("vibe", emptyList(), listOf("MISTRAL_API_KEY")),
        "vibe-acp" to KnownCliRule("vibe", emptyList(), listOf("MISTRAL_API_KEY")),
        "auggie" to KnownCliRule("auggie", listOf("login"), listOf("AUGMENT_API_TOKEN")),
        "augment" to KnownCliRule("augment", listOf("login"), listOf("AUGMENT_API_TOKEN")),
        "kiro" to KnownCliRule("kiro-cli", listOf("login"), emptyList()),
        "kiro-cli" to KnownCliRule("kiro-cli", listOf("login"), emptyList()),
        "cline" to KnownCliRule("cline", listOf("auth"), listOf("ANTHROPIC_API_KEY", "OPENAI_API_KEY")),
        "kilocode" to KnownCliRule("kilocode", listOf("auth"), listOf("KILOCODE_API_KEY")),
        "copilot" to KnownCliRule("copilot", emptyList(), listOf("GITHUB_TOKEN")),
        "github-copilot" to KnownCliRule("copilot", emptyList(), listOf("GITHUB_TOKEN")),
        "cursor-agent" to KnownCliRule("cursor-agent", listOf("login"), listOf("CURSOR_API_KEY")),
        "factory" to KnownCliRule("droid", emptyList(), listOf("FACTORY_API_KEY")),
        "droid" to KnownCliRule("droid", emptyList(), listOf("FACTORY_API_KEY")),
    )

    fun resolveTerminalLoginPlan(provider: AcpProvider): AcpTerminalLoginPlan {
        val rawCommand = provider.command.filter { it.isNotBlank() }
        val registryKey = provider.registryId?.trim()?.lowercase()
        val idKey = provider.id.trim().lowercase().removePrefix("provider:")
        val firstToken = rawCommand.firstOrNull().orEmpty()
        val firstBase = firstToken.substringAfterLast('/').lowercase()

        // 1. Handle npx / uvx wrapped ACP commands carefully.
        if (firstBase == "npx" || firstBase == "uvx") {
            val packageToken = rawCommand.drop(1).firstOrNull { !it.startsWith("-") }.orEmpty()
            val packageBase = packageToken
                .substringAfterLast('/')
                .substringBefore('@')
                .substringBefore("==")
                .lowercase()
            // Standalone ACP adapter packages (e.g. @zed-industries/claude-agent-acp) delegate auth to their native CLI.
            val adapterRule = when (packageBase) {
                "claude-agent-acp" -> RULES_BY_ID["claude-agent-acp"]
                "codex-acp" -> RULES_BY_ID["codex-acp"]
                "vibe-acp" -> RULES_BY_ID["vibe-acp"]
                else -> null
            }
            if (adapterRule != null) {
                return AcpTerminalLoginPlan(
                    executable = adapterRule.executable,
                    args = adapterRule.loginArgs,
                    expectedEnvKeys = adapterRule.envKeys,
                )
            }
            val cleanedArgs = stripAcpServerArgs(rawCommand.drop(1))
            val envKeys = (RULES_BY_ID[packageBase] ?: RULES_BY_ID[registryKey] ?: RULES_BY_ID[idKey])
                ?.envKeys.orEmpty()
            return AcpTerminalLoginPlan(
                executable = firstToken,
                args = cleanedArgs,
                expectedEnvKeys = envKeys,
                automatic = firstBase=="npx" && Regex("@google/gemini-cli(?:@(?:latest|[0-9]+[.][0-9]+[.][0-9]+(?:[-+][A-Za-z0-9.-]+)?))?").matches(packageToken) && cleanedArgs.all{it==packageToken||it=="-y"||it=="--yes"},
            )
        }

        // 2. Direct match on binary basename, registryId, or provider id.
        val matchedRule = RULES_BY_ID[firstBase]
            ?: registryKey?.let { RULES_BY_ID[it] }
            ?: RULES_BY_ID[idKey]
        if (matchedRule != null) {
            val useConfiguredPath = firstToken.contains('/') && firstBase == matchedRule.executable
            return AcpTerminalLoginPlan(
                executable = if (useConfiguredPath) firstToken else matchedRule.executable,
                args = matchedRule.loginArgs,
                expectedEnvKeys = matchedRule.envKeys,
            )
        }

        // 3. Generic fallback: never launch a headless --acp stdio server in a login terminal.
        val executable = firstToken.ifBlank { provider.id }
        return AcpTerminalLoginPlan(
            executable = executable,
            args = stripAcpServerArgs(rawCommand.drop(1)),
            expectedEnvKeys = emptyList(),
            automatic = false,
        )
    }

    fun configuredAuthEnvKeys(provider: AcpProvider): List<String> {
        val expected = resolveTerminalLoginPlan(provider).expectedEnvKeys.toSet()
        return provider.environment.entries
            .asSequence()
            .filter { (_, value) -> value.isNotBlank() }
            .map { (key, _) -> key }
            .filter { key ->
                key in expected || AUTH_ENV_SUFFIXES.any { suffix -> key.endsWith(suffix, ignoreCase = true) }
            }
            .distinct()
            .toList()
    }

    fun shellQuoteCommand(argv: List<String>): String =
        argv.joinToString(" ") { arg ->
            if (arg.isNotEmpty() && arg.all { it.isLetterOrDigit() || it in "-_./:@=+" }) arg
            else "'" + arg.replace("'", "'\\''") + "'"
        }

    /** In the absence of a declared login command, keep the terminal interactive.
     * Use the resolved CLI directory, not the whole install root, so packaged
     * aliases are available without guessing or automatically running login. */
    fun manualTerminalCommand(resolvedExecutable: String?): String {
        val directory = resolvedExecutable?.takeIf { it.startsWith('/') }
            ?.substringBeforeLast('/')?.ifEmpty { "/" } ?: return "exec sh -i"
        // Resolve the original shell before modifying PATH: a provider's own
        // executable directory must not be able to replace the login shell.
        return """login_shell=${'$'}(command -v sh) || exit; export PATH=${shellQuoteCommand(listOf(directory))}:"${'$'}PATH"; exec "${'$'}login_shell" -i"""
    }

    private fun stripAcpServerArgs(args: List<String>): List<String> {
        val result = mutableListOf<String>()
        var skipNext = false
        for (arg in args) {
            if (skipNext) {
                skipNext = false
                continue
            }
            val lower = arg.lowercase()
            if (lower == "--transport") {
                skipNext = true
                continue
            }
            if (lower in ACP_SERVER_FLAGS || lower.startsWith("--transport=")) {
                continue
            }
            result += arg
        }
        return result
    }
}
