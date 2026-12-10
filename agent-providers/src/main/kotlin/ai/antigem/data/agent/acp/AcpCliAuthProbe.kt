package ai.antigem.data.agent.acp

import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RuntimeEnvironmentType
import ai.antigem.data.local.RuntimeEnvironments
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Fallback authentication status & terminal login command resolver for ACP CLIs
 * that do not implement ACP v1 `agentCapabilities.auth.status` or `type: "terminal"`.
 */
internal object AcpCliAuthProbe {
    data class CliAuthStatus(
        val state: String,
        val accountLabel: String? = null,
    )

    data class CliLoginSpec(
        val command: List<String>,
        val hint: String? = null,
    )

    enum class CliFamily {
        CODEBUDDY,
        DEEPSEEK,
        CLAUDE,
        GEMINI,
        CODEX,
        QWEN,
        KIMI,
        OPENCODE,
        KIRO,
        COPILOT,
    }

    fun identifyCli(provider: AcpProvider): CliFamily? {
        val reg = provider.registryId?.trim()?.lowercase().orEmpty()
        val bin = provider.command.firstOrNull()?.substringAfterLast('/')?.trim()?.lowercase().orEmpty()
        val name = provider.name.trim().lowercase()
        return when {
            reg in setOf("codebuddy", "codebuddy-code") || bin in setOf("codebuddy", "cbc") || "codebuddy" in name -> CliFamily.CODEBUDDY
            reg in setOf("deepseek-harness", "dsh") || bin in setOf("dsh", "dsh-acp") || "deepseek" in name -> CliFamily.DEEPSEEK
            reg in setOf("claude-acp", "claude") || bin in setOf("claude", "claude-agent-acp", "claude-code-acp") -> CliFamily.CLAUDE
            reg == "gemini" || bin == "gemini" -> CliFamily.GEMINI
            reg in setOf("codex", "codex-acp") || bin in setOf("codex", "codex-acp") -> CliFamily.CODEX
            reg in setOf("qwen-code", "qwen") || bin == "qwen" -> CliFamily.QWEN
            reg == "kimi" || bin == "kimi" -> CliFamily.KIMI
            reg == "opencode" || bin == "opencode" -> CliFamily.OPENCODE
            reg == "kiro" || bin == "kiro-cli" -> CliFamily.KIRO
            reg == "github-copilot" || bin == "copilot" -> CliFamily.COPILOT
            else -> null
        }
    }

