package ai.antigem.data.agent.agy

import android.content.Context
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RuntimeEnvironmentType
import ai.antigem.data.local.AgyNativeFeedbackLease
import ai.antigem.data.local.ComponentTasks
import ai.antigem.core.resources.R
import ai.antigem.data.local.LocalSkillsService
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import ai.antigem.data.preferences.AuthPreferences
import kotlinx.coroutines.CancellationException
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
    val components: Map<String, List<String>>,
    val path: String? = null,
    val disabledByAdmin: Boolean = false,
    val killSwitched: Boolean = false,
    val disabledReason: String? = null
) {
    /** True when blocked by administrator policy or remote kill-switch. */
    val isBlocked: Boolean get() = disabledByAdmin || killSwitched

    /** True only when enabled and not blocked by admin policy or kill-switch. */
    val isEffectivelyEnabled: Boolean get() = enabled == true && !isBlocked

    /** Qualified `<plugin>@<marketplace>` identifier when a valid marketplace source is known. */
    val qualifiedId: String
        get() = source?.takeIf { AgyNativePluginManager.validMarketplaceName(it) }
            ?.let { "$name@$it" }
            ?: name
}

data class AgyNativePluginSnapshot(val runtimeId: String, val plugins: List<AgyNativePlugin>)

/** The two marketplaces documented by Google; no arbitrary source injection. */
enum class AgyPluginMarketplace(val source: String, val catalogUrl: String) {
    GOOGLE(
        "antigravity-plugins-official",
        "https://www.gstatic.com/antigravity/plugins/marketplace.json"
    ),
    PARTNER(
        "antigravity-plugins-partners",
        "https://www.gstatic.com/antigravity/plugins-partners/marketplace.json"
    )
}

data class AgyMarketplacePlugin(
    val name: String,
    val displayName: String,
    val description: String,
    val version: String?,
    val logoUrl: String?,
    val author: String?,
    val category: String?,
    val keywords: List<String>,
    val marketplace: AgyPluginMarketplace
)

/** Official CLI administration only. No prompt, custom agent or injected MCP. */
class AgyNativePluginManager(context: Context) {
    private val app = context.applicationContext
    private fun runtime() = RuntimeEnvironments.current(app).also {
        check(!AuthPreferences.currentRemoteMode && it.isInstalled && it.supportsStdio) { "本地 AGY CLI 运行环境不可用。" }
    }
    private suspend fun run(args: List<String>, expectedRuntime: String? = null, timeoutSeconds: Long = 120,
        sessionRuntime: RuntimeEnvironment? = null): Pair<String, String> {
        val runtime = sessionRuntime ?: runtime()
        check(expectedRuntime == null || expectedRuntime == runtime.id) { "运行环境已变化，请刷新后重试。" }
        fun verify() {
            val current = if (sessionRuntime == null) RuntimeEnvironments.current(app)
                else RuntimeEnvironments.byId(app, runtime.id)
            check(!AuthPreferences.currentRemoteMode && !AuthPreferences.isRemoteEndpoint() &&
                current?.identity == runtime.identity && runtime.isInstalled && runtime.supportsStdio) {
                "运行环境已变化，请重新刷新。"
            }
        }
        verify()
        val binary = RuntimeEnvironments.resolveManagedCli(runtime, "agy")
            ?: runtime.resolveExecutable("agy", runtime.homePath, emptyMap())
        val result = runtime.executeArgv(listOf(binary) + args,
            timeoutSeconds = timeoutSeconds, workingDir = runtime.homePath)
        verify()
        check(result.exitCode == 0) {
            val detail = stripAnsi(result.output).lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .lastOrNull()
                ?.take(180)
            if (detail.isNullOrBlank()) "AGY 原生命令失败（退出码 ${result.exitCode}）。请在官方终端检查。"
            else "AGY 原生命令失败（退出码 ${result.exitCode}）：$detail"
        }
        return runtime.id to result.output
    }
    private suspend fun list(expectedRuntime: String? = null, sessionRuntime: RuntimeEnvironment? = null): AgyNativePluginSnapshot {
        val (id, output) = run(listOf("plugin", "list", "--json"), expectedRuntime,
            timeoutSeconds = if (sessionRuntime == null) 120 else 30, sessionRuntime = sessionRuntime)
        return AgyNativePluginSnapshot(id, parseNativePlugins(output))
    }
    suspend fun inspect(): AgyNativePluginSnapshot = withContext(Dispatchers.IO) {
        gate.withLock { list() }
    }

