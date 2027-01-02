package com.agclio.data.local

import android.content.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

enum class TerminalCommandPhase {
    IDLE,
    RUNNING,
    SUCCEEDED,
    FAILED
}

data class TerminalCommandState(
    val phase: TerminalCommandPhase = TerminalCommandPhase.IDLE,
    val exitCode: Int? = null
)

/**
 * Lightweight streaming parser for OSC 133 shell integration sequences:
 * - `ESC ] 133 ; A (BEL | ST)` — prompt start (clears stale RUNNING if D was omitted)
 * - `ESC ] 133 ; C (BEL | ST)` — command execution started
 * - `ESC ] 133 ; D [; exitCode] (BEL | ST)` — command execution finished
 */
internal class Osc133StateParser(
    private val onState: (TerminalCommandState) -> Unit
) {
    private enum class ParseState {
        NORMAL,
        ESC,
        OSC_PAYLOAD,
        OSC_ESC
    }

    private var parseState = ParseState.NORMAL
    private var lastPhase = TerminalCommandPhase.IDLE
    private val payload = StringBuilder(32)

    fun feed(bytes: ByteArray, offset: Int = 0, count: Int = bytes.size) {
        val end = (offset + count).coerceAtMost(bytes.size)
        for (i in offset until end) {
            val b = bytes[i].toInt() and 0xFF
            when (parseState) {
                ParseState.NORMAL -> {
                    if (b == 0x1B) parseState = ParseState.ESC
                }
                ParseState.ESC -> {
                    if (b == ']'.code) {
                        payload.setLength(0)
                        parseState = ParseState.OSC_PAYLOAD
                    } else if (b != 0x1B) {
                        parseState = ParseState.NORMAL
                    }
                }
                ParseState.OSC_PAYLOAD -> {
                    when (b) {
                        0x07 -> {
                            handlePayload()
                            parseState = ParseState.NORMAL
                        }
                        0x1B -> parseState = ParseState.OSC_ESC
                        else -> {
                            if (payload.length < 64) {
                                payload.append(b.toChar())
                            } else {
                                parseState = ParseState.NORMAL
                            }
                        }
                    }
                }
                ParseState.OSC_ESC -> {
                    if (b == '\\'.code) {
                        handlePayload()
                    }
                    parseState = ParseState.NORMAL
                }
            }
        }
    }

    fun reset() {
        parseState = ParseState.NORMAL
        payload.setLength(0)
        if (lastPhase == TerminalCommandPhase.RUNNING) {
            lastPhase = TerminalCommandPhase.IDLE
            onState(TerminalCommandState(TerminalCommandPhase.IDLE))
        }
    }

    private fun handlePayload() {
        val raw = payload.toString()
        if (!raw.startsWith("133;")) return
        val rest = raw.substring(4)
        if (rest.isEmpty()) return
        when (rest[0]) {
            'C' -> {
                lastPhase = TerminalCommandPhase.RUNNING
                onState(TerminalCommandState(TerminalCommandPhase.RUNNING))
            }
            'D' -> {
                val exitCode = rest.substringAfter(';', missingDelimiterValue = "0")
                    .substringBefore(';')
                    .trim()
                    .toIntOrNull() ?: 0
                val next = if (exitCode == 0) {
                    TerminalCommandState(TerminalCommandPhase.SUCCEEDED, 0)
                } else {
                    TerminalCommandState(TerminalCommandPhase.FAILED, exitCode)
                }
                lastPhase = next.phase
                onState(next)
            }
            'A' -> {
                if (lastPhase == TerminalCommandPhase.RUNNING) {
                    lastPhase = TerminalCommandPhase.IDLE
                    onState(TerminalCommandState(TerminalCommandPhase.IDLE))
                }
            }
        }
    }
}

/**
 * Installs a lightweight interactive shell rc file inside the Linux rootfs that provides:
 * - Static semantic red/green dot (`●`) + failure exit code + distro/cwd prompt (no duration noise)
 * - OSC 133 (`A` / `B` / `C` / `D;exitCode`) markers for live running/stop UI feedback
 */
internal object TerminalShellIntegration {
    private const val GUEST_RC_PATH = "/tmp/.agclio_shell_rc.sh"

