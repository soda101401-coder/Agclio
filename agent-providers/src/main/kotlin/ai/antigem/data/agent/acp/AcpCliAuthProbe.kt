package ai.antigem.data.agent.acp

import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RuntimeEnvironmentType
import ai.antigem.data.local.RuntimeEnvironments
import android.content.Context
import java.io.File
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
        context: Context? = null,
    ): CliAuthStatus? = withContext(Dispatchers.IO) {
        val effectiveEnv = if (context != null) {
            runCatching { AgentPersistentStorage.guestAgentEnvironment(context, runtime) }
                .getOrDefault(emptyMap()) + mergedEnv
        } else {
            mergedEnv
        }
        val family = identifyCli(provider)
        if (family == null) {
            val hasEnvKey = effectiveEnv.entries.any { (k, v) ->
                v.isNotBlank() && (k.endsWith("_API_KEY") || k.endsWith("_AUTH_TOKEN"))
            }
            return@withContext if (hasEnvKey) CliAuthStatus("authenticated", "环境变量 API Key") else null
        }

        envKeyStatus(family, effectiveEnv)?.let { return@withContext it }

        if (context != null) {
            probeHostFiles(context, runtime, family, effectiveEnv)?.let { return@withContext it }
        }

        val checkCmd = when (family) {
            CliFamily.CODEBUDDY -> {
                val customDir = effectiveEnv["CODEBUDDY_CONFIG_DIR"]?.takeIf { it.isNotBlank() }
                val xdgData = effectiveEnv["XDG_DATA_HOME"]?.takeIf { it.isNotBlank() }
                val dirsExpr = buildList {
                    if (customDir != null) add(shellQuote(customDir))
                    add("\"\$HOME/.codebuddy\"")
                    if (xdgData != null) add(shellQuote("${xdgData.trimEnd('/')}/codebuddy"))
                    add("\"\$HOME/.local/share/codebuddy\"")
                }.joinToString(" ")
                """
                found=0
                for dir in $dirsExpr; do
                  if [ -d "${'$'}dir/auth" ] && [ -n "${'$'}(ls -A "${'$'}dir/auth" 2>/dev/null)" ]; then
                    found=1; break
                  elif [ -s "${'$'}dir/auth.json" ] || [ -s "${'$'}dir/credentials.json" ] || [ -s "${'$'}dir/.credentials.json" ] || [ -s "${'$'}dir/oauth.json" ] || [ -s "${'$'}dir/token.json" ] || [ -s "${'$'}dir/session.json" ]; then
                    found=1; break
                  fi
                done
                if [ "${'$'}found" -eq 1 ]; then
                  echo "AUTH:CodeBuddy 本地账号"
                else
                  echo "UNAUTH"
                fi
                """.trimIndent()
            }
            CliFamily.DEEPSEEK -> {
                val customHome = effectiveEnv["DSH_HOME"]?.takeIf { it.isNotBlank() }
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
                val customDir = effectiveEnv["CLAUDE_CONFIG_DIR"]?.takeIf { it.isNotBlank() }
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
                val customHome = effectiveEnv["CODEX_HOME"]?.takeIf { it.isNotBlank() }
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
                xdg="${'$'}{XDG_CONFIG_HOME:-${'$'}HOME/.config}"
                if [ -s "${'$'}xdg/github-copilot/apps.json" ] || [ -s "${'$'}xdg/github-copilot/hosts.json" ] || [ -s "${'$'}HOME/.config/github-copilot/apps.json" ] || [ -s "${'$'}HOME/.config/github-copilot/hosts.json" ]; then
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
                customEnv = effectiveEnv,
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

    private fun hostFile(context: Context, runtime: RuntimeEnvironment, guestPath: String): File? =
        runCatching { RuntimeEnvironments.guestHostFile(context, runtime, guestPath) }.getOrNull()

    private fun nonEmptyFile(file: File?): Boolean = file != null && file.isFile && file.length() > 0L

    private fun fileMatches(file: File?, regex: Regex): Boolean {
        if (!nonEmptyFile(file)) return false
        return runCatching { regex.containsMatchIn(file!!.readText(Charsets.UTF_8)) }.getOrDefault(false)
    }

    private fun probeHostFiles(
        context: Context,
        runtime: RuntimeEnvironment,
        family: CliFamily,
        mergedEnv: Map<String, String>,
    ): CliAuthStatus? {
        if (family == CliFamily.KIRO) return null
        val homeGuest = runtime.homePath.trimEnd('/')
        if (homeGuest.isBlank()) return null
        // Verify host filesystem access to the runtime's HOME before trusting negative results.
        val homeDir = hostFile(context, runtime, homeGuest)
        if (homeDir == null || !homeDir.isDirectory) return null

        fun resolveGuest(customDir: String?, defaultRel: String): String {
            val raw = customDir?.trim()?.takeIf { it.isNotBlank() } ?: "$homeGuest/$defaultRel"
            return when {
                raw.startsWith("~/") -> "$homeGuest/${raw.removePrefix("~/")}"
                raw == "~" -> homeGuest
                else -> raw.trimEnd('/')
            }
        }

        fun candidateBases(customDir: String?, defaultRel: String): List<String> =
            listOf(resolveGuest(customDir, defaultRel), "$homeGuest/$defaultRel").distinct()

        return when (family) {
            CliFamily.CODEBUDDY -> {
                val xdgDataBases = candidateBases(mergedEnv["XDG_DATA_HOME"], ".local/share")
                    .map { "$it/codebuddy" }
                val bases = (candidateBases(mergedEnv["CODEBUDDY_CONFIG_DIR"], ".codebuddy") + xdgDataBases).distinct()
                val hasAccountCreds = bases.any { base ->
                    val authDir = hostFile(context, runtime, "$base/auth")
                    val hasAuthDir = authDir != null && authDir.isDirectory &&
                        (authDir.listFiles()?.isNotEmpty() == true)
                    val hasAuthFile = nonEmptyFile(hostFile(context, runtime, "$base/auth.json")) ||
                        nonEmptyFile(hostFile(context, runtime, "$base/credentials.json")) ||
                        nonEmptyFile(hostFile(context, runtime, "$base/.credentials.json")) ||
                        nonEmptyFile(hostFile(context, runtime, "$base/oauth.json")) ||
                        nonEmptyFile(hostFile(context, runtime, "$base/token.json")) ||
                        nonEmptyFile(hostFile(context, runtime, "$base/session.json"))
                    hasAuthDir || hasAuthFile
                }
                val hasCustomModels = !hasAccountCreds && bases.any { base ->
                    fileMatches(
                        hostFile(context, runtime, "$base/models.json"),
                        Regex("\"(apiKey|models)\"\\s*:"),
                    )
                }
                when {
                    hasAccountCreds -> CliAuthStatus("authenticated", "CodeBuddy 本地账号")
                    hasCustomModels -> CliAuthStatus("authenticated", "CodeBuddy 自定义模型")
                    else -> CliAuthStatus("unauthenticated", null)
                }
            }
            CliFamily.DEEPSEEK -> {
                val hasCred = candidateBases(mergedEnv["DSH_HOME"], ".dsh").any { base ->
                    fileMatches(hostFile(context, runtime, "$base/.credentials.yaml"), Regex("(?m)^\\s*[^#\\s]+:\\s*\\S+"))
                }
                if (hasCred) CliAuthStatus("authenticated", "DSH 凭据")
                else CliAuthStatus("unauthenticated", null)
            }
            CliFamily.CLAUDE -> {
                val hasCred = candidateBases(mergedEnv["CLAUDE_CONFIG_DIR"], ".claude").any { base ->
                    fileMatches(hostFile(context, runtime, "$base/.credentials.json"), Regex("accessToken|oauth"))
                }
                if (hasCred) CliAuthStatus("authenticated", "Claude 账号")
                else CliAuthStatus("unauthenticated", null)
            }
            CliFamily.GEMINI -> {
                val cred = hostFile(context, runtime, "$homeGuest/.gemini/oauth_creds.json")
                if (nonEmptyFile(cred)) CliAuthStatus("authenticated", "Google 账号")
                else CliAuthStatus("unauthenticated", null)
            }
            CliFamily.CODEX -> {
                val hasCred = candidateBases(mergedEnv["CODEX_HOME"], ".codex").any { base ->
                    fileMatches(hostFile(context, runtime, "$base/auth.json"), Regex("tokens|OPENAI_API_KEY|access_token"))
                }
                if (hasCred) CliAuthStatus("authenticated", "Codex 账号")
                else CliAuthStatus("unauthenticated", null)
            }
            CliFamily.QWEN -> {
                val cred = hostFile(context, runtime, "$homeGuest/.qwen/oauth_creds.json")
                if (nonEmptyFile(cred)) CliAuthStatus("authenticated", "Qwen 账号")
                else CliAuthStatus("unauthenticated", null)
            }
            CliFamily.KIMI -> {
                val cred = hostFile(context, runtime, "$homeGuest/.kimi/credentials.json")
                if (nonEmptyFile(cred)) CliAuthStatus("authenticated", "Kimi 账号")
                else CliAuthStatus("unauthenticated", null)
            }
            CliFamily.OPENCODE -> {
                val hasCred = candidateBases(mergedEnv["XDG_DATA_HOME"], ".local/share").any { xdg ->
                    fileMatches(hostFile(context, runtime, "$xdg/opencode/auth.json"), Regex("\"key\"|\"access\"|\"refresh\""))
                }
                if (hasCred) CliAuthStatus("authenticated", "OpenCode 本地凭据")
                else CliAuthStatus("unauthenticated", null)
            }
            CliFamily.COPILOT -> {
                val xdg = resolveGuest(mergedEnv["XDG_CONFIG_HOME"], ".config")
                val candidates = listOf(
                    hostFile(context, runtime, "$xdg/github-copilot/apps.json"),
                    hostFile(context, runtime, "$xdg/github-copilot/hosts.json"),
                    hostFile(context, runtime, "$homeGuest/.config/github-copilot/apps.json"),
                    hostFile(context, runtime, "$homeGuest/.config/github-copilot/hosts.json"),
                )
                if (candidates.any(::nonEmptyFile)) CliAuthStatus("authenticated", "GitHub Copilot")
                else null
            }
            CliFamily.KIRO -> null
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

    internal fun terminalCommandForAuthMethod(
        providerCommand: List<String>,
        methodCommand: List<String>,
        methodArgs: List<String>,
        resolvedBin: String,
    ): List<String> {
        if (methodCommand.isNotEmpty()) {
            val head = resolvedBin.ifBlank { methodCommand.first() }
            return listOf(head) + methodCommand.drop(1) + methodArgs
        }
        return baseCliCommandWithoutAcp(providerCommand, resolvedBin) + methodArgs
    }

    suspend fun resolveTerminalLoginSpec(
        runtime: RuntimeEnvironment,
        provider: AcpProvider,
        workdir: String,
        env: Map<String, String> = emptyMap(),
        context: Context? = null,
    ): CliLoginSpec? = withContext(Dispatchers.IO) {
        val family = identifyCli(provider) ?: return@withContext null
        val rawBin = provider.command.firstOrNull().orEmpty()
        val isIndependentLinux = runtime.identity.type == RuntimeEnvironmentType.INDEPENDENT_LINUX
        val resolvedBin = when {
            rawBin.isBlank() -> ""
            isIndependentLinux -> rawBin
            rawBin.startsWith("/") && context != null &&
                hostFile(context, runtime, rawBin)?.exists() == true -> rawBin
            else -> runCatching { runtime.resolveExecutable(rawBin, workdir, env) }.getOrDefault(rawBin)
        }
        val baseCmd = baseCliCommandWithoutAcp(provider.command, resolvedBin)

        when (family) {
            CliFamily.CODEBUDDY -> {
                val cmd = baseCmd.ifEmpty {
                    listOf(
                        if (isIndependentLinux) "codebuddy"
                        else runCatching { runtime.resolveExecutable("codebuddy", workdir, env) }.getOrDefault("codebuddy")
                    )
                }
                CliLoginSpec(
                    command = cmd,
                    hint = "[Agclio] 正在启动 CodeBuddy 交互式登录。若直接进入对话界面，请先输入 /login 完成登录，再输入 /exit 退出并点击下方按钮验证。\n\n",
                )
            }
            CliFamily.DEEPSEEK -> {
                val dshAcp = resolveOptionalLoginExecutable(runtime, "dsh-acp", workdir, env, context)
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
                val gh = resolveOptionalLoginExecutable(runtime, "gh", workdir, env, context)
                if (!gh.isNullOrBlank()) CliLoginSpec(command = listOf(gh, "auth", "login")) else null
            }
        }
    }

    private fun resolveOptionalLoginExecutable(
        runtime: RuntimeEnvironment,
        name: String,
        workdir: String,
        env: Map<String, String>,
        context: Context?,
    ): String? {
        if (runtime.identity.type == RuntimeEnvironmentType.INDEPENDENT_LINUX && context != null) {
            val guestPath = buildList {
                env["PATH"]?.split(':')?.filter { it.startsWith("/") }?.let(::addAll)
                runCatching { runtime.processEnvironmentDefaults()["PATH"] }
                    .getOrNull()
                    ?.split(':')
                    ?.filter { it.startsWith("/") }
                    ?.let(::addAll)
            }.distinct()
            for (dir in guestPath) {
                val candidate = "${dir.trimEnd('/')}/$name"
                val host = hostFile(context, runtime, candidate) ?: continue
                if (host.isFile && host.canExecute()) return candidate
            }
        }
        return runCatching { runtime.resolveExecutable(name, workdir, env) }.getOrNull()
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
