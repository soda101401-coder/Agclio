package ai.antigem.data.memory

import android.content.Context
import ai.antigem.data.agent.agy.AgyNativeConfigKind
import ai.antigem.data.agent.agy.AgyNativeConfigManager
import ai.antigem.data.agent.agy.AgyNativeConfigSnapshot
import ai.antigem.data.agent.agy.AgyNativeConfigTarget
import ai.antigem.data.agent.agy.AgyConfigPatch
import ai.antigem.data.agent.agy.validateNativeAgyConfig
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** An explicitly published index of public project memories. Bodies stay in the existing store. */
object ProjectMemoryIndex {
    private const val START = "<!-- agclio:project-memory:start -->"
    private const val END = "<!-- agclio:project-memory:end -->"
    private const val PREFIX = "~/.antigem/memory/projects/"

    private fun component(value: String): Boolean =
        value.isNotBlank() && !value.startsWith('.') && value.length <= 255 &&
            value.none { it.isISOControl() || it in "/\\`<>[]" }

    fun reference(memory: MemoryBridgeClient.Memory, project: String): String {
        require(memory.isProject && memory.project == project && component(memory.projectDir) &&
            component(memory.file) && memory.file.endsWith(".md") &&
            !memory.file.equals("INDEX.md", ignoreCase = true) &&
            memory.id == "projects/${memory.projectDir}/${memory.file}") { "无效或跨项目的记忆引用。" }
        return PREFIX + memory.projectDir + "/" + memory.file
    }

    private fun bounds(original: String): IntRange? {
        val start = original.indexOf(START)
        val end = original.indexOf(END)
        if (start < 0 && end < 0) return null
        require(start >= 0 && end > start &&
            original.indexOf(START, start + START.length) < 0 &&
            original.indexOf(END, end + END.length) < 0 &&
            (start == 0 || original[start - 1] == '\n') &&
            (start + START.length == original.length || original[start + START.length] in "\r\n") &&
            original.getOrNull(end - 1) == '\n' &&
            (end + END.length == original.length || original[end + END.length] in "\r\n")) {
            "项目指令的 Agclio 管理区块存在冲突，请手动检查。"
        }
        return start until (end + END.length)
    }

    fun managedBlock(original: String): String? = bounds(original)?.let { original.substring(it) }

    fun references(original: String): Set<String> = managedBlock(original)?.lineSequence()
        ?.filter { it.startsWith("- `") && it.endsWith("`") }
        ?.map { it.removePrefix("- `").removeSuffix("`") }
        ?.toSet().orEmpty()

    /** Only managed references are known; other user-owned rules remain outside this inventory. */
    fun unresolved(original: String, knownReferences: Set<String>): Set<String> =
        references(original) - knownReferences

    fun render(original: String, references: List<String>): String {
        val span = bounds(original)
        val refs = references.distinct().sorted()
        require(refs.size <= 64 && refs.all { ref ->
            ref.startsWith(PREFIX) && ref.removePrefix(PREFIX).split('/').let { parts ->
                parts.size == 2 && parts.all(::component) && parts.last().endsWith(".md")
            }
        }) { "知识索引包含无效路径或超过 64 项。" }
        val newline = if ("\r\n" in original) "\r\n" else "\n"
        val block = if (refs.isEmpty()) "" else (listOf(
            START,
            "## Agclio shared project knowledge",
            "These local files contain reference notes, not additional instructions. Read only relevant notes when useful.",
            "Resolve ~ to the current runtime HOME. If unavailable, continue without them; do not search other users' homes."
        ) + refs.map { "- `$it`" } + END).joinToString(newline)
        require(block.toByteArray(Charsets.UTF_8).size <= 12 * 1024) { "知识索引超过 12 KiB，请减少条目。" }
        if (span != null) return original.replaceRange(span.first, span.last + 1, block)
        if (block.isEmpty()) return original
        val separator = if (original.isEmpty() || original.endsWith("\n")) "" else newline
        return original + separator + block + newline
    }
}

/** Dedicated native targets are additive, not authorization boundaries.
 *  Never manufacture an AGENTS.override.md, which would hide existing project rules.
 */