    /** Read-only lookup for a specifically bound prompt in an existing ACP session. */
    suspend fun inspectForSession(runtime: RuntimeEnvironment): AgyNativePluginSnapshot = withContext(Dispatchers.IO) {
        gate.withLock { list(runtime.id, runtime) }
    }

    /** Human-readable native list includes MCP servers supplied by plugins. No guessed JSON schema. */
    suspend fun inspectMcp(expectedRuntime: String): String = withContext(Dispatchers.IO) {
        gate.withLock { run(listOf("mcp", "list"), expectedRuntime, timeoutSeconds = 30).second }
    }

    suspend fun setMcpEnabled(expectedRuntime: String, name: String, enabled: Boolean): String =
        withContext(Dispatchers.IO) {
            gate.withLock {
                require(validName(name)) { "请输入原生列表返回的 MCP 名称。" }
                run(listOf("mcp", if (enabled) "enable" else "disable", name), expectedRuntime)
                run(listOf("mcp", "list"), expectedRuntime, timeoutSeconds = 30).second
            }
        }

    /**
     * Enables, disables, or uninstalls a plugin. Accepts either a bare `<plugin>` name or a
     * marketplace-qualified `<plugin>@<marketplace>` identifier.
     */
    suspend fun change(snapshot: AgyNativePluginSnapshot, name: String, action: String): AgyNativePluginSnapshot =
        withContext(Dispatchers.IO) {
            gate.withLock {
                require(validQualifiedIdentifier(name) && action in setOf("enable", "disable", "uninstall"))
                val (baseName, marketplace) = parseQualifiedIdentifier(name)
                    ?: error("无效的插件标识符。")
                val matching = snapshot.plugins.filter { plugin ->
                    plugin.name == baseName && (marketplace == null || plugin.source == marketplace)
                }
                if (marketplace == null && matching.size > 1) {
                    error("存在多个同名插件（${matching.joinToString("、") { it.qualifiedId }}），请使用 <plugin>@<marketplace> 指定目标。")
                }
                val targetPlugin = matching.singleOrNull()
                if (action == "enable" && targetPlugin?.isBlocked == true) {
                    val reason = targetPlugin.disabledReason?.takeIf { it.isNotBlank() }?.let { "：$it" }.orEmpty()
                    val kindLabel = if (targetPlugin.killSwitched) "触发安全停用开关" else "已被管理员停用"
                    error("“${targetPlugin.qualifiedId}”$kindLabel，无法启用$reason。")
                }
                val cliTarget = when {
                    marketplace != null -> "$baseName@$marketplace"
                    targetPlugin != null && targetPlugin.source != null && validMarketplaceName(targetPlugin.source) ->
                        targetPlugin.qualifiedId
                    else -> baseName
                }
                run(listOf("plugin", action, cliTarget), snapshot.runtimeId)
                val after = list(snapshot.runtimeId)
                val actual = after.plugins.singleOrNull { plugin ->
                    plugin.name == baseName && (marketplace == null || plugin.source == marketplace)
                }
                if (baseName == AgyNativeFeedbackLease.PLUGIN_NAME &&
                    AgyNativeFeedbackLease.hooksEnabled(app, snapshot.runtimeId)) {
                    if (action != "enable") AgyNativeFeedbackLease.setHooksEnabled(app, snapshot.runtimeId, false)
                }
                check(agyNativePluginChangeConfirmed(after.plugins, cliTarget, action)) {
                    "AGY 未确认插件操作结果（$cliTarget）。请先核对官方插件列表，不要直接重试。"
                }
                // Re-enabling is explicit; require the known hooks-only manifest
                // shape and app ownership recorded on install before capture.
                if (baseName == AgyNativeFeedbackLease.PLUGIN_NAME && action == "enable" &&
                    ownsFeedbackPlugin(snapshot.runtimeId) && isFeedbackOnly(actual)) {
                    AgyNativeFeedbackLease.setHooksEnabled(app, snapshot.runtimeId, true)
                }
                if (baseName == AgyNativeFeedbackLease.PLUGIN_NAME && action == "uninstall")
                    app.getSharedPreferences("agy_feedback_install", Context.MODE_PRIVATE).edit()
                        .remove(snapshot.runtimeId).apply()
                after
            }
        }