    suspend fun probeStatus(
        runtime: RuntimeEnvironment,
        provider: AcpProvider,
        mergedEnv: Map<String, String>,
    ): CliAuthStatus? = withContext(Dispatchers.IO) {
        val family = identifyCli(provider)
        if (family == null) {
            val hasEnvKey = mergedEnv.entries.any { (k, v) ->
                v.isNotBlank() && (k.endsWith("_API_KEY") || k.endsWith("_AUTH_TOKEN"))
            }
            return@withContext if (hasEnvKey) CliAuthStatus("authenticated", "环境变量 API Key") else null
        }

        envKeyStatus(family, mergedEnv)?.let { return@withContext it }

        val checkCmd = when (family) {
            CliFamily.CODEBUDDY -> {
                val customDir = mergedEnv["CODEBUDDY_CONFIG_DIR"]?.takeIf { it.isNotBlank() }
                val baseExpr = if (customDir != null) shellQuote(customDir) else "\"\$HOME/.codebuddy\""
                """
                dir=$baseExpr
                if [ -d "${'$'}dir/auth" ] && [ -n "${'$'}(ls -A "${'$'}dir/auth" 2>/dev/null)" ]; then
                  echo "AUTH:CodeBuddy 本地账号"
                elif [ -s "${'$'}dir/auth.json" ] || [ -s "${'$'}dir/credentials.json" ]; then
                  echo "AUTH:CodeBuddy 本地账号"
                else
                  echo "UNAUTH"
                fi
                """.trimIndent()
            }
            CliFamily.DEEPSEEK -> {
                val customHome = mergedEnv["DSH_HOME"]?.takeIf { it.isNotBlank() }
                val fileExpr = if (customHome != null) "${shellQuote(customHome)}/.credentials.yaml" else "\"\$HOME/.dsh/.credentials.yaml\""
                """
                cred=$fileExpr
                if [ -s "${'$'}cred" ] && grep -qE '^[[:space:]]*[^#[:space:]]+:[[:space:]]*[^[:space:]]+' "${'$'}cred" 2>/dev/null; then
                  echo "AUTH:DSH 凭据"
                else
                  echo "UNAUTH"
                fi
                """.trimIndent()
            }
            CliFamily.CLAUDE -> {
                val customDir = mergedEnv["CLAUDE_CONFIG_DIR"]?.takeIf { it.isNotBlank() }
                val baseExpr = if (customDir != null) shellQuote(customDir) else "\"\$HOME/.claude\""
                """
                dir=$baseExpr
                if [ -s "${'$'}dir/.credentials.json" ] && grep -qE 'accessToken|oauth' "${'$'}dir/.credentials.json" 2>/dev/null; then
                  echo "AUTH:Claude 账号"
                else
                  echo "UNAUTH"
                fi
                """.trimIndent()
            }
            CliFamily.GEMINI -> """
                if [ -s "${'$'}HOME/.gemini/oauth_creds.json" ]; then
                  echo "AUTH:Google 账号"
                else
                  echo "UNAUTH"
                fi
            """.trimIndent()
            CliFamily.CODEX -> {
                val customHome = mergedEnv["CODEX_HOME"]?.takeIf { it.isNotBlank() }
                val baseExpr = if (customHome != null) shellQuote(customHome) else "\"\$HOME/.codex\""
                """
                dir=$baseExpr
                if [ -s "${'$'}dir/auth.json" ] && grep -qE 'tokens|OPENAI_API_KEY|access_token' "${'$'}dir/auth.json" 2>/dev/null; then
                  echo "AUTH:Codex 账号"
                else
                  echo "UNAUTH"
                fi
                """.trimIndent()
            }
            CliFamily.QWEN -> """
                if [ -s "${'$'}HOME/.qwen/oauth_creds.json" ]; then
                  echo "AUTH:Qwen 账号"
                else
                  echo "UNAUTH"
                fi
            """.trimIndent()
            CliFamily.KIMI -> """
                if [ -s "${'$'}HOME/.kimi/credentials.json" ]; then
                  echo "AUTH:Kimi 账号"
                else
                  echo "UNAUTH"
                fi
            """.trimIndent()
            CliFamily.OPENCODE -> """
                xdg="${'$'}{XDG_DATA_HOME:-${'$'}HOME/.local/share}"
                if [ -s "${'$'}xdg/opencode/auth.json" ] && grep -qE '"key"|"access"|"refresh"' "${'$'}xdg/opencode/auth.json" 2>/dev/null; then
                  echo "AUTH:OpenCode 本地凭据"
                else
                  echo "UNAUTH"
                fi
            """.trimIndent()
            CliFamily.KIRO -> """
                if command -v kiro-cli >/dev/null 2>&1 && kiro-cli whoami >/dev/null 2>&1; then
                  echo "AUTH:Kiro 账号"
                else
                  echo "UNAUTH"
                fi
            """.trimIndent()
            CliFamily.COPILOT -> """
                if [ -s "${'$'}HOME/.config/github-copilot/apps.json" ] || [ -s "${'$'}HOME/.config/github-copilot/hosts.json" ]; then
                  echo "AUTH:GitHub Copilot"
                elif command -v gh >/dev/null 2>&1 && gh auth status >/dev/null 2>&1; then
                  echo "AUTH:GitHub CLI"
                else
                  echo "UNAUTH"
                fi
            """.trimIndent()
        }

        val result = runCatching {
            runtime.executeCommand(
                command = checkCmd,
                timeoutSeconds = 5,
                workingDir = runtime.homePath,
                customEnv = mergedEnv,
            )
        }.getOrNull() ?: return@withContext null

        parseProbeOutput(result.output)
    }