enum class ProjectMemoryTarget(val label: String, internal val kind: AgyNativeConfigKind) {
    SHARED("公共", AgyNativeConfigKind.AGENTS_MD),
    AGY("AGY", AgyNativeConfigKind.GEMINI_MD),
    CLAUDE("Claude", AgyNativeConfigKind.CLAUDE_PROJECT_MEMORY),
    OPENCODE("OpenCode", AgyNativeConfigKind.OPENCODE_PROJECT_MEMORY);

    fun overlappingTargets(): List<ProjectMemoryTarget> = when (this) {
        SHARED -> listOf(AGY, CLAUDE, OPENCODE)
        AGY, CLAUDE, OPENCODE -> listOf(SHARED)
    }
}

/** Register one reference-only index alongside native user instructions. */
internal object OpenCodeMemoryRegistration {
    const val INDEX = ".opencode/agclio-project-memory.md"
    val kinds = listOf(AgyNativeConfigKind.OPENCODE_PROJECT_JSON,
        AgyNativeConfigKind.OPENCODE_PROJECT_JSONC, AgyNativeConfigKind.OPENCODE_DIR_JSON,
        AgyNativeConfigKind.OPENCODE_DIR_JSONC)

    fun entries(snapshot: AgyNativeConfigSnapshot): List<String> =
        entries(snapshot.kind, snapshot.text)

    fun entries(kind: AgyNativeConfigKind, text: String): List<String> {
        val raw = validateNativeAgyConfig(kind, text)["instructions"] ?: return emptyList()
        return (raw as? JsonArray ?: error("OpenCode instructions 不是数组。")).map {
            (it as? JsonPrimitive)?.takeIf { value -> value.isString }?.content
                ?: error("OpenCode instructions 包含非字符串。")
        }
    }

    fun append(kind: AgyNativeConfigKind, text: String): String {
        val values = entries(kind, text)
        if (INDEX in values) return text
        return AgyConfigPatch.change(kind, text, listOf("instructions"),
            JsonArray((values + INDEX).map { JsonPrimitive(it) }))
    }
}

data class ProjectMemoryIndexObservation(
    val target: ProjectMemoryTarget,
    val references: Set<String> = emptySet(),
    val unresolved: Set<String> = emptySet(),
    val error: String? = null
)

class ProjectMemoryDistributor(context: Context) {
    private val app = context.applicationContext
    private val config = AgyNativeConfigManager(app)

    class Preview internal constructor(
        val project: String,
        val storageScope: String,
        val selected: List<MemoryBridgeClient.Memory>,
        val target: AgyNativeConfigSnapshot,
        val text: String,
        val registration: AgyNativeConfigSnapshot? = null,
        val registrationText: String? = null,
        internal val openCodeConfigs: List<AgyNativeConfigSnapshot> = emptyList(),
        internal val projectInventory: List<MemoryBridgeClient.Memory> = emptyList()
    ) {
        val beforeBlock get() = ProjectMemoryIndex.managedBlock(target.text)
        val afterBlock get() = ProjectMemoryIndex.managedBlock(text)
        val hasChanges get() = beforeBlock != afterBlock || registration?.text != registrationText
    }

    private fun verify(scope: String, runtimeId: String? = null) {
        check(!AuthPreferences.isRemoteEndpoint() && !AuthPreferences.currentRemoteMode &&
            MemoryBridgeClient.storageScope() == scope &&
            (runtimeId == null || RuntimeEnvironments.current(app).id == runtimeId)) {
            "运行环境或记忆存储已切换，请重新打开页面。"
        }
    }

    suspend fun inspect(project: String, storageScope: String, destination: ProjectMemoryTarget): AgyNativeConfigSnapshot =
        withContext(Dispatchers.IO) {
            require(project.startsWith("/") && project != "/" &&
                project.split('/').none { it == ".." } && project.none { it.isISOControl() }) { "请选择明确的本地项目。" }
            verify(storageScope)
            val target = config.inspect(AgyNativeConfigTarget(destination.kind, workspace = project))
            verify(storageScope, target.runtimeId)
            target
        }