    fun prepareIndependentLinuxRequest(
        context: Context,
        distro: LinuxTerminalRuntime,
        preferredShell: String?,
        defaultArgv: List<String>,
        cwd: String,
        environment: Map<String, String>
    ): RuntimeLaunchRequest {
        val distroLabel = distro.container.lowercase().ifBlank { "linux" }
        val root = LinuxEnvironmentManager.rootfs(context, distro)
        val bashPath = listOf("/bin/bash", "/usr/bin/bash").firstOrNull { path ->
            LinuxRootfsIdentity.resolve(root, path)?.let { it.isFile && it.canExecute() } == true
        }
        val rcInstalled = installGuestRc(root, distroLabel)

        val chosenShell = preferredShell ?: bashPath
        val argv = when {
            chosenShell != null && rcInstalled && chosenShell.endsWith("/bash") ->
                listOf(chosenShell, "--rcfile", GUEST_RC_PATH, "-i")
            chosenShell != null ->
                listOf(chosenShell, defaultArgv.last())
            else ->
                defaultArgv
        }

        val extraEnv = buildMap {
            putAll(environment)
            if (chosenShell != null) put("SHELL", chosenShell)
            if (rcInstalled) put("ENV", GUEST_RC_PATH)
            if (!containsKey("PS1")) {
                put("PS1", "\u001b[32m●\u001b[0m \u001b[1;34m$distroLabel\u001b[0m:\u001b[35m\$PWD\u001b[0m # ")
            }
        }
        return RuntimeLaunchRequest(argv, cwd, extraEnv)
    }

    private fun installGuestRc(root: File, distroLabel: String): Boolean = runCatching {
        val tmpDir = File(root, "tmp")
        if (!tmpDir.exists()) tmpDir.mkdirs()
        val target = File(tmpDir, ".agclio_shell_rc.sh")
        val content = buildRcScript(distroLabel)
        val existing = runCatching { if (target.isFile) target.readText(Charsets.UTF_8) else null }.getOrNull()
        if (existing == content) return true
        val stage = Files.createTempFile(tmpDir.toPath(), ".agclio_rc_", ".tmp")
        try {
            Files.write(stage, content.toByteArray(Charsets.UTF_8))
            stage.toFile().setReadable(true, false)
            Files.move(stage, target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(stage)
        }
        true
    }.getOrDefault(false)

    private fun buildRcScript(distroLabel: String): String {
        val safeLabel = distroLabel.replace(Regex("[^A-Za-z0-9._-]"), "")
        return """
            # Agclio interactive terminal prompt & OSC 133 integration
            if [ -n "${'$'}BASH_VERSION" ]; then
              __agclio_initialized=0
              __agclio_in_prompt=0
              __agclio_preexec() {
                if [ "${'$'}__agclio_in_prompt" = "1" ]; then return; fi
                case "${'$'}BASH_COMMAND" in
                  __agclio_prompt_cmd*) return ;;
                esac
                printf '\033]133;C\007'
              }
              __agclio_prompt_cmd() {
                local __ec=${'$'}?
                __agclio_in_prompt=1
                if [ "${'$'}__agclio_initialized" = "0" ]; then
                  __agclio_initialized=1
                  printf '\033]133;A\007'
                  PS1='\[\033[90m\]●\[\033[0m\] \[\033[1;34m\]$safeLabel\[\033[0m\]:\[\033[35m\]\w\[\033[0m\] # \[\033]133;B\007\]'
                elif [ "${'$'}__ec" = "0" ]; then
                  printf '\033]133;D;0\007\033]133;A\007'
                  PS1='\[\033[32m\]●\[\033[0m\] \[\033[1;34m\]$safeLabel\[\033[0m\]:\[\033[35m\]\w\[\033[0m\] # \[\033]133;B\007\]'
                else
                  printf '\033]133;D;%s\007\033]133;A\007' "${'$'}__ec"
                  PS1="\[\033[31m\]● ${'$'}{__ec}\[\033[0m\] \[\033[1;34m\]$safeLabel\[\033[0m\]:\[\033[35m\]\w\[\033[0m\] # \[\033]133;B\007\]"
                fi
                __agclio_in_prompt=0
              }
              PROMPT_COMMAND="__agclio_prompt_cmd"
              trap '__agclio_preexec' DEBUG
            else
              PS1='\[\033[32m\]●\[\033[0m\] $safeLabel:${'$'}PWD # '
              case "${'$'}PS1" in
                *'\['*) PS1="$(printf '\033[32m●\033[0m \033[1;34m%s\033[0m:\033[35m%s\033[0m # ' "$safeLabel" '${'$'}PWD')" ;;
              esac
            fi
        """.trimIndent() + "\n"
    }
}