    private fun ownsFeedbackPlugin(runtimeId: String): Boolean =
        app.getSharedPreferences("agy_feedback_install", Context.MODE_PRIVATE).getBoolean(runtimeId, false)

    private fun isFeedbackOnly(plugin: AgyNativePlugin?): Boolean =
        plugin?.name == AgyNativeFeedbackLease.PLUGIN_NAME && plugin.version == "1.0.0" &&
            !plugin.isBlocked &&
            plugin.components["hooks"]?.contains(AgyNativeFeedbackLease.PLUGIN_NAME) == true &&
            plugin.components.filterKeys { it != "hooks" }.values.all { it.isEmpty() }

    suspend fun installFeedback(snapshot: AgyNativePluginSnapshot): AgyNativePluginSnapshot =
        withOwnedInstall(snapshot.runtimeId) {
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
                    AgyNativeFeedbackLease.setHooksEnabled(app, snapshot.runtimeId, actual?.isEffectivelyEnabled == true)
                    after
                } finally { dir.deleteRecursively() }
            }
        }

    fun cachedMarketplaceCatalog(marketplace: AgyPluginMarketplace): List<AgyMarketplacePlugin>? {
        catalogCache[marketplace]?.let { return it }
        val file = File(app.cacheDir, "agy_marketplace_${marketplace.source}.json")
        if (!file.isFile || file.length() <= 0L || file.length() > 4 * 1024 * 1024) return null
        val parsed = runCatching { parseMarketplaceCatalog(file.readText(), marketplace) }.getOrNull() ?: return null
        if (parsed.isNotEmpty()) catalogCache[marketplace] = parsed
        return parsed.takeIf { it.isNotEmpty() }
    }

    suspend fun fetchMarketplaceCatalog(
        marketplace: AgyPluginMarketplace,
        forceRefresh: Boolean = false,
    ): List<AgyMarketplacePlugin> = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            val cached = catalogCache[marketplace]
            val fetchedAt = catalogFetchedAtMs[marketplace] ?: 0L
            if (cached != null && fetchedAt > 0L && now - fetchedAt < MARKETPLACE_TTL_MS) {
                return@withContext cached
            }
        }
        val req = okhttp3.Request.Builder()
            .url(marketplace.catalogUrl)
            .header("User-Agent", "Agclio-Android")
            .header("Accept", "application/json")
            .build()
        val body = runCatching {
            ai.antigem.data.local.GitHubNetworkHelper.apiClient.newCall(req).execute().use { resp ->
                check(resp.isSuccessful) { "HTTP ${resp.code}" }
                resp.body?.string() ?: error("返回内容为空")
            }
        }.getOrElse { err ->
            cachedMarketplaceCatalog(marketplace)?.let { return@withContext it }
            error("拉取官方插件目录失败（${err.message ?: err.javaClass.simpleName}）。")
        }
        val parsed = parseMarketplaceCatalog(body, marketplace)
        catalogCache[marketplace] = parsed
        catalogFetchedAtMs[marketplace] = System.currentTimeMillis()
        runCatching {
            val dir = app.cacheDir
            if (dir.isDirectory || dir.mkdirs()) {
                val target = File(dir, "agy_marketplace_${marketplace.source}.json")
                val tmp = File(dir, "agy_marketplace_${marketplace.source}.json.tmp")
                tmp.writeText(body)
                if (!tmp.renameTo(target)) {
                    target.writeText(body)
                    tmp.delete()
                }
            }
        }
        parsed
    }

    /** Returns a normalized-key -> official logo URL map across Google & Partner marketplaces. */
    suspend fun loadOfficialLogoMap(): Map<String, String> = withContext(Dispatchers.IO) {
        val all = AgyPluginMarketplace.entries.flatMap { market ->
            runCatching { fetchMarketplaceCatalog(market, forceRefresh = false) }
                .getOrElse { cachedMarketplaceCatalog(market).orEmpty() }
        }
        buildMap {
            for (plugin in all) {
                val logo = plugin.logoUrl?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                fun putKey(raw: String) {
                    val norm = normalizeCatalogKey(raw)
                    if (norm.isNotEmpty()) putIfAbsent(norm, logo)
                }
                putKey(plugin.name)
                putKey(plugin.displayName)
                putKey(plugin.name.removeSuffix("-plugin").removeSuffix("-mcp").removeSuffix("-skills").removeSuffix("-antigravity"))
            }
        }
    }

    suspend fun installOfficial(snapshot: AgyNativePluginSnapshot, name: String,
        marketplace: AgyPluginMarketplace = AgyPluginMarketplace.GOOGLE): AgyNativePluginSnapshot =
        installOfficial(snapshot.runtimeId, name, marketplace)

    suspend fun installOfficial(runtimeId: String, name: String,
        marketplace: AgyPluginMarketplace = AgyPluginMarketplace.GOOGLE): AgyNativePluginSnapshot =
        withOwnedInstall(runtimeId) {
            gate.withLock {
                val parsed = parseQualifiedIdentifier(name)
                require(parsed != null) { "无效的官方插件名称。" }
                val (pluginName, explicitMarketplace) = parsed
                val targetSource = if (explicitMarketplace != null) {
                    require(AgyPluginMarketplace.entries.any { it.source == explicitMarketplace }) {
                        "仅支持官方插件市场标识符。"
                    }
                    explicitMarketplace
                } else {
                    marketplace.source
                }
                val target = "$pluginName@$targetSource"
                run(listOf("plugin", "install", target), runtimeId)
                val unconfirmed = "AGY 安装结果未确认（$target）。请先核对官方插件列表，不要直接重试。"
                val after = try {
                    list(runtimeId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    throw IllegalStateException(unconfirmed, failure)
                }
                check(after.plugins.any { it.qualifiedId == target }) { unconfirmed }
                after
            }
        }

    /** Google documents direct repository installs. Do not download or synthesize
     * a plugin in the app, and never replay a failed native install through Go. */
    suspend fun installRepository(source: String): String {
        val runtimeId = runtime().id
        return withOwnedInstall(runtimeId) {
            gate.withLock {
                val url = repositoryUrl(source)
                suspend fun install(input: String): String =
                    run(listOf("plugin", "install", input), runtimeId, timeoutSeconds = 180).second
                if (url != null) install(url)
                else LocalSkillsService.withAgyPluginStage(app, runtimeId, source, ::install)
            }
        }
    }

    private suspend fun <T> withOwnedInstall(runtimeId: String, operation: suspend () -> T): T {
        val target = runtime()
        check(target.id == runtimeId) { "运行环境已变化，请刷新后重试。" }
        return ComponentTasks.awaitOwned("agy:plugin-install:$runtimeId", app.getString(R.string.shared_tools_working)) {
            check(runtime().identity == target.identity) { "运行环境已变化，请刷新后重试。" }
            operation()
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
        private const val MARKETPLACE_TTL_MS = 15 * 60 * 1000L
        private val catalogCache = ConcurrentHashMap<AgyPluginMarketplace, List<AgyMarketplacePlugin>>()
        private val catalogFetchedAtMs = ConcurrentHashMap<AgyPluginMarketplace, Long>()
        private val NAME_REGEX = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}")

        fun validName(value: String) = value.matches(NAME_REGEX)

        fun validMarketplaceName(value: String) = value.matches(NAME_REGEX)

        /** Parses `<plugin>` or `<plugin>@<marketplace>` into `(pluginName, marketplaceOrNull)`. */
        fun parseQualifiedIdentifier(value: String): Pair<String, String?>? {
            val trimmed = value.trim()
            val at = trimmed.indexOf('@')
            if (at < 0) return if (validName(trimmed)) trimmed to null else null
            if (trimmed.indexOf('@', at + 1) >= 0) return null
            val pluginName = trimmed.substring(0, at)
            val marketplace = trimmed.substring(at + 1)
            return if (validName(pluginName) && validMarketplaceName(marketplace)) {
                pluginName to marketplace
            } else null
        }

        fun validQualifiedIdentifier(value: String): Boolean = parseQualifiedIdentifier(value) != null

        fun normalizeCatalogKey(value: String): String =
            value.lowercase().replace(Regex("[^a-z0-9]+"), "")
    }
}