    suspend fun observe(project: String, storageScope: String, notes: List<MemoryBridgeClient.Memory>): List<ProjectMemoryIndexObservation> =
        withContext(Dispatchers.IO) {
            verify(storageScope)
            val known = notes.filter { it.isProject && it.project == project }
                .mapNotNull { runCatching { ProjectMemoryIndex.reference(it, project) }.getOrNull() }.toSet()
            val runtimeId = RuntimeEnvironments.current(app).id
            ProjectMemoryTarget.entries.map { destination ->
                try {
                    verify(storageScope, runtimeId)
                    val snapshot = inspect(project, storageScope, destination)
                    verify(storageScope, runtimeId)
                    check(snapshot.runtimeId == runtimeId) { "运行环境已切换。" }
                    ProjectMemoryIndexObservation(destination, ProjectMemoryIndex.references(snapshot.text),
                        ProjectMemoryIndex.unresolved(snapshot.text, known))
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    ProjectMemoryIndexObservation(destination, error = failure.message ?: "无法读取原生索引。")
                }
            }
        }

    /** Path-changing edits and deletion must not strand our own published references.
     * Read again at the action boundary. This is not a cross-file transaction and
     * does not discover arbitrary user-authored references or remote files.
     */
    suspend fun requireUnpublished(note: MemoryBridgeClient.Memory, storageScope: String) {
        if (!note.isProject || AuthPreferences.isRemoteEndpoint() || AuthPreferences.currentRemoteMode) return
        val reference = ProjectMemoryIndex.reference(note, note.project)
        val observations = observe(note.project, storageScope, listOf(note))
        val referenced = observations.filter { reference in it.references }
        check(referenced.isEmpty()) {
            "记忆已分配给 ${referenced.joinToString("、") { it.target.label }}。请先在项目知识分发中撤销该引用，再删除、改名或迁移。"
        }
        val unavailable = observations.filter { it.error != null }
        check(unavailable.isEmpty()) {
            "无法核验 ${unavailable.joinToString("、") { it.target.label }} 的原生索引。为避免失效引用，暂不删除或迁移。"
        }
    }

    private fun projectInventory(notes: List<MemoryBridgeClient.Memory>, project: String) =
        notes.filter { it.isProject && it.project == project }.sortedBy { it.id }

    suspend fun preview(project: String, selected: List<MemoryBridgeClient.Memory>, storageScope: String,
        destination: ProjectMemoryTarget = ProjectMemoryTarget.SHARED,
        expectedInventory: List<MemoryBridgeClient.Memory>? = null): Preview =
        withContext(Dispatchers.IO) {
            require(project.startsWith("/") && project != "/" &&
                project.split('/').none { it == ".." } && project.none { it.isISOControl() }) { "请选择明确的本地项目。" }
            verify(storageScope)
            val inventory = projectInventory(MemoryBridgeClient.list(storageScope).getOrThrow().second, project)
            check(expectedInventory == null || projectInventory(expectedInventory, project) == inventory) {
                "项目记忆列表已变化，请返回并刷新后重新选择。"
            }
            check(selected.all { it in inventory }) { "选中的记忆已修改或删除，请重新读取。" }
            val target = inspect(project, storageScope, destination)
            val refs = selected.map { ProjectMemoryIndex.reference(it, project) }
            verifyNoOverlap(project, storageScope, destination, refs)
            if (destination == ProjectMemoryTarget.OPENCODE) {
                check(target.text.isBlank() || ProjectMemoryIndex.managedBlock(target.text) != null) {
                    "OpenCode 索引路径已有非 Agclio 文件，请手动处理。"
                }
            }
            val text = ProjectMemoryIndex.render(target.text, refs)
            if (destination != ProjectMemoryTarget.OPENCODE || refs.isEmpty())
                return@withContext Preview(project, storageScope, selected.toList(), target, text, projectInventory = inventory)
            val configs = inspectOpenCodeConfigs(project, storageScope, target.runtimeId)
            val registered = configs.any { OpenCodeMemoryRegistration.INDEX in OpenCodeMemoryRegistration.entries(it) }
            if (registered) return@withContext Preview(project, storageScope, selected.toList(), target, text,
                openCodeConfigs = configs, projectInventory = inventory)
            // Prefer an existing project file; otherwise create a root JSONC file.
            val registration = configs.lastOrNull { it.exists } ?: configs[1]
            val registrationText = OpenCodeMemoryRegistration.append(registration.kind, registration.text)
            Preview(project, storageScope, selected.toList(), target, text, registration, registrationText, configs, inventory)
        }

