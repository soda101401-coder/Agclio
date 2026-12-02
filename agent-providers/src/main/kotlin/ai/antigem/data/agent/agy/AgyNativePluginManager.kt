package ai.antigem.data.agent.agy

import android.content.Context
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RuntimeEnvironmentType
import ai.antigem.data.local.AgyNativeFeedbackLease
import ai.antigem.data.local.LocalSkillsService
import ai.antigem.data.local.RustPermissionManager
import java.nio.file.Files
import ai.antigem.data.preferences.AuthPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

data class AgyNativePlugin(
    val name: String,
    val version: String?,
    val enabled: Boolean?,
    val source: String?,
    val components: Map<String, List<String>>
)

data class AgyNativePluginSnapshot(val runtimeId: String, val plugins: List<AgyNativePlugin>)

/** The two marketplaces documented by Google; no arbitrary source injection. */
enum class AgyPluginMarketplace(val source: String) {
    GOOGLE("antigravity-plugins-official"),
    PARTNER("antigravity-plugins-partners")
}

/** Official CLI administration only. No prompt, custom agent or injected MCP. */
class AgyNativePluginManager(context: Context) {
    private val app = context.applicationContext
    private fun runtime() = RuntimeEnvironments.current(app).also {
        check(!AuthPreferences.currentRemoteMode && it.isInstalled && it.supportsStdio) { "本地 AGY CLI 运行环境不可用。" }
    }
    private suspend fun run(args: List<String>, expectedRuntime: String? = null, timeoutSeconds: Long = 120): Pair<String, String> {
        val runtime = runtime()
        check(expectedRuntime == null || expectedRuntime == runtime.id) { "运行环境已变化，请刷新后重试。" }
        val binary = runtime.resolveExecutable("agy", runtime.homePath, emptyMap())
        val result = runtime.executeArgv(listOf(binary) + args,
            timeoutSeconds = timeoutSeconds, workingDir = runtime.homePath)
        check(RuntimeEnvironments.current(app).id == runtime.id && !AuthPreferences.currentRemoteMode) {
            "运行环境已变化，请重新刷新。"
        }
        check(result.exitCode == 0) { "AGY 原生命令失败（退出码 ${result.exitCode}）。请在官方终端检查。" }
        return runtime.id to result.output
    }
    private suspend fun list(expectedRuntime: String? = null): AgyNativePluginSnapshot {
        val (id, output) = run(listOf("plugin", "list", "--json"), expectedRuntime)
        val plugins = RustPermissionManager.parseAgyNativePlugins(app, output).getOrThrow().map { row ->
            AgyNativePlugin(
                name = row.name,
                version = row.version,
                enabled = row.enabled,
                source = row.source,
                components = row.components
            )
        }
        return AgyNativePluginSnapshot(id, plugins)
    }
    suspend fun inspect(): AgyNativePluginSnapshot = withContext(Dispatchers.IO) {
        gate.withLock { list() }
    }
    suspend fun change(snapshot: AgyNativePluginSnapshot, name: String, action: String): AgyNativePluginSnapshot =
        withContext(Dispatchers.IO) {
            gate.withLock {
                require(validName(name) && action in setOf("enable", "disable", "uninstall"))
                val before = list(snapshot.runtimeId)
                val expected = snapshot.plugins.singleOrNull { it.name == name }
                check(expected != null && before.plugins.singleOrNull { it.name == name } == expected) {
                    "插件状态已改变，请刷新后重试。"
                }
                run(listOf("plugin", action, name), snapshot.runtimeId)
                val after = list(snapshot.runtimeId)
                val actual = after.plugins.singleOrNull { it.name == name }
                check(when (action) {
                    "enable" -> actual?.enabled == true
                    "disable" -> actual?.enabled == false
                    else -> actual == null
                }) { "CLI 未确认插件操作结果，请刷新检查。" }
                if (name == AgyNativeFeedbackLease.PLUGIN_NAME &&
                    AgyNativeFeedbackLease.hooksEnabled(app, snapshot.runtimeId)) {
                    if (action != "enable") AgyNativeFeedbackLease.setHooksEnabled(app, snapshot.runtimeId, false)
                }
                // Re-enabling is explicit; require the known hooks-only manifest
                // shape and app ownership recorded on install before capture.
                if (name == AgyNativeFeedbackLease.PLUGIN_NAME && action == "enable" &&
                    ownsFeedbackPlugin(snapshot.runtimeId) && isFeedbackOnly(actual)) {
                    AgyNativeFeedbackLease.setHooksEnabled(app, snapshot.runtimeId, true)
                }
                if (name == AgyNativeFeedbackLease.PLUGIN_NAME && action == "uninstall")
                    app.getSharedPreferences("agy_feedback_install", Context.MODE_PRIVATE).edit()
                        .remove(snapshot.runtimeId).apply()
                after
            }
        }

    private fun ownsFeedbackPlugin(runtimeId: String): Boolean =
        app.getSharedPreferences("agy_feedback_install", Context.MODE_PRIVATE).getBoolean(runtimeId, false)

    private fun isFeedbackOnly(plugin: AgyNativePlugin?): Boolean =
        plugin?.name == AgyNativeFeedbackLease.PLUGIN_NAME && plugin.version == "1.0.0" &&
            plugin.components["hooks"]?.contains(AgyNativeFeedbackLease.PLUGIN_NAME) == true &&
            plugin.components.filterKeys { it != "hooks" }.values.all { it.isEmpty() }

