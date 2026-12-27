package ai.antigem.data.memory

import android.content.Context
import ai.antigem.data.agent.agy.AgyNativeConfigKind as Kind
import ai.antigem.data.agent.agy.AgyNativeConfigManager
import ai.antigem.data.agent.agy.AgyNativeConfigSnapshot
import ai.antigem.data.context.GlobalContext
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import kotlinx.coroutines.CancellationException

internal fun managedBlockSpan(
    original: String,
    startMarker: String,
    endMarker: String,
    allowEofAfterStart: Boolean,
    conflictMessage: String
): IntRange? {
    val start = original.indexOf(startMarker)
    val end = original.indexOf(endMarker)
    if (start < 0 && end < 0) return null
    val afterStartOk = if (start + startMarker.length == original.length) allowEofAfterStart
        else original.getOrNull(start + startMarker.length) in listOf('\r', '\n')
    require(start >= 0 && end > start &&
        original.indexOf(startMarker, start + startMarker.length) < 0 &&
        original.indexOf(endMarker, end + endMarker.length) < 0 &&
        (start == 0 || original[start - 1] == '\n') &&
        afterStartOk &&
        original.getOrNull(end - 1) == '\n' &&
        (end + endMarker.length == original.length || original[end + endMarker.length] in "\r\n")) {
        conflictMessage
    }
    return start until (end + endMarker.length)
}

/** Explicit user-level native instructions, not a second prompt injection path. */
object NativeGlobalContextBlock {
    const val START = "<!-- agclio:global-context:start -->"
    const val END = "<!-- agclio:global-context:end -->"

    private fun span(original: String): IntRange? = managedBlockSpan(
        original = original,
        startMarker = START,
        endMarker = END,
        allowEofAfterStart = false,
        conflictMessage = "全局指令的 Agclio 管理区块存在冲突，请手动检查。"
    )

    fun block(original: String): String? = span(original)?.let { original.substring(it) }

    /** Compare managed content only; unrelated changes in the user file are not drift. */
    fun state(original: String, entries: List<GlobalContext.Entry>): NativeGlobalContextState {
        val before = block(original)
        val after = block(render(original, entries))
        return when {
            before == null && after == null -> NativeGlobalContextState.NO_INSTRUCTIONS
            before == null -> NativeGlobalContextState.NOT_PUBLISHED
            after == null -> NativeGlobalContextState.REMOVE_REQUIRED
            before == after -> NativeGlobalContextState.IN_SYNC
            else -> NativeGlobalContextState.UPDATE_REQUIRED
        }
    }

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

enum class NativeGlobalContextTarget(val label: String, val kind: Kind) {
    CODEX("Codex", Kind.CODEX_USER_AGENTS),
    CLAUDE("Claude", Kind.CLAUDE_USER_RULES),
    AGY("Antigravity", Kind.AGENTS_MD),
    OPENCODE("OpenCode", Kind.OPENCODE_USER_AGENTS),
    DSH("DeepSeek", Kind.DSH_HOME_AGENTS)
}

enum class NativeGlobalContextState(val label: String) {
    NO_INSTRUCTIONS("无需发布"),
    NOT_PUBLISHED("未发布"),
    IN_SYNC("文件内容一致"),
    UPDATE_REQUIRED("待更新"),
    REMOVE_REQUIRED("待撤销"),
    UNAVAILABLE("无法核验")
}

data class NativeGlobalContextObservation(
    val target: NativeGlobalContextTarget,
    val state: NativeGlobalContextState,
    val path: String? = null,
    /** A preflight blocker does not mean the file is absent or out of sync. */
    val diagnostic: String? = null
)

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

    internal suspend fun preflight(destination: NativeGlobalContextTarget, snapshot: AgyNativeConfigSnapshot, text: String,
        hasManagedContent: Boolean = NativeGlobalContextBlock.block(text) != null) {
        verify(snapshot.runtimeId)
        if (!hasManagedContent) return // allow cleanup even with an active override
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
        val runtime = RuntimeEnvironments.current(app)
        verify(runtime.id)
        val shell = runtime.resolveExecutable("sh", runtime.homePath)
        val managedDir = if (RuntimeEnvironments.independentDistro(runtime) != null) when (destination) {
            NativeGlobalContextTarget.CODEX -> AgentPersistentStorage.guestAgentDir(app, runtime, AgentPersistentStorage.AgentScope.CODEX).trimEnd('/')
            NativeGlobalContextTarget.CLAUDE -> AgentPersistentStorage.guestAgentDir(app, runtime, AgentPersistentStorage.AgentScope.CLAUDE).trimEnd('/')
            NativeGlobalContextTarget.OPENCODE -> AgentPersistentStorage.guestXdgConfigDir(app, runtime).trimEnd('/')
            NativeGlobalContextTarget.DSH -> AgentPersistentStorage.guestAgentDir(app, runtime, AgentPersistentStorage.AgentScope.DSH).trimEnd('/')
            NativeGlobalContextTarget.AGY -> ""
        } else ""
        val script = when (destination) {
            NativeGlobalContextTarget.CODEX -> "test -z \"\${CODEX_HOME:-}\" || test \"\$CODEX_HOME\" = \"\$1/.codex\" || (test -n \"\$2\" && test \"\$CODEX_HOME\" = \"\$2\")"
            NativeGlobalContextTarget.CLAUDE -> "test -z \"\${CLAUDE_CONFIG_DIR:-}\" || test \"\$CLAUDE_CONFIG_DIR\" = \"\$1/.claude\" || (test -n \"\$2\" && test \"\$CLAUDE_CONFIG_DIR\" = \"\$2\")"
            NativeGlobalContextTarget.OPENCODE -> "test -z \"\${XDG_CONFIG_HOME:-}\" || test \"\$XDG_CONFIG_HOME\" = \"\$1/.config\" || (test -n \"\$2\" && test \"\$XDG_CONFIG_HOME\" = \"\$2\")"
            NativeGlobalContextTarget.DSH -> "test -z \"\${DSH_HOME:-}\" || test \"\$DSH_HOME\" = \"\$1/.dsh\" || (test -n \"\$2\" && test \"\$DSH_HOME\" = \"\$2\")"
            NativeGlobalContextTarget.AGY -> "exit 0"
        }
        val result = runtime.executeArgv(listOf(shell, "-c", script, "agclio-global-context", runtime.homePath.trimEnd('/'), managedDir), timeoutSeconds = 10)
        check(result.exitCode == 0) { "运行环境使用自定义配置目录，请在原生终端管理，未写入默认路径。" }
        verify(snapshot.runtimeId)
    }

