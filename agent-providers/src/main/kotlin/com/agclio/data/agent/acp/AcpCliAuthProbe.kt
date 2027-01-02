package com.agclio.data.agent.acp

import android.content.Context
import com.agclio.data.local.AgentPersistentStorage
import com.agclio.data.local.AgentPersistentStorage.AgentScope
import com.agclio.data.local.RuntimeEnvironment
import com.agclio.data.local.RuntimeEnvironments
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Fallback authentication status probe for ACP CLIs that do not advertise optional
 * ACP `agentCapabilities.auth.status`. Checks provider/profile env keys and the
 * profile-scoped credential directories mounted into the active runtime.
 */
object AcpCliAuthProbe {
    data class CliAuthStatus(
        val state: String,
        val accountLabel: String? = null,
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

    /**
     * Fast, zero-process-spawn check using env keys and host-visible profile credential files.
     * Safe to run on settings page open or app resume.
     */
    suspend fun probeHostStatus(
        context: Context,
        runtime: RuntimeEnvironment,
        provider: AcpProvider,
        profile: String = AgentPersistentStorage.activeProfile(context),
    ): CliAuthStatus? = withContext(Dispatchers.IO) {
        val effectiveEnv = runCatching {
            AgentPersistentStorage.guestAgentEnvironment(context, runtime, profile)
        }.getOrDefault(emptyMap()) + provider.environment
        val family = identifyCli(provider)
        if (family == null) {
            val hasEnvKey = effectiveEnv.entries.any { (k, v) ->
                v.isNotBlank() && (k.endsWith("_API_KEY") || k.endsWith("_AUTH_TOKEN"))
            }
            return@withContext if (hasEnvKey) CliAuthStatus("authenticated", "API Key") else null
        }

        envKeyStatus(family, effectiveEnv)?.let { return@withContext it }
        probeHostFiles(context, runtime, profile, family, effectiveEnv)
    }

    /**
     * Full fallback probe: checks env keys and host profile files first, and only runs a
     * lightweight guest command for CLIs whose auth state cannot be read from files (e.g. Kiro, gh CLI).
     */
    suspend fun probeStatus(
        context: Context,
        runtime: RuntimeEnvironment,
        provider: AcpProvider,
        profile: String = AgentPersistentStorage.activeProfile(context),
    ): CliAuthStatus? = withContext(Dispatchers.IO) {
        probeHostStatus(context, runtime, provider, profile)?.let { return@withContext it }
        val family = identifyCli(provider) ?: return@withContext null
        val checkCmd = when (family) {
            CliFamily.KIRO -> """
                if command -v kiro-cli >/dev/null 2>&1 && kiro-cli whoami >/dev/null 2>&1; then
                  echo "AUTH:Kiro"
                else
                  echo "UNAUTH"
                fi
            """.trimIndent()
            CliFamily.COPILOT -> """
                if command -v gh >/dev/null 2>&1 && gh auth status >/dev/null 2>&1; then
                  echo "AUTH:GitHub CLI"
                else
                  echo "UNAUTH"
                fi
            """.trimIndent()
            else -> return@withContext null
        }
        val effectiveEnv = runCatching {
            AgentPersistentStorage.guestAgentEnvironment(context, runtime, profile)
        }.getOrDefault(emptyMap()) + provider.environment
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

    internal fun probeFamilyDirectories(
        family: CliFamily,
        candidateDirs: List<File>,
    ): CliAuthStatus? {
        val existingDirs = candidateDirs.filter { it.isDirectory }
        if (existingDirs.isEmpty()) return null
        return when (family) {
            CliFamily.CODEBUDDY -> {
                val hasAccountCreds = existingDirs.any { dir ->
                    val authDir = File(dir, "auth")
                    val hasAuthDir = authDir.isDirectory && (authDir.listFiles()?.isNotEmpty() == true)
                    val hasAuthFile = listOf(
                        "auth.json",
                        "credentials.json",
                        ".credentials.json",
                        "oauth.json",
                        "token.json",
                        "session.json",
                    ).any { nonEmptyFile(File(dir, it)) }
                    hasAuthDir || hasAuthFile
                }
                val hasCustomModels = !hasAccountCreds && existingDirs.any { dir ->
                    fileMatches(File(dir, "models.json"), Regex("\"(apiKey|models)\"\\s*:"))
                }
                when {
                    hasAccountCreds -> CliAuthStatus("authenticated", "CodeBuddy")
                    hasCustomModels -> CliAuthStatus("authenticated", "CodeBuddy")
                    else -> CliAuthStatus("unauthenticated", null)
                }
            }
            CliFamily.DEEPSEEK -> {
                val hasCred = existingDirs.any { dir ->
                    fileMatches(File(dir, ".credentials.yaml"), Regex("(?m)^\\s*[^#\\s]+:\\s*\\S+"))
                }
                if (hasCred) CliAuthStatus("authenticated", "DeepSeek")
                else CliAuthStatus("unauthenticated", null)
            }
            CliFamily.CLAUDE -> {
                val hasCred = existingDirs.any { dir ->
                    fileMatches(File(dir, ".credentials.json"), Regex("accessToken|oauth"))
                }
                if (hasCred) CliAuthStatus("authenticated", "Claude")
                else CliAuthStatus("unauthenticated", null)
            }
            CliFamily.GEMINI -> {
                val hasCred = existingDirs.any { dir -> nonEmptyFile(File(dir, "oauth_creds.json")) }
                if (hasCred) CliAuthStatus("authenticated", "Google")
                else CliAuthStatus("unauthenticated", null)
            }
            CliFamily.CODEX -> {
                val hasCred = existingDirs.any { dir ->
                    fileMatches(File(dir, "auth.json"), Regex("tokens|OPENAI_API_KEY|access_token"))
                }
                if (hasCred) CliAuthStatus("authenticated", "Codex")
                else CliAuthStatus("unauthenticated", null)
            }
            CliFamily.QWEN -> {
                val hasCred = existingDirs.any { dir -> nonEmptyFile(File(dir, "oauth_creds.json")) }
                if (hasCred) CliAuthStatus("authenticated", "Qwen")
                else CliAuthStatus("unauthenticated", null)
            }
            CliFamily.KIMI -> {
                val hasCred = existingDirs.any { dir -> nonEmptyFile(File(dir, "credentials.json")) }
                if (hasCred) CliAuthStatus("authenticated", "Kimi")
                else CliAuthStatus("unauthenticated", null)
            }
            CliFamily.OPENCODE -> {
                val hasCred = existingDirs.any { dir ->
                    fileMatches(File(dir, "auth.json"), Regex("\"key\"|\"access\"|\"refresh\""))
                }
                if (hasCred) CliAuthStatus("authenticated", "OpenCode")
                else CliAuthStatus("unauthenticated", null)
            }
            CliFamily.COPILOT -> {
                val hasCred = existingDirs.any { dir ->
                    nonEmptyFile(File(dir, "apps.json")) ||
                        nonEmptyFile(File(dir, "hosts.json")) ||
                        fileMatches(File(dir, "hosts.yml"), Regex("oauth_token|user:"))
                }
                if (hasCred) CliAuthStatus("authenticated", "GitHub Copilot")
                else null
            }
            CliFamily.KIRO -> null
        }
    }

    private fun probeHostFiles(
        context: Context,
        runtime: RuntimeEnvironment,
        profile: String,
        family: CliFamily,
        mergedEnv: Map<String, String>,
    ): CliAuthStatus? {
        if (family == CliFamily.KIRO) return null
        val homeGuest = runtime.homePath.trimEnd('/')
        fun guestFile(path: String): File? =
            runCatching { RuntimeEnvironments.guestHostFile(context, runtime, path) }.getOrNull()

        fun resolveGuest(customDir: String?, defaultRel: String): List<File> {
            val paths = buildList {
                val raw = customDir?.trim()?.takeIf { it.isNotBlank() }
                if (raw != null) {
                    val normalized = when {
                        raw.startsWith("~/") -> "$homeGuest/${raw.removePrefix("~/")}"
                        raw == "~" -> homeGuest
                        else -> raw.trimEnd('/')
                    }
                    add(normalized)
                }
                if (homeGuest.isNotBlank()) add("$homeGuest/$defaultRel")
            }.distinct()
            return paths.mapNotNull(::guestFile)
        }

        val dirs: List<File> = when (family) {
            CliFamily.CODEBUDDY -> buildList {
                add(AgentPersistentStorage.hostAgentDir(context, AgentScope.CODEBUDDY, profile))
                add(File(AgentPersistentStorage.hostXdgDataDir(context, profile), "codebuddy"))
                addAll(resolveGuest(mergedEnv["CODEBUDDY_CONFIG_DIR"], ".codebuddy"))
                addAll(resolveGuest(mergedEnv["XDG_DATA_HOME"], ".local/share").map { File(it, "codebuddy") })
            }
            CliFamily.DEEPSEEK -> buildList {
                add(AgentPersistentStorage.hostAgentDir(context, AgentScope.DSH, profile))
                addAll(resolveGuest(mergedEnv["DSH_HOME"], ".dsh"))
            }
            CliFamily.CLAUDE -> buildList {
                add(AgentPersistentStorage.hostAgentDir(context, AgentScope.CLAUDE, profile))
                addAll(resolveGuest(mergedEnv["CLAUDE_CONFIG_DIR"], ".claude"))
            }
            CliFamily.GEMINI -> buildList {
                add(AgentPersistentStorage.hostAgyGeminiDir(context, profile))
                addAll(resolveGuest(null, ".gemini"))
            }
            CliFamily.CODEX -> buildList {
                add(AgentPersistentStorage.hostAgentDir(context, AgentScope.CODEX, profile))
                addAll(resolveGuest(mergedEnv["CODEX_HOME"], ".codex"))
            }
            CliFamily.QWEN -> buildList {
                add(AgentPersistentStorage.hostAgentDir(context, AgentScope.QWEN, profile))
                addAll(resolveGuest(null, ".qwen"))
            }
            CliFamily.KIMI -> buildList {
                add(AgentPersistentStorage.hostAgentDir(context, AgentScope.KIMI, profile))
                addAll(resolveGuest(null, ".kimi"))
            }
            CliFamily.OPENCODE -> buildList {
                add(File(AgentPersistentStorage.hostXdgDataDir(context, profile), "opencode"))
                addAll(resolveGuest(mergedEnv["XDG_DATA_HOME"], ".local/share").map { File(it, "opencode") })
            }
            CliFamily.COPILOT -> buildList {
                add(AgentPersistentStorage.hostCopilotConfigDir(context, profile))
                add(AgentPersistentStorage.hostGhConfigDir(context, profile))
                add(File(AgentPersistentStorage.hostXdgConfigDir(context, profile), "github-copilot"))
                addAll(resolveGuest(mergedEnv["XDG_CONFIG_HOME"], ".config").map { File(it, "github-copilot") })
            }
            CliFamily.KIRO -> emptyList()
        }.distinctBy { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }

        return probeFamilyDirectories(family, dirs)
    }

    private fun nonEmptyFile(file: File?): Boolean = file != null && file.isFile && file.length() > 0L

    private fun fileMatches(file: File?, regex: Regex): Boolean {
        if (!nonEmptyFile(file)) return false
        return runCatching { regex.containsMatchIn(file!!.readText(Charsets.UTF_8)) }.getOrDefault(false)
    }
}