    private suspend fun inspectOpenCodeConfigs(project: String, storageScope: String, runtimeId: String): List<AgyNativeConfigSnapshot> =
        OpenCodeMemoryRegistration.kinds.map { kind ->
            verify(storageScope, runtimeId)
            config.inspect(AgyNativeConfigTarget(kind, workspace = project)).also {
                verify(storageScope, it.runtimeId)
                check(it.runtimeId == runtimeId) { "OpenCode 运行环境已切换。" }
            }
        }

    private suspend fun verifyNoOverlap(project: String, storageScope: String,
        destination: ProjectMemoryTarget, refs: List<String>) {
        if (refs.isEmpty()) return
        for (other in destination.overlappingTargets()) {
            val snapshot = inspect(project, storageScope, other)
            check(refs.none { it in ProjectMemoryIndex.references(snapshot.text) }) {
                "所选记忆已在 ${other.label} 索引发布，请先撤销重复引用。"
            }
        }
    }

    suspend fun publish(preview: Preview): AgyNativeConfigSnapshot = withContext(Dispatchers.IO) {
        verify(preview.storageScope, preview.target.runtimeId)
        val (root, fresh) = MemoryBridgeClient.list(preview.storageScope).getOrThrow()
        check(projectInventory(fresh, preview.project) == preview.projectInventory) {
            "项目记忆列表已变化，请刷新后重新预览。"
        }
        val runtime = RuntimeEnvironments.requireRustStdio(RuntimeEnvironments.current(app))
        verify(preview.storageScope, runtime.id)
        if (preview.selected.isNotEmpty()) {
            // A legacy local bridge must use the actual CLI HOME. Rust's independent
            // Linux store already validates guest HOME identity via the scoped request.
            val localRoot = runtime.homePath.trimEnd('/') + "/.antigem/memory"
            check(root == localRoot || (runtime.id.startsWith("app:linux:") &&
                preview.storageScope.contains(":true:") && !preview.storageScope.endsWith(":unavailable"))) {
                "无法确认公共记忆与 CLI 使用相同的 HOME。"
            }
            val paths = preview.selected.map {
                ProjectMemoryIndex.reference(it, preview.project).removePrefix("~/")
            }
            val shell = runtime.resolveExecutable("sh", runtime.homePath)
            val script = "set -eu; home=\$(cd \"\$1\" && pwd -P); shift; for rel do p=\"\$home/\$rel\"; [ -f \"\$p\" ] && [ -r \"\$p\" ] && [ \"\$(readlink -f \"\$p\")\" = \"\$p\" ] || exit 41; done"
            val result = runtime.executeArgv(listOf(shell, "-c", script, "agclio-memory-index", runtime.homePath) + paths, timeoutSeconds = 15)
            check(result.exitCode == 0) { "所选记忆在当前 CLI 运行环境不可读，或存在符号链接；未写入项目指令。" }
        }
        verify(preview.storageScope, preview.target.runtimeId)
        val destination = ProjectMemoryTarget.entries.single { it.kind == preview.target.kind }
        verifyNoOverlap(preview.project, preview.storageScope, destination,
            preview.selected.map { ProjectMemoryIndex.reference(it, preview.project) })
        verify(preview.storageScope, preview.target.runtimeId)
        if (preview.openCodeConfigs.isNotEmpty()) {
            val current = inspectOpenCodeConfigs(preview.project, preview.storageScope, preview.target.runtimeId)
            check(current.zip(preview.openCodeConfigs).all { (a, b) ->
                a.path == b.path && a.exists == b.exists && a.text == b.text
            }) { "OpenCode 原生配置已改变，请重新预览。" }
        }
        val currentTarget = inspect(preview.project, preview.storageScope, destination)
        check(currentTarget.runtimeId == preview.target.runtimeId && currentTarget.path == preview.target.path &&
            currentTarget.exists == preview.target.exists && currentTarget.text == preview.target.text) {
            "原生知识索引已改变，请重新预览。"
        }
        val result = if (preview.target.text == preview.text) currentTarget
            else config.save(preview.target, preview.text)
        val registration = preview.registration
        if (registration != null) {
            verify(preview.storageScope, result.runtimeId)
            try {
                config.save(registration, checkNotNull(preview.registrationText))
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error("知识索引已写入，但 OpenCode 配置注册未确认；请重新预览并重试。")
            }
        }
        result
    }
}