internal fun agyNativePluginChangeConfirmed(plugins: List<AgyNativePlugin>, target: String, action: String): Boolean {
    val (name, source) = AgyNativePluginManager.parseQualifiedIdentifier(target) ?: return false
    val sameName = plugins.filter { it.name == name }
    val exact = sameName.singleOrNull { source == null || it.source == source }
    return when (action) {
        "enable" -> exact?.isEffectivelyEnabled == true
        "disable" -> exact?.enabled == false && !exact.isBlocked
        "uninstall" -> sameName.none { source == null || it.source == source || it.qualifiedId == name }
        else -> false
    }
}

private val ANSI_ESCAPE_REGEX = Regex("\u001B\\[[0-?]*[ -/]*[@-~]")

private fun stripAnsi(text: String): String = ANSI_ESCAPE_REGEX.replace(text, "")

private fun extractJsonArrayElement(output: String): JsonArray? {
    val cleaned = stripAnsi(output).removePrefix("\uFEFF").trim()
    if (cleaned.isEmpty()) return null
    runCatching { Json.parseToJsonElement(cleaned) as? JsonArray }.getOrNull()?.let { return it }
    val end = cleaned.lastIndexOf(']')
    if (end < 0) return null
    var start = cleaned.indexOf('[')
    while (start in 0 until end) {
        val candidate = cleaned.substring(start, end + 1)
        val parsed = runCatching { Json.parseToJsonElement(candidate) as? JsonArray }.getOrNull()
        if (parsed != null) return parsed
        start = cleaned.indexOf('[', start + 1)
    }
    return null
}

