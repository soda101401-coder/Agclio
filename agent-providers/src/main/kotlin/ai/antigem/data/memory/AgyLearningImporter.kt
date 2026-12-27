package ai.antigem.data.memory

import android.content.Context
import ai.antigem.data.agent.agy.AgyNativeConfigKind
import ai.antigem.data.agent.agy.AgyNativeConfigManager
import ai.antigem.data.agent.agy.AgyNativeConfigSnapshot
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest

/** Imports user-reviewed excerpts of saved native customizations, never /learn proposals. */
object AgyLearningExcerpt {
    fun eligible(snapshot: AgyNativeConfigSnapshot): Boolean =
        snapshot.exists && (snapshot.kind.skill || snapshot.kind in setOf(AgyNativeConfigKind.RULE,
            AgyNativeConfigKind.CLI_RULE, AgyNativeConfigKind.AGENTS_MD, AgyNativeConfigKind.GEMINI_MD,
            AgyNativeConfigKind.CONFIG_AGENTS_MD, AgyNativeConfigKind.CONFIG_GEMINI_MD)) &&
            (snapshot.target.workspace?.let { it.startsWith("/") && it != "/" &&
                it.split('/').none { part -> part == ".." } && it.none { ch -> ch.isISOControl() } } ?: true)

    fun validate(source: String, excerpt: String): String {
        val text = excerpt.trim()
        require(text.isNotBlank() && text.toByteArray(Charsets.UTF_8).size <= 32 * 1024) { "请选择 32 KiB 以内的非空原文。" }
        val managed = listOfNotNull(ProjectMemoryIndex.managedBlock(source),
            ProjectMemoryIndex.managedBlock(source, global = true), NativeGlobalContextBlock.block(source))
        // Never join text across a managed block or import our own published knowledge.
        val originalParts = managed.fold(listOf(source)) { parts, block -> parts.flatMap { it.split(block) } }
        require(originalParts.any { it.contains(text) } && !text.contains("<!-- agclio:project-memory:") &&
            !text.contains("<!-- agclio:global-memory:") && !text.contains("<!-- agclio:global-context:") &&
            !text.contains("~/.agclio/memory/") && !text.contains("~/.antigem/memory/")) { "只能复制已保存的原文，不导入 Agclio 已分发的知识索引。" }
        return text
    }

    fun origin(snapshot: AgyNativeConfigSnapshot, excerpt: String): NativeMemoryOrigin {
        val kind = when {
            snapshot.kind.skill -> "skill"
            snapshot.kind in setOf(AgyNativeConfigKind.RULE, AgyNativeConfigKind.CLI_RULE) -> "rule"
            else -> "instructions"
        }
        return NativeMemoryOrigin.capture("agy", kind, snapshot.path, snapshot.text, excerpt)
    }

    fun fileName(path: String, text: String): String {
        val hash = MessageDigest.getInstance("SHA-256").digest((path + "\u0000" + text).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        return "agy-learn-" + hash.take(24) + ".md"
    }
}

class AgyLearningImporter(context: Context) {
    private val app = context.applicationContext
    private val config = AgyNativeConfigManager(app)

    suspend fun importExcerpt(snapshot: AgyNativeConfigSnapshot, excerpt: String, storageScope: String): Boolean =
        gate.withLock {
            require(AgyLearningExcerpt.eligible(snapshot)) { "请先打开已保存的原生指令、规则或 Skill。" }
            val project = snapshot.target.workspace?.trimEnd('/')
            fun verify() {
                check(!AuthPreferences.isRemoteEndpoint() && !AuthPreferences.currentRemoteMode &&
                    RuntimeEnvironments.current(app).id == snapshot.runtimeId &&
                    MemoryBridgeClient.storageScope() == storageScope) { "运行环境或记忆存储已切换，请重新读取。" }
            }
            verify()
            val validated = MemoryBridgeClient.validateLearningExcerpt(
                source = snapshot.text,
                excerpt = excerpt,
                path = snapshot.path,
                storageScope = storageScope
            ).getOrNull()
            val text = validated?.text ?: AgyLearningExcerpt.validate(snapshot.text, excerpt)
            val fresh = config.inspect(snapshot.target)
            check(fresh.runtimeId == snapshot.runtimeId && fresh.path == snapshot.path &&
                fresh.exists && fresh.text == snapshot.text) { "原生文件已修改，请重新读取后确认。" }
            verify()
            val existing = MemoryBridgeClient.list(storageScope).getOrThrow().second
            verify()
            val origin = AgyLearningExcerpt.origin(snapshot, text)
            if (origin.alreadyImported(existing, project)) return@withLock false
            val saved = MemoryBridgeClient.save(id = null, file = validated?.fileName ?: AgyLearningExcerpt.fileName(snapshot.path, text),
                scope = if (project == null) "global" else "project", project = project, mode = "passive",
                description = "AGY 原生知识 · ${snapshot.kind.title} · ${snapshot.target.name.orEmpty()}",
                text = text, storageScope = storageScope, origin = origin).getOrThrow()
            check(origin.sameScope(saved, project) && saved.text.trim() == text && !saved.isAlways) { "公共记忆保存结果异常，请刷新核对。" }
            AgentMemory.changed()
            true
        }

    companion object { private val gate = Mutex() }
}