    internal fun envKeyStatus(family: CliFamily, env: Map<String, String>): CliAuthStatus? {
        val keys = when (family) {
            CliFamily.CODEBUDDY -> listOf("CODEBUDDY_API_KEY", "CODEBUDDY_AUTH_TOKEN")
            CliFamily.DEEPSEEK -> listOf("DEEPSEEK_API_KEY", "OPENAI_API_KEY", "ANTHROPIC_API_KEY")
            CliFamily.CLAUDE -> listOf("ANTHROPIC_API_KEY", "CLAUDE_CODE_OAUTH_TOKEN")
            CliFamily.GEMINI -> listOf("GEMINI_API_KEY", "GOOGLE_API_KEY")
            CliFamily.CODEX -> listOf("OPENAI_API_KEY")
            CliFamily.QWEN -> listOf("QWEN_API_KEY", "DASHSCOPE_API_KEY", "OPENAI_API_KEY")
            CliFamily.KIMI -> listOf("KIMI_API_KEY", "MOONSHOT_API_KEY")
            CliFamily.OPENCODE -> listOf("OPENAI_API_KEY", "ANTHROPIC_API_KEY", "DEEPSEEK_API_KEY", "GEMINI_API_KEY")
            CliFamily.KIRO -> emptyList()
            CliFamily.COPILOT -> listOf("GH_TOKEN", "GITHUB_TOKEN", "COPILOT_GITHUB_TOKEN")
        }
        val matched = keys.firstOrNull { !env[it].isNullOrBlank() } ?: return null
        return CliAuthStatus("authenticated", "API Key ($matched)")
    }

    internal fun parseProbeOutput(output: String): CliAuthStatus? {
        val line = output.lineSequence().map { it.trim() }.lastOrNull { it.startsWith("AUTH:") || it == "UNAUTH" }
            ?: return null
        return when {
            line == "UNAUTH" -> CliAuthStatus("unauthenticated", null)
            line.startsWith("AUTH:") -> CliAuthStatus("authenticated", line.removePrefix("AUTH:").takeIf { it.isNotBlank() })
            else -> null
        }
    }

    internal fun baseCliCommandWithoutAcp(command: List<String>, resolvedBin: String): List<String> {
        if (command.isEmpty()) return if (resolvedBin.isNotBlank()) listOf(resolvedBin) else emptyList()
        val binName = command.first().substringAfterLast('/').lowercase()
        val head = resolvedBin.ifBlank { command.first() }
        if (binName !in setOf("npx", "uvx")) return listOf(head)
        val acpFlags = setOf("--acp", "acp", "--experimental-acp", "--stdio")
        val keptArgs = command.drop(1).dropLastWhile { it in acpFlags }
        return listOf(head) + keptArgs
    }