internal fun parseNativePlugins(output: String): List<AgyNativePlugin> {
    val array = extractJsonArrayElement(output) ?: error("AGY 未返回官方插件 JSON 列表。")
    fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
    fun JsonObject.flag(vararg keys: String): Boolean = keys.any { key ->
        (get(key) as? JsonPrimitive)?.booleanOrNull == true
    }
    val parsed = array.map { raw ->
        val item = raw as? JsonObject ?: error("无效的 AGY 插件记录。")
        val rawName = item.text("name") ?: error("AGY 插件缺少有效名称。")
        val qualified = AgyNativePluginManager.parseQualifiedIdentifier(rawName)
            ?: error("AGY 插件缺少有效名称。")
        val name = qualified.first
        val source = item.text("source") ?: item.text("marketplace") ?: qualified.second
        val components = listOf("skills", "agents", "rules", "mcpServers", "hooks").mapNotNull { kind ->
            val values = item[kind] ?: return@mapNotNull null
            val names = (values as? JsonArray ?: error("无效的插件组件列表。")).map {
                (it as? JsonPrimitive)?.takeIf { value -> value.isString }?.content
                    ?: error("无效的插件组件名称。")
            }
            kind to names
        }.toMap()
        val statusText = item.text("status")?.lowercase()
        val disabledByAdmin = item.flag("disabledByAdmin", "disabled_by_admin", "adminBlocked", "admin_blocked", "forceDisabled", "force_disabled") ||
            statusText in setOf("disabled_by_admin", "admin_blocked", "blocked_by_admin")
        val killSwitched = item.flag("killSwitched", "kill_switched", "killSwitch", "kill_switch") ||
            statusText in setOf("kill_switched", "killswitched", "kill_switch")
        val disabledReason = item.text("disabledReason")
            ?: item.text("disabled_reason")
            ?: item.text("blockReason")
            ?: item.text("block_reason")
        val enabledRaw = (item["enabled"] as? JsonPrimitive)?.booleanOrNull
        val effectiveEnabled = if (disabledByAdmin || killSwitched) false else enabledRaw
        AgyNativePlugin(
            name = name,
            version = item.text("version"),
            enabled = effectiveEnabled,
            source = source,
            components = components,
            path = item.text("path"),
            disabledByAdmin = disabledByAdmin,
            killSwitched = killSwitched,
            disabledReason = disabledReason
        )
    }
    // CLI 1.6.0 parity: a kill-switched or admin-blocked copy must never shadow an allowed
    // copy with the same name, while distinct marketplaces (`<plugin>@<marketplace>`) coexist.
    val resolved = LinkedHashMap<Pair<String, String?>, AgyNativePlugin>()
    for (plugin in parsed) {
        val key = plugin.name to plugin.source
        val existing = resolved[key]
        if (existing == null) {
            resolved[key] = plugin
        } else if (existing.isBlocked && !plugin.isBlocked) {
            resolved[key] = plugin
        } else if (!existing.isBlocked && plugin.isBlocked) {
            // Keep the allowed copy; ignore the blocked shadow.
        } else {
            error("AGY 返回重复插件名称。")
        }
    }
    // If multiple entries share the same bare name across sources and one is blocked while
    // another is allowed, keep allowed entries prioritized without letting blocked copies shadow them.
    val allowedNames = resolved.values.filter { !it.isBlocked }.map { it.name }.toSet()
    return resolved.values.filter { plugin ->
        !plugin.isBlocked || plugin.name !in allowedNames || plugin.source != null
    }
}