    suspend fun installFeedback(snapshot: AgyNativePluginSnapshot): AgyNativePluginSnapshot =
        withContext(Dispatchers.IO) {
            gate.withLock {
                val runtime = runtime()
                check(runtime.id == snapshot.runtimeId && runtime.identity.type == RuntimeEnvironmentType.TERMUX) {
                    "当前仅支持本机 Termux 的原生反馈。"
                }
                val name = AgyNativeFeedbackLease.PLUGIN_NAME
                check(list(snapshot.runtimeId).plugins.none { it.name == name }) {
                    "同名插件已存在，不覆盖；请先在官方插件列表核对。"
                }
                val dir = Files.createTempDirectory(app.cacheDir.toPath(), "agy-feedback-plugin-").toFile()
                try {
                    AgyNativeFeedbackLease.pluginFiles().forEach { (file, content) ->
                        java.io.File(dir, file).writeText(content)
                    }
                    run(listOf("plugin", "validate", dir.absolutePath), snapshot.runtimeId)
                    run(listOf("plugin", "install", dir.absolutePath), snapshot.runtimeId)
                    val after = list(snapshot.runtimeId)
                    val actual = after.plugins.singleOrNull { it.name == name }
                    check(isFeedbackOnly(actual)) { "未确认只读反馈插件清单，请在官方 /plugin 核对。" }
                    app.getSharedPreferences("agy_feedback_install", Context.MODE_PRIVATE).edit()
                        .putBoolean(snapshot.runtimeId, true).apply()
                    AgyNativeFeedbackLease.setHooksEnabled(app, snapshot.runtimeId, actual?.enabled == true)
                    after
                } finally { dir.deleteRecursively() }
            }
        }

    suspend fun installOfficial(snapshot: AgyNativePluginSnapshot, name: String,
        marketplace: AgyPluginMarketplace = AgyPluginMarketplace.GOOGLE): AgyNativePluginSnapshot =
        withContext(Dispatchers.IO) {
            gate.withLock {
                require(validName(name))
                check(list(snapshot.runtimeId).plugins.none { it.name == name }) { "插件已安装，请刷新。" }
                run(listOf("plugin", "install", "$name@${marketplace.source}"), snapshot.runtimeId)
                val after = list(snapshot.runtimeId)
                check(after.plugins.any { it.name == name }) { "CLI 未确认安装结果，请刷新检查。" }
                after
            }
        }

    /** Google documents direct repository installs. Do not download or synthesize
     * a plugin in the app, and never replay a failed native install through Go. */
    suspend fun installRepository(source: String): String = withContext(Dispatchers.IO) {
        gate.withLock {
            val url = repositoryUrl(source)
            val before = list()
            suspend fun install(input: String): String {
                val (_, output) = run(listOf("plugin", "install", input), before.runtimeId, timeoutSeconds = 180)
                val after = list(before.runtimeId)
                check(after.plugins.isNotEmpty() &&
                    (after.plugins.associateBy { it.name } != before.plugins.associateBy { it.name } ||
                        (url != null && after.plugins.any {
                            it.source?.trimEnd('/')?.removeSuffix(".git")?.equals(url, ignoreCase = true) == true
                        }))) { "CLI 未确认插件安装或更新，请在官方插件列表核对。" }
                return output
            }
            if (url != null) install(url)
            else LocalSkillsService.withAgyPluginStage(app, before.runtimeId, source, ::install)
        }
    }

    companion object {
        /** Only the documented root URL form. Branch/subfolder links must keep
         * their original meaning rather than silently installing the default branch. */
        fun repositoryUrl(source: String): String? {
            val root = source.trim().trimEnd('/').removeSuffix(".git")
                .replace(Regex("^https://(?:www[.])?github[.]com/", RegexOption.IGNORE_CASE), "")
            val parts = root.split('/')
            if (parts.size != 2 || parts.any { it == "." || it == ".." ||
                    !it.matches(Regex("[A-Za-z0-9_.-]{1,100}")) }) return null
            return "https://github.com/" + root
        }

        private val gate = Mutex()
        fun validName(value: String) = value.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}"))
    }
}

internal fun parseNativePlugins(output: String): List<AgyNativePlugin> {
    val array = Json.parseToJsonElement(output.trim()) as? JsonArray ?: error("AGY 未返回官方插件 JSON 列表。")
    fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
    return array.map { raw ->
        val item = raw as? JsonObject ?: error("无效的 AGY 插件记录。")
        val name = item.text("name")?.takeIf { AgyNativePluginManager.validName(it) } ?: error("AGY 插件缺少有效名称。")
        val components = listOf("skills", "agents", "rules", "mcpServers", "hooks").mapNotNull { kind ->
            val values = item[kind] ?: return@mapNotNull null
            val names = (values as? JsonArray ?: error("无效的插件组件列表。")).map {
                (it as? JsonPrimitive)?.takeIf { value -> value.isString }?.content
                    ?: error("无效的插件组件名称。")
            }
            kind to names
        }.toMap()
        AgyNativePlugin(name, item.text("version"), (item["enabled"] as? JsonPrimitive)?.booleanOrNull,
            item.text("source"), components)
    }.also { check(it.map { plugin -> plugin.name }.distinct().size == it.size) { "AGY 返回重复插件名称。" } }
}
