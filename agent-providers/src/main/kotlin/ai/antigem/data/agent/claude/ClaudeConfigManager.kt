package ai.antigem.data.agent.claude

import ai.antigem.data.agent.extensions.marketplace.PlazaPicks
import ai.antigem.data.agent.AgentCliJobObserver
import ai.antigem.data.local.ComponentTasks
import ai.antigem.data.preferences.AuthPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Claude Code configuration through the bridge: `~/.claude/settings.json` (defaults, permission rules, everything
 * else), CLAUDE.md memory, MCP servers, plugins & marketplaces, and CLI install/update.
 */
class ClaudeConfigManager(
    private val scope: CoroutineScope,
    private val client: ClaudeBridgeClient
) {
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    // ---------------------------------------------------------------- settings.json

    private val _settings = MutableStateFlow<JsonObject?>(null)
    val settings: StateFlow<JsonObject?> = _settings.asStateFlow()
    private val _chatDefaults = MutableStateFlow<ClaudeChatDefaults?>(null)
    val chatDefaults: StateFlow<ClaudeChatDefaults?> = _chatDefaults.asStateFlow()
    private var settingsOrigin: String? = null
    private var settingsRevision: String? = null
    private val settingsGate = kotlinx.coroutines.sync.Mutex()

    private val _settingsPath = MutableStateFlow("")
    val settingsPath: StateFlow<String> = _settingsPath.asStateFlow()

    private val _settingsError = MutableStateFlow<String?>(null)
    val settingsError: StateFlow<String?> = _settingsError.asStateFlow()

    /** Called after settings change so the chat picks up new defaults. */
    var onSettingsChanged: () -> Unit = {}

    private val _sandbox = MutableStateFlow<ClaudeSandboxInfo?>(null)
    /** Whether Claude Code's command sandbox can run on this device (checked by the bridge) and is turned on. */
    val sandbox: StateFlow<ClaudeSandboxInfo?> = _sandbox.asStateFlow()

    fun loadSandbox() {
        scope.launch {
            client.sandbox()
                .onSuccess { _sandbox.value = it }
                .onFailure { _sandbox.value = ClaudeSandboxInfo(reason = "无法检查：${it.message}") }
        }
    }

    /** Change only the explicit setting. Never turn on automatic approvals as a side effect. */
    fun setSandboxEnabled(enabled: Boolean) {
        val settings = _settings.value ?: return
        if (enabled && _sandbox.value?.available != true) return
        val cur = (settings["sandbox"] as? JsonObject).orEmpty()
        val next = JsonObject(settings + ("sandbox" to JsonObject(cur + ("enabled" to JsonPrimitive(enabled)))))
        saveSettings(next, onSaved = { loadSandbox() })
    }

    private fun clearSettings(error: String? = null) {
        settingsOrigin = null
        settingsRevision = null
        _settings.value = null
        _chatDefaults.value = null
        _settingsPath.value = ""
        _settingsError.value = error
    }

    private fun publishSettings(origin: String, response: ClaudeSettingsResponse): Boolean {
        // The editable revision travels with this exact native read/write receipt.
        if (!response.success || response.revision.isNullOrBlank() || origin != client.settingsScope()) return false
        settingsOrigin = origin
        settingsRevision = response.revision
        _settingsPath.value = response.path
        _settings.value = response.settings
        _chatDefaults.value = response.chat_defaults
        _settingsError.value = null
        return true
    }

    fun loadSettings() {
        val origin = client.settingsScope()
        val runtimeId = client.settingsRuntimeId()
        if (settingsOrigin != origin) clearSettings()
        scope.launch { settingsGate.withLock {
            if (origin != client.settingsScope()) return@withLock
            client.settings(runtimeId)
                .onSuccess { response ->
                    if (origin != client.settingsScope()) return@onSuccess
                    if (!publishSettings(origin, response)) {
                        val error = response.error ?: "Claude 配置版本未确认。"
                        if (settingsOrigin == origin) _settingsError.value = error else clearSettings(error)
                    }
                }
                .onFailure {
                    if (origin == client.settingsScope()) {
                        if (settingsOrigin == origin) _settingsError.value = it.message else clearSettings(it.message)
                    }
                }
        } }
    }

    fun saveSettings(newSettings: JsonObject, feedback: String = "已保存", onSaved: (() -> Unit)? = null) {
        val origin = client.settingsScope()
        val runtimeId = client.settingsRuntimeId()
        val revision = settingsRevision
        if (settingsOrigin != origin || revision.isNullOrBlank()) {
            loadSettings()
            _messages.tryEmit("请先读取当前环境的 Claude 配置。")
            return
        }
        scope.launch { settingsGate.withLock {
            if (origin != client.settingsScope() || settingsOrigin != origin) return@withLock
            if (settingsRevision != revision) {
                _messages.tryEmit("Claude 配置已变化，请重新编辑。")
                return@withLock
            }
            client.saveSettings(newSettings, revision, runtimeId)
                .onSuccess { response ->
                    if (origin != client.settingsScope()) return@onSuccess
                    if (publishSettings(origin, response)) {
                        _messages.tryEmit(feedback)
                        onSettingsChanged()
                        onSaved?.invoke()
                    } else _messages.tryEmit("保存失败：${response.error.orEmpty()}")
                }
                .onFailure {
                    if (origin == client.settingsScope()) {
                        _messages.tryEmit("保存失败：${it.message}")
                        loadSettings()
                    }
                }
        } }
    }

    fun currentChatDefaults(): ClaudeChatDefaults? =
        _chatDefaults.value?.takeIf { settingsOrigin == client.settingsScope() }

    fun saveChatDefault(expected: ClaudeChatDefaults, change: JsonObject) {
        val origin = client.settingsScope()
        val runtime = client.settingsRuntimeId()
        val revision = settingsRevision
        if (settingsOrigin != origin || _chatDefaults.value !== expected || revision.isNullOrBlank()) return
        scope.launch { settingsGate.withLock {
            if (origin != client.settingsScope() || _chatDefaults.value !== expected || settingsRevision != revision) return@withLock
            client.saveChatDefault(change, revision, runtime).onSuccess { response ->
                if (origin != client.settingsScope()) return@onSuccess
                if (response.chat_defaults != null && publishSettings(origin, response)) {
                    _messages.tryEmit("已保存")
                    onSettingsChanged()
                } else _messages.tryEmit("保存失败：${response.error.orEmpty()}")
            }.onFailure {
                if (origin == client.settingsScope()) {
                    _messages.tryEmit("保存失败：${it.message}")
                    loadSettings()
                }
            }
        } }
    }

    /** Sets (or removes, when [value] is null) a top-level key. */
    fun setValue(key: String, value: JsonElement?) {
        val cur = _settings.value ?: return
        val next = if (value == null) JsonObject(cur - key) else JsonObject(cur + (key to value))
        saveSettings(next)
    }

    /** Official system ripgrep override. Never infer compatibility from its presence
     * or modify another env entry. Reject stale/malformed settings snapshots. */
    fun setSystemRipgrep(expected: JsonObject, enabled: Boolean) {
        if (_settings.value != expected) return
        val next = ClaudeToolSettings.systemRipgrep(expected, enabled) ?: return
        if (next != expected) saveSettings(next)
    }

    fun stringValue(key: String): String? = (_settings.value?.get(key) as? JsonPrimitive)?.contentOrNull

    /** permissions.allow / deny / ask */
    fun rules(behavior: String): List<String> =
        ((_settings.value?.get("permissions") as? JsonObject)?.get(behavior) as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }

    fun addRule(behavior: String, rule: String) {
        val clean = rule.trim()
        if (clean.isEmpty()) return
        updatePermissions { perms ->
            val updated = perms.toMutableMap()
            for (b in listOf("allow", "deny", "ask")) {
                val list = (perms[b] as? JsonArray).orEmpty().filter { (it as? JsonPrimitive)?.contentOrNull != clean }
                updated[b] = JsonArray(if (b == behavior) list + JsonPrimitive(clean) else list)
            }
            updated
        }
    }

    fun removeRule(behavior: String, rule: String) = updatePermissions { perms ->
        val updated = perms.toMutableMap()
        updated[behavior] = JsonArray((perms[behavior] as? JsonArray).orEmpty().filter { (it as? JsonPrimitive)?.contentOrNull != rule })
        updated
    }

    /** permissions.defaultMode */
    fun defaultMode(): String? = ((_settings.value?.get("permissions") as? JsonObject)?.get("defaultMode") as? JsonPrimitive)?.contentOrNull

    fun setDefaultMode(mode: String?) = updatePermissions { perms ->
        val updated = perms.toMutableMap()
        if (mode == null) updated.remove("defaultMode") else updated["defaultMode"] = JsonPrimitive(mode)
        updated
    }

    private fun updatePermissions(change: (Map<String, JsonElement>) -> Map<String, JsonElement>) {
        val cur = _settings.value ?: return
        val perms = (cur["permissions"] as? JsonObject).orEmpty()
        val next = JsonObject(cur + ("permissions" to JsonObject(change(perms))))
        saveSettings(next)
    }

    // ---------------------------------------------------------------- memory (CLAUDE.md)

    private val _memory = MutableStateFlow<ClaudeMemoryResponse?>(null)
    val memory: StateFlow<ClaudeMemoryResponse?> = _memory.asStateFlow()

    private data class MemoryTarget(val origin: String, val scope: String, val cwd: String?)
    private val _memoryError = MutableStateFlow<String?>(null)
    val memoryError: StateFlow<String?> = _memoryError.asStateFlow()

    private var memoryTarget: MemoryTarget? = null
    private var memoryRead = 0L

    fun loadMemory(scopeName: String, cwd: String?) {
        val target = MemoryTarget(client.settingsScope(), scopeName, cwd)
        val runtimeId = client.settingsRuntimeId()
        val revision = ++memoryRead
        memoryTarget = target
        _memory.value = null
        _memoryError.value = null
        scope.launch {
            if (target.origin != client.settingsScope()) return@launch
            client.memory(scopeName, cwd, runtimeId)
                .onSuccess {
                    if (revision == memoryRead && target.origin == client.settingsScope()) {
                        _memory.value = it
                        _memoryError.value = null
                    }
                }
                .onFailure {
                    if (revision == memoryRead && target.origin == client.settingsScope()) {
                        _memoryError.value = "无法读取 CLAUDE.md：${it.message}"
                    }
                }
        }
    }

    fun saveMemory(scopeName: String, cwd: String?, content: String) {
        val target = MemoryTarget(client.settingsScope(), scopeName, cwd)
        val runtimeId = client.settingsRuntimeId()
        if (memoryTarget != target || _memory.value == null) {
            _messages.tryEmit("请先读取当前作用域的 CLAUDE.md。")
            return
        }
        val revision = memoryRead
        scope.launch {
            if (target.origin != client.settingsScope() || memoryTarget != target || revision != memoryRead) return@launch
            client.saveMemory(scopeName, cwd, content, runtimeId)
                .onSuccess {
                    if (it.success) {
                        _messages.tryEmit("CLAUDE.md 已保存")
                        if (revision == memoryRead && target.origin == client.settingsScope())
                            _memory.value = _memory.value?.copy(content = content, exists = true)
                    } else _messages.tryEmit("保存失败：${it.error}")
                }
                .onFailure { _messages.tryEmit("保存失败：${it.message}") }
        }
    }

    private val _autoMemory = MutableStateFlow<ClaudeAutoMemoryResponse?>(null)
    /** Notes Claude saved by itself for the project (null while loading). */
    val autoMemory: StateFlow<ClaudeAutoMemoryResponse?> = _autoMemory.asStateFlow()
    private var autoMemoryTarget: MemoryTarget? = null
    private var autoMemoryRead = 0L

    fun loadAutoMemory(cwd: String?) {
        val target = MemoryTarget(client.settingsScope(), "auto", cwd)
        val runtimeId = client.settingsRuntimeId()
        val revision = ++autoMemoryRead
        autoMemoryTarget = target
        _autoMemory.value = null
        scope.launch {
            if (target.origin != client.settingsScope()) return@launch
            client.autoMemory(cwd, runtimeId)
                .onSuccess { if (revision == autoMemoryRead && target.origin == client.settingsScope()) _autoMemory.value = it }
                .onFailure { if (revision == autoMemoryRead && target.origin == client.settingsScope()) _autoMemory.value = ClaudeAutoMemoryResponse(error = it.message ?: "无法连接桥接服务") }
        }
    }

    fun deleteAutoMemory(cwd: String?, name: String) {
        val target = MemoryTarget(client.settingsScope(), "auto", cwd)
        val runtimeId = client.settingsRuntimeId()
        if (autoMemoryTarget != target || _autoMemory.value?.files?.none { it.name == name } != false) {
            _messages.tryEmit("请先读取当前项目的原生记忆。")
            return
        }
        val revision = autoMemoryRead
        scope.launch {
            if (target.origin != client.settingsScope() || autoMemoryTarget != target || revision != autoMemoryRead) return@launch
            client.deleteAutoMemory(cwd, name, runtimeId)
                .onSuccess {
                    if (it.success) {
                        _messages.tryEmit("已删除 $name")
                        if (revision == autoMemoryRead && target.origin == client.settingsScope())
                            _autoMemory.value = _autoMemory.value?.let { m -> m.copy(files = m.files.filter { it.name != name }) }
                    } else _messages.tryEmit("删除失败：${it.error}")
                }
                .onFailure { _messages.tryEmit("删除失败：${it.message}") }
        }
    }

    /** Explicitly copy one confirmed native note into the same local project's public memory.
     *  Never edits the native memory and never enables the paused legacy auto-injection.
     */
    fun shareAutoMemory(cwd: String, sourceDir: String, note: ClaudeAutoMemoryFile, storageScope: String) {
        scope.launch {
            val result = runCatching {
                val bridge = ai.antigem.data.memory.MemoryBridgeClient
                fun verifyScope() {
                    check(!ai.antigem.data.preferences.AuthPreferences.currentRemoteMode &&
                        bridge.storageScope() == storageScope && cwd.startsWith("/") && cwd != "/") {
                        "运行环境已改变或项目未明确，请重新打开记忆页面。"
                    }
                }
                verifyScope()
                val fresh = client.autoMemory(cwd).getOrThrow()
                check(fresh.success && fresh.dir == sourceDir &&
                    fresh.files.any { it.name == note.name && it.content == note.content }) {
                    "原生记忆已改变，请刷新后重新确认。"
                }
                check(note.content.isNotBlank()) { "记忆内容为空。" }
                verifyScope()
                val existing = bridge.list(storageScope).getOrThrow().second
                verifyScope()
                val origin = ai.antigem.data.memory.NativeMemoryOrigin.capture(
                    "claude", "auto-memory", sourceDir + "/" + note.name, note.content, note.content)
                if (origin.alreadyImported(existing, cwd)) {
                    false
                } else {
                    bridge.save(
                        id = null,
                        file = "claude-" + java.util.UUID.randomUUID().toString() + ".md",
                        scope = "project",
                        project = cwd,
                        mode = "passive",
                        description = "Claude Code 原生记忆：${note.name}",
                        text = note.content,
                        storageScope = storageScope,
                        origin = origin
                    ).getOrThrow()
                    ai.antigem.data.memory.AgentMemory.changed()
                    true
                }
            }
            result.onSuccess { created ->
                _messages.tryEmit(if (created) "已复制到公共项目记忆" else "已有相同内容或已编辑的原生副本，保留现有记忆")
            }.onFailure { _messages.tryEmit("共享失败：${it.message}") }
        }
    }

    // ---------------------------------------------------------------- MCP

    // Shared catalog uses the same native CLI configuration endpoint.
    suspend fun nativeMcpServers(runtimeId: String): List<ClaudeMcpServer> =
        client.mcpServers(targetRuntimeId = runtimeId).getOrThrow().let {
            check(it.success) { "Claude MCP configuration unavailable" }
            it.servers
        }

    // ---------------------------------------------------------------- plugins

    private val _plugins = MutableStateFlow<ClaudePluginsResponse?>(null)
    val plugins: StateFlow<ClaudePluginsResponse?> = _plugins.asStateFlow()

    private val _pluginsError = MutableStateFlow<String?>(null)
    val pluginsError: StateFlow<String?> = _pluginsError.asStateFlow()

    private val _pluginOps = MutableStateFlow<Map<String, String>>(emptyMap())
    /** Plugin key (or marketplace name / source) → its pending or running action ("install", "uninstall", …). */
    val pluginOps: StateFlow<Map<String, String>> = _pluginOps.asStateFlow()

    // the CLI changes one shared plugin config: actions run one after another
    private val pluginMutex = kotlinx.coroutines.sync.Mutex()

    /** A plugin or marketplace changed: Claude's commands and skills (the "/" menu) are read again. */
    var onPluginsChanged: () -> Unit = {}

    private var pluginsOrigin: String? = null

    fun loadPlugins() {
        val origin = client.settingsScope()
        val runtimeId = client.settingsRuntimeId()
        if (pluginsOrigin != origin) {
            pluginsOrigin = null
            _plugins.value = null
        }
        _pluginsError.value = null
        scope.launch {
            pluginMutex.withLock {
                if (origin != client.settingsScope()) return@withLock
                client.plugins(runtimeId)
                    .onSuccess {
                        if (origin == client.settingsScope()) {
                            pluginsOrigin = origin
                            _plugins.value = it
                            _pluginsError.value = null
                        }
                    }
                    .onFailure {
                        if (origin == client.settingsScope()) {
                            _pluginsError.value = "插件列表获取失败：${it.message}"
                        }
                    }
            }
        }
    }

    /** action: install | uninstall | enable | disable | update | marketplace-add | marketplace-remove | marketplace-update */
    fun pluginAction(action: String, body: ClaudePluginAction) {
        val origin = client.settingsScope()
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            val label = body.plugin.ifBlank { body.name ?: body.source ?: action }.substringBefore('@')
            runCatching { performPluginAction(action, body, origin) }
                .onSuccess { confirmed ->
                    if (origin == client.settingsScope()) {
                        _messages.tryEmit(if (confirmed) "${pluginActionDone(action)} $label"
                            else "$label：原生插件状态尚未确认，请刷新后核对。")
                    }
                }
                .onFailure {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    if (origin == client.settingsScope()) {
                        _messages.tryEmit("$label：${actionZh(action)}失败：${it.message}")
                    }
                }
        }
    }

    /** The plaza may open before the native page. Read the current inventory before a write. */
    suspend fun installFromPlaza(body: ClaudePluginAction) {
        val origin = client.settingsScope()
        val runtimeId = client.settingsRuntimeId()
        val install: suspend () -> Unit = {
            pluginMutex.withLock {
                check(origin == client.settingsScope()) { "Claude runtime changed" }
                val before = client.plugins(runtimeId).getOrThrow()
                check(origin == client.settingsScope()) { "Claude runtime changed" }
                if (body.plugin.endsWith("@${PlazaPicks.CLAUDE_MARKET}")) {
                    check(before.plugins.available.any {
                        PlazaPicks.claudeKey(it.key, it.marketplace) == body.plugin
                    }) { "Plugin unavailable in this Claude environment" }
                }
                pluginsOrigin = origin
                _plugins.value = before
                check(body.plugin.isBlank() || before.plugins.installed.none {
                    PlazaPicks.claudeKey(it.key, it.marketplace) == body.plugin
                }) {
                    "Plugin already installed"
                }
            }
            performPluginAction(if (body.plugin.isBlank()) "marketplace-add" else "install", body, origin)
        }
        if (runtimeId == null) install()
        else ComponentTasks.awaitOwned("claude:plaza-plugin:$runtimeId", "Plugin is busy", install)
    }

    private suspend fun performPluginAction(action: String, body: ClaudePluginAction, origin: String): Boolean {
        val runtimeId = client.settingsRuntimeId()
        if (pluginsOrigin != origin) {
            loadPlugins()
            error("请先读取当前环境的插件列表。")
        }
        val key = body.plugin.ifBlank { body.name ?: body.source ?: action }
        check(key !in _pluginOps.value) { "Plugin is busy" }
        _pluginOps.value = _pluginOps.value + (key to action)
        return try {
            pluginMutex.withLock {
                check(origin == client.settingsScope() && pluginsOrigin == origin) {
                    "Claude 插件操作环境已切换，请重新选择。"
                }
                val result = client.pluginAction(action, body, runtimeId)
                if (result.getOrNull()?.success == true && origin == client.settingsScope()) onPluginsChanged()
                val inventory = if (origin == client.settingsScope()) {
                    client.plugins(runtimeId).getOrNull()?.takeIf { it.success }
                } else null
                if (inventory != null && origin == client.settingsScope()) {
                    pluginsOrigin = origin
                    _plugins.value = inventory
                }
                val receipt = result.getOrThrow()
                check(receipt.success) { receipt.error?.lines()?.lastOrNull { it.isNotBlank() } ?: "$action failed" }
                val expectedEnabled = when (action) {
                    "enable" -> true
                    "disable" -> false
                    else -> return@withLock true
                }
                // CLI acceptance is not the enabled state of this exact inventory row.
                val targetScope = body.scope?.takeIf(String::isNotBlank) ?: return@withLock false
                inventory?.plugins?.installed?.singleOrNull {
                    it.key == body.plugin && it.scope == targetScope
                }?.enabled == expectedEnabled
            }
        } finally {
            _pluginOps.value = _pluginOps.value - key
        }
    }

    /** 动作名转中文，用于提示文案（action 本身仍走 API 路径，不能改）。 */
    private fun actionZh(action: String) = when (action) {
        "install" -> "安装"
        "uninstall" -> "卸载"
        "enable" -> "启用"
        "disable" -> "禁用"
        "update" -> "更新"
        "marketplace-add" -> "添加市场"
        "marketplace-remove" -> "移除市场"
        "marketplace-update" -> "更新市场"
        else -> action
    }

    private fun pluginActionDone(action: String) = when (action) {
        "install" -> "已安装"
        "uninstall" -> "已卸载"
        "enable" -> "已启用"
        "disable" -> "已禁用"
        "update" -> "已更新"
        "marketplace-add" -> "已添加市场"
        "marketplace-remove" -> "已移除市场"
        "marketplace-update" -> "已更新市场"
        else -> "已完成："
    }

    // ---------------------------------------------------------------- CLI install / update

    private val _cliJob = MutableStateFlow<ClaudeCliJob?>(null)
    val cliJob: StateFlow<ClaudeCliJob?> = _cliJob.asStateFlow()

    /** Called when an install/update finishes. */
    var onCliChanged: () -> Unit = {}

    private val cliObserver by lazy {
        AgentCliJobObserver(scope, "Claude", _cliJob, client::startCliJob, client::cliJob,
            waitThroughMissing = false, notify = { _messages.tryEmit(it) },
            onFinished = { onCliChanged() })
    }

    fun refreshCliJob() = cliObserver.refresh()
    fun startCliJob(action: String) = cliObserver.start(action)

}