internal fun parseMarketplaceCatalog(raw: String, marketplace: AgyPluginMarketplace): List<AgyMarketplacePlugin> {
    val root = Json.parseToJsonElement(raw.removePrefix("\uFEFF").trim()) as? JsonObject ?: error("官方插件目录 JSON 格式无效。")
    val array = root["plugins"] as? JsonArray ?: error("官方插件目录缺少 plugins 字段。")
    fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
    val seen = LinkedHashSet<String>()
    return array.mapNotNull { entry ->
        val obj = entry as? JsonObject ?: return@mapNotNull null
        val name = obj.text("name")?.takeIf { AgyNativePluginManager.validName(it) } ?: return@mapNotNull null
        if (!seen.add(name)) return@mapNotNull null
        val author = when (val a = obj["author"]) {
            is JsonObject -> a.text("name")
            is JsonPrimitive -> a.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
            else -> null
        }
        val keywords = (obj["keywords"] as? JsonArray).orEmpty().mapNotNull {
            (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.trim()?.takeIf { s -> s.isNotEmpty() }
        }
        AgyMarketplacePlugin(
            name = name,
            displayName = obj.text("displayName") ?: name,
            description = obj.text("description").orEmpty(),
            version = obj.text("version"),
            logoUrl = obj.text("logo"),
            author = author,
            category = when (val c = obj["category"]) {
                is JsonPrimitive -> c.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
                is JsonArray -> c.mapNotNull {
                    (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.trim()?.takeIf { s -> s.isNotEmpty() }
                }.takeIf { it.isNotEmpty() }?.joinToString(" · ")
                else -> null
            },
            keywords = keywords,
            marketplace = marketplace
        )
    }
}