    /** Read current bytes, never a persisted success flag. A blocked native path
     * is reported separately from the actual managed-block comparison. */
    suspend fun observe(destination: NativeGlobalContextTarget, runtimeId: String,
        entries: List<GlobalContext.Entry>): NativeGlobalContextObservation {
        var path: String? = null
        return try {
            verify(runtimeId)
            val snapshot = manager.inspect(destination.kind)
            verify(runtimeId)
            check(snapshot.runtimeId == runtimeId) { "运行环境已切换。" }
            path = snapshot.path
            val rustRender = MemoryBridgeClient.renderGlobalContextBlock(
                original = snapshot.text,
                entries = entries.map {
                    MemoryBridgeClient.GlobalContextBlockEntry(it.title, it.text, it.enabled, it.nativeOnly)
                }
            ).getOrNull()
            val state = when (rustRender?.state) {
                "no_instructions" -> NativeGlobalContextState.NO_INSTRUCTIONS
                "not_published" -> NativeGlobalContextState.NOT_PUBLISHED
                "in_sync" -> NativeGlobalContextState.IN_SYNC
                "update_required" -> NativeGlobalContextState.UPDATE_REQUIRED
                "remove_required" -> NativeGlobalContextState.REMOVE_REQUIRED
                else -> NativeGlobalContextBlock.state(snapshot.text, entries)
            }
            val updated = rustRender?.updated ?: NativeGlobalContextBlock.render(snapshot.text, entries)
            val diagnostic = try {
                preflight(destination, snapshot, updated)
                null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                failure.message ?: "默认原生路径无法确认。"
            }
            verify(runtimeId)
            check(GlobalContext.nativeEntries() == entries) { "应用指令已变化，请重新核验。" }
            NativeGlobalContextObservation(destination, state, path, diagnostic)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            NativeGlobalContextObservation(destination, NativeGlobalContextState.UNAVAILABLE, path,
                failure.message ?: "无法读取原生指令。")
        }
    }

    suspend fun preview(destination: NativeGlobalContextTarget, remove: Boolean = false,
        expectedRuntimeId: String? = null): Preview {
        verify(expectedRuntimeId)
        val snapshot = manager.inspect(destination.kind)
        verify(snapshot.runtimeId)
        check(expectedRuntimeId == null || expectedRuntimeId == snapshot.runtimeId) { "运行环境已切换。" }
        val entries = GlobalContext.nativeEntries()
        val targetEntries = if (remove) emptyList() else entries
        val updated = MemoryBridgeClient.renderGlobalContextBlock(
            original = snapshot.text,
            entries = targetEntries.map {
                MemoryBridgeClient.GlobalContextBlockEntry(it.title, it.text, it.enabled, it.nativeOnly)
            }
        ).getOrNull()?.updated ?: NativeGlobalContextBlock.render(snapshot.text, targetEntries)
        preflight(destination, snapshot, updated)
        return Preview(destination, snapshot, entries, updated)
    }

    suspend fun publish(preview: Preview): AgyNativeConfigSnapshot {
        verify(preview.snapshot.runtimeId)
        check(GlobalContext.nativeEntries() == preview.entries) { "应用全局指令已变化，请重新预览。" }
        preflight(preview.destination, preview.snapshot, preview.updated)
        verify(preview.snapshot.runtimeId)
        check(GlobalContext.nativeEntries() == preview.entries) { "应用全局指令已变化，请重新预览。" }
        // Even an unchanged preview must be checked against current bytes.
        val current = manager.inspect(preview.destination.kind)
        check(current.runtimeId == preview.snapshot.runtimeId && current.path == preview.snapshot.path &&
            current.exists == preview.snapshot.exists && current.text == preview.snapshot.text) {
            "原生文件已变化，请重新预览。"
        }
        verify(preview.snapshot.runtimeId)
        check(GlobalContext.nativeEntries() == preview.entries) { "应用全局指令已变化，请重新预览。" }
        if (!preview.changed) return current
        return manager.save(preview.snapshot, preview.updated)
    }
}
