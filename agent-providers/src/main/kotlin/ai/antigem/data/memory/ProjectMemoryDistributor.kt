package ai.antigem.data.memory

import android.content.Context
import ai.antigem.data.agent.agy.AgyNativeConfigKind
import ai.antigem.data.agent.agy.AgyNativeConfigManager
import ai.antigem.data.agent.agy.AgyNativeConfigSnapshot
import ai.antigem.data.agent.agy.AgyNativeConfigTarget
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

/** Shared instructions and AGY-specific instructions are separate native targets.
 *  AGY loads both; a dedicated target is additive, not an authorization boundary.
 */
enum class ProjectMemoryTarget(val label: String, internal val kind: AgyNativeConfigKind) {
    SHARED("公共 · AGENTS.md", AgyNativeConfigKind.AGENTS_MD),
    AGY("AGY · GEMINI.md", AgyNativeConfigKind.GEMINI_MD)
}

class ProjectMemoryDistributor(context: Context) {
    private val app = context.applicationContext
    private val config = AgyNativeConfigManager(app)

    class Preview internal constructor(
        val project: String,
        val storageScope: String,
        val selected: List<MemoryBridgeClient.Memory>,
        val target: AgyNativeConfigSnapshot,
        val text: String
    ) {
        val beforeBlock get() = ProjectMemoryIndex.managedBlock(target.text)
        val afterBlock get() = ProjectMemoryIndex.managedBlock(text)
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

    suspend fun preview(project: String, selected: List<MemoryBridgeClient.Memory>, storageScope: String,
        destination: ProjectMemoryTarget = ProjectMemoryTarget.SHARED): Preview =
        withContext(Dispatchers.IO) {
            require(project.startsWith("/") && project != "/" &&
                project.split('/').none { it == ".." } && project.none { it.isISOControl() }) { "请选择明确的本地项目。" }
            verify(storageScope)
            val target = inspect(project, storageScope, destination)
            val refs = selected.map { ProjectMemoryIndex.reference(it, project) }
            if (destination == ProjectMemoryTarget.AGY && refs.isNotEmpty()) {
                val shared = inspect(project, storageScope, ProjectMemoryTarget.SHARED)
                check(refs.none { it in ProjectMemoryIndex.references(shared.text) }) {
                    "所选记忆已在公共 AGENTS.md 中发布，AGY 会同时读取两份指令，请勿重复分配。"
                }
            }
            val text = ProjectMemoryIndex.render(target.text, refs)
            Preview(project, storageScope, selected.toList(), target, text)
        }

    suspend fun publish(preview: Preview): AgyNativeConfigSnapshot = withContext(Dispatchers.IO) {
        verify(preview.storageScope, preview.target.runtimeId)
        val (root, fresh) = MemoryBridgeClient.list(preview.storageScope).getOrThrow()
        check(preview.selected.all { old -> fresh.any { it == old } }) {
            "选中的记忆已修改或删除，请重新预览。"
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
        if (preview.target.kind == AgyNativeConfigKind.GEMINI_MD && preview.selected.isNotEmpty()) {
            val shared = inspect(preview.project, preview.storageScope, ProjectMemoryTarget.SHARED)
            check(preview.selected.none { ProjectMemoryIndex.reference(it, preview.project) in ProjectMemoryIndex.references(shared.text) }) {
                "公共索引已改变，请重新预览，避免重复分配。"
            }
        } else if (preview.target.kind == AgyNativeConfigKind.AGENTS_MD && preview.selected.isNotEmpty()) {
            val agy = inspect(preview.project, preview.storageScope, ProjectMemoryTarget.AGY)
            check(preview.selected.none { ProjectMemoryIndex.reference(it, preview.project) in ProjectMemoryIndex.references(agy.text) }) {
                "所选记忆已在 AGY 专属索引中发布，请先撤销该引用。"
            }
        }
        verify(preview.storageScope, preview.target.runtimeId)
        config.save(preview.target, preview.text)
    }
}
