package ai.antigem.data.memory

import android.content.Context
import ai.antigem.data.agent.agy.AgyNativeConfigKind as Kind
import ai.antigem.data.agent.agy.AgyNativeConfigManager
import ai.antigem.data.agent.agy.AgyNativeConfigSnapshot
import ai.antigem.data.context.GlobalContext
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences

/** Explicit user-level native instructions, not a second prompt injection path. */
object NativeGlobalContextBlock {
    const val START = "<!-- agclio:global-context:start -->"
    const val END = "<!-- agclio:global-context:end -->"

    private fun span(original: String): IntRange? {
        val a = original.indexOf(START)
        val b = original.indexOf(END)
        if (a < 0 && b < 0) return null
        require(a >= 0 && b > a &&
            original.indexOf(START, a + START.length) < 0 &&
            original.indexOf(END, b + END.length) < 0 &&
            (a == 0 || original[a - 1] == '\n') &&
            original.getOrNull(a + START.length) in listOf('\r', '\n') &&
            original.getOrNull(b - 1) == '\n' &&
            (b + END.length == original.length || original[b + END.length] in "\r\n")) {
            "全局指令的 Agclio 管理区块存在冲突，请手动检查。"
        }
        return a until (b + END.length)
    }

    fun block(original: String): String? = span(original)?.let { original.substring(it) }

    fun render(original: String, entries: List<GlobalContext.Entry>): String {
        val range = span(original)
        val active = entries.filter { it.enabled && it.nativeOnly && it.text.isNotBlank() }
        val newline = if ("\r\n" in original) "\r\n" else "\n"
        val body = active.joinToString("\n\n") {
            require(!it.title.contains(START) && !it.title.contains(END) &&
                !it.text.contains(START) && !it.text.contains(END)) { "指令包含保留的管理标记。" }
            (if (it.title.isNotBlank()) "### ${it.title.trim()}\n" else "") + it.text.trim()
        }.replace("\r\n", "\n").replace("\n", newline)
        val next = if (body.isEmpty()) "" else listOf(START, "## Agclio user instructions", body, END).joinToString(newline)
        require(next.toByteArray(Charsets.UTF_8).size <= 16 * 1024) { "原生全局指令超过 16 KiB，请精简。" }
        if (range != null) return original.replaceRange(range.first, range.last + 1, next)
        if (next.isEmpty()) return original
        return original + (if (original.isEmpty() || original.endsWith("\n")) "" else newline) + next + newline
    }
}

enum class NativeGlobalContextTarget(val label: String, internal val kind: Kind) {
    CODEX("Codex", Kind.CODEX_USER_AGENTS),
    CLAUDE("Claude", Kind.CLAUDE_USER_RULES),
    AGY("AGY", Kind.AGENTS_MD),
    OPENCODE("OpenCode", Kind.OPENCODE_USER_AGENTS)
}

class NativeGlobalContextPublisher(context: Context) {
    private val app = context.applicationContext
    private val manager = AgyNativeConfigManager(app)

    class Preview internal constructor(
        val destination: NativeGlobalContextTarget,
        val snapshot: AgyNativeConfigSnapshot,
        internal val entries: List<GlobalContext.Entry>,
        internal val updated: String
    ) {
        val before get() = NativeGlobalContextBlock.block(snapshot.text)
        val after get() = NativeGlobalContextBlock.block(updated)
        val changed get() = snapshot.text != updated
    }

    private fun verify(runtimeId: String? = null) {
        check(!AuthPreferences.isRemoteEndpoint() && !AuthPreferences.currentRemoteMode &&
            (runtimeId == null || RuntimeEnvironments.current(app).id == runtimeId)) {
            "仅支持当前本地运行环境；环境切换后请重新预览。"
        }
    }

    private suspend fun preflight(destination: NativeGlobalContextTarget, snapshot: AgyNativeConfigSnapshot, text: String) {
        verify(snapshot.runtimeId)
        if (NativeGlobalContextBlock.block(text) == null) return // allow cleanup even with an active override
        when (destination) {
            NativeGlobalContextTarget.CODEX -> {
                val override = manager.inspect(Kind.CODEX_USER_OVERRIDE)
                check(override.runtimeId == snapshot.runtimeId && override.text.isBlank()) {
                    "Codex 存在全局 AGENTS.override.md，普通 AGENTS.md 可能不生效。请在原生配置中处理。"
                }
                require(text.toByteArray(Charsets.UTF_8).size <= 32 * 1024) { "Codex 全局指令超过默认读取预算，请先精简。" }
            }
            NativeGlobalContextTarget.OPENCODE -> {
                if (!snapshot.exists) {
                    val fallback = manager.inspect(Kind.CLAUDE_USER_MD)
                    check(fallback.runtimeId == snapshot.runtimeId && fallback.text.isBlank()) {
                        "创建 OpenCode 全局 AGENTS.md 可能遮蔽原有 Claude 全局指令；请先在原生配置中迁移或合并。"
                    }
                }
            }
            else -> Unit
        }
        // The default paths are only valid when custom directory overrides are absent.
        val runtime = RuntimeEnvironments.requireRustStdio(RuntimeEnvironments.current(app))
        verify(runtime.id)
        val shell = runtime.resolveExecutable("sh", runtime.homePath)
        val script = when (destination) {
            NativeGlobalContextTarget.CODEX -> "test -z \"\${CODEX_HOME:-}\" || test \"\$CODEX_HOME\" = \"\$1/.codex\""
            NativeGlobalContextTarget.CLAUDE -> "test -z \"\${CLAUDE_CONFIG_DIR:-}\" || test \"\$CLAUDE_CONFIG_DIR\" = \"\$1/.claude\""
            NativeGlobalContextTarget.OPENCODE -> "test -z \"\${XDG_CONFIG_HOME:-}\" || test \"\$XDG_CONFIG_HOME\" = \"\$1/.config\""
            NativeGlobalContextTarget.AGY -> "exit 0"
        }
        val result = runtime.executeArgv(listOf(shell, "-c", script, "agclio-global-context", runtime.homePath.trimEnd('/')), timeoutSeconds = 10)
        check(result.exitCode == 0) { "运行环境使用自定义配置目录，请在原生终端管理，未写入默认路径。" }
        verify(snapshot.runtimeId)
    }

    suspend fun preview(destination: NativeGlobalContextTarget, remove: Boolean = false): Preview {
        verify()
        val snapshot = manager.inspect(destination.kind)
        verify(snapshot.runtimeId)
        val entries = GlobalContext.nativeEntries()
        val updated = NativeGlobalContextBlock.render(snapshot.text, if (remove) emptyList() else entries)
        preflight(destination, snapshot, updated)
        return Preview(destination, snapshot, entries, updated)
    }

    suspend fun publish(preview: Preview): AgyNativeConfigSnapshot {
        verify(preview.snapshot.runtimeId)
        check(GlobalContext.nativeEntries() == preview.entries) { "应用全局指令已变化，请重新预览。" }
        preflight(preview.destination, preview.snapshot, preview.updated)
        verify(preview.snapshot.runtimeId)
        check(GlobalContext.nativeEntries() == preview.entries) { "应用全局指令已变化，请重新预览。" }
        if (!preview.changed) return preview.snapshot
        return manager.save(preview.snapshot, preview.updated)
    }
}