    suspend fun resolveTerminalLoginSpec(
        runtime: RuntimeEnvironment,
        provider: AcpProvider,
        workdir: String,
        env: Map<String, String> = emptyMap(),
    ): CliLoginSpec? = withContext(Dispatchers.IO) {
        val family = identifyCli(provider) ?: return@withContext null
        val rawBin = provider.command.firstOrNull().orEmpty()
        val resolvedBin = if (rawBin.isNotBlank()) {
            runCatching { runtime.resolveExecutable(rawBin, workdir, env) }.getOrDefault(rawBin)
        } else ""
        val baseCmd = baseCliCommandWithoutAcp(provider.command, resolvedBin)

        when (family) {
            CliFamily.CODEBUDDY -> {
                val cmd = baseCmd.ifEmpty {
                    listOf(runCatching { runtime.resolveExecutable("codebuddy", workdir, env) }.getOrDefault("codebuddy"))
                }
                CliLoginSpec(
                    command = cmd,
                    hint = "[Agclio] 正在启动 CodeBuddy 交互式登录。若直接进入对话界面，请先输入 /login 完成登录，再输入 /exit 退出并点击下方按钮验证。\n\n",
                )
            }
            CliFamily.DEEPSEEK -> {
                val dshAcp = runCatching { runtime.resolveExecutable("dsh-acp", workdir, env) }.getOrNull()
                if (!dshAcp.isNullOrBlank()) {
                    CliLoginSpec(
                        command = listOf(dshAcp, "login"),
                        hint = "[Agclio] 正在运行 dsh-acp login 保存 DeepSeek 凭据。完成后请点击下方按钮验证。\n\n",
                    )
                } else {
                    null
                }
            }
            CliFamily.CODEX -> CliLoginSpec(
                command = (baseCmd.ifEmpty { listOf("codex") }) + "login",
            )
            CliFamily.CLAUDE -> CliLoginSpec(
                command = baseCmd.ifEmpty { listOf("claude") },
                hint = "[Agclio] 正在启动 Claude CLI。若未自动弹出登录流程，请输入 /login 完成授权，完成后输入 /exit 并点击下方按钮验证。\n\n",
            )
            CliFamily.GEMINI -> CliLoginSpec(
                command = baseCmd.ifEmpty { listOf("gemini") },
                hint = "[Agclio] 正在启动 Gemini CLI 登录流程，完成后退出并点击下方按钮验证。\n\n",
            )
            CliFamily.KIMI -> CliLoginSpec(
                command = (baseCmd.ifEmpty { listOf("kimi") }) + "login",
            )
            CliFamily.OPENCODE -> CliLoginSpec(
                command = (baseCmd.ifEmpty { listOf("opencode") }) + listOf("auth", "login"),
            )
            CliFamily.KIRO -> CliLoginSpec(
                command = (baseCmd.ifEmpty { listOf("kiro-cli") }) + "login",
            )
            CliFamily.QWEN -> CliLoginSpec(
                command = baseCmd.ifEmpty { listOf("qwen") },
            )
            CliFamily.COPILOT -> {
                val gh = runCatching { runtime.resolveExecutable("gh", workdir, env) }.getOrNull()
                if (!gh.isNullOrBlank()) CliLoginSpec(command = listOf(gh, "auth", "login")) else null
            }
        }
    }

    fun manualTerminalHint(provider: AcpProvider): String {
        val family = identifyCli(provider)
        if (family == CliFamily.DEEPSEEK) {
            return "\n[Agclio] DeepSeek Harness (dsh acp) 与 dsh 共用 ~/.dsh/.credentials.yaml 或 DEEPSEEK_API_KEY，官方 dsh 无独立 login 子命令。\n可直接前往「DeepSeek Harness」设置页完成官方账号登录（会自动写入凭据），或在「API Key / 环境变量」填入 DEEPSEEK_API_KEY。\n\n"
        }
        val cliHint = provider.command.firstOrNull()?.substringAfterLast('/').orEmpty()
        return if (cliHint.isNotBlank()) {
            "\n[Agclio] 已进入 ${provider.name} 登录终端（命令：$cliHint）。完成登录后点击下方按钮返回验证。\n\n"
        } else {
            "\n[Agclio] 已进入 ${provider.name} 登录终端。完成登录后点击下方按钮返回验证。\n\n"
        }
    }

    fun withTermuxBrowserIfAvailable(
        runtime: RuntimeEnvironment,
        workdir: String,
        env: Map<String, String>,
    ): Map<String, String> {
        if (runtime.identity.type != RuntimeEnvironmentType.TERMUX || env.containsKey("BROWSER")) {
            return env
        }
        val opener = runCatching { runtime.resolveExecutable("termux-open-url", workdir, env) }.getOrNull()
        return if (opener != null) env + ("BROWSER" to opener) else env
    }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}
