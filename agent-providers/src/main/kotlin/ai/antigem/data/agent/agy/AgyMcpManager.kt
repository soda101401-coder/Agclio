package ai.antigem.data.agent.agy

import android.content.Context
import android.util.Log
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AgyHubClient
import ai.antigem.data.remote.services.AgyMcpService
import ai.antigem.data.remote.services.withAgyHubAccount
import ai.antigem.domain.model.McpServerSpec
import ai.antigem.domain.model.McpServerState
import ai.antigem.domain.model.McpToolInfo
import exa.language_server_pb.DisconnectMcpOAuthRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** Tool annotation hints used by consumer Auto mode to identify read-only safe MCP tools. */
data class McpToolSafetyHints(
    val readOnlyHint: Boolean? = null,
    val destructiveHint: Boolean? = null
) {
    /** Consumer Auto mode auto-approves MCP tools advertising readOnlyHint=true and not destructiveHint=true. */
    val isReadOnlySafe: Boolean
        get() = readOnlyHint == true && destructiveHint != true
}

/** True when this MCP server is locked/disabled by organization or MDM administrator policy. */
val McpServerState.disabledByAdmin: Boolean
    get() = status.equals(AgyMcpManager.STATUS_DISABLED_BY_ADMIN, ignoreCase = true) ||
        error?.contains("disabled by admin", ignoreCase = true) == true

/** Consumer Auto-mode helper: true only when readOnlyHint == true and destructiveHint != true. */
val McpToolInfo.isReadOnlySafe: Boolean
    get() = AgyMcpManager.extractToolSafetyHints(inputSchema).isReadOnlySafe

/** Antigravity MCP servers and the Cascade MCP plugin marketplace. */
class AgyMcpManager(
    private val context: Context,
    private val backendScope: CoroutineScope,
    private val agyHubClient: AgyHubClient
) {

    private val _mcpServers = MutableStateFlow<List<McpServerState>>(emptyList())
    val mcpServers: StateFlow<List<McpServerState>> = _mcpServers.asStateFlow()

    private val _adminDisabledServers = MutableStateFlow<Set<String>>(emptySet())
    val adminDisabledServers: StateFlow<Set<String>> = _adminDisabledServers.asStateFlow()

    private val _isMcpLoading = MutableStateFlow(false)
    val isMcpLoading: StateFlow<Boolean> = _isMcpLoading.asStateFlow()

    private val _isMcpRefreshing = MutableStateFlow(false)
    val isMcpRefreshing: StateFlow<Boolean> = _isMcpRefreshing.asStateFlow()

    private val _refreshingMcpServer = MutableStateFlow<String?>(null)
    val refreshingMcpServer: StateFlow<String?> = _refreshingMcpServer.asStateFlow()

    private val _disconnectingOAuthServer = MutableStateFlow<String?>(null)
    val disconnectingOAuthServer: StateFlow<String?> = _disconnectingOAuthServer.asStateFlow()

    private val _mcpErrorMessage = MutableStateFlow<String?>(null)
    val mcpErrorMessage: StateFlow<String?> = _mcpErrorMessage.asStateFlow()

    private val _mcpStatusMessage = MutableStateFlow<String?>(null)
    val mcpStatusMessage: StateFlow<String?> = _mcpStatusMessage.asStateFlow()

    fun clearMcpStatus() {
        _mcpStatusMessage.value = null
        _mcpErrorMessage.value = null
    }

    private val _availableCascadePlugins = MutableStateFlow<List<ai.antigem.data.remote.dto.AvailableCascadePluginDto>>(emptyList())
    val availableCascadePlugins: StateFlow<List<ai.antigem.data.remote.dto.AvailableCascadePluginDto>> = _availableCascadePlugins.asStateFlow()

    private val _isCascadePluginsLoading = MutableStateFlow(false)
    val isCascadePluginsLoading: StateFlow<Boolean> = _isCascadePluginsLoading.asStateFlow()

    private val _cascadePluginsError = MutableStateFlow<String?>(null)
    val cascadePluginsError: StateFlow<String?> = _cascadePluginsError.asStateFlow()

    private val _installingCascadePluginId = MutableStateFlow<String?>(null)
    val installingCascadePluginId: StateFlow<String?> = _installingCascadePluginId.asStateFlow()

    data class ReadOrigin(
        val hub: String,
        val bridge: String,
        val hostGeneration: String?,
        val generation: Long?,
        val accountRevision: Long,
        val executionGeneration: Long
    )

    fun readOrigin(): ReadOrigin {
        val owner = ai.antigem.data.local.LocalServerManager.agyHubPreviewStatus.value
        return ReadOrigin(
            AuthPreferences.currentHubUrl,
            AuthPreferences.currentBridgeHttpUrl,
            owner.hostGeneration,
            owner.generation,
            owner.accountRevision,
            ai.antigem.data.remote.AgyAccounts.executionGeneration
        )
    }

    private val _mcpReadOrigin = MutableStateFlow<ReadOrigin?>(null)
    val mcpReadOrigin = _mcpReadOrigin.asStateFlow()

    // Page-scoped subscriber. Config-only rows are merged by the existing
    // loader; native rows are never inferred from the config file.
    private val _nativeMcpSnapshot = MutableStateFlow<AgyMcpService.Snapshot?>(null)
    val nativeMcpSnapshot = _nativeMcpSnapshot.asStateFlow()
    private val _nativeMcpStreamError = MutableStateFlow<String?>(null)
    val nativeMcpStreamError = _nativeMcpStreamError.asStateFlow()

    fun isServerDisabledByAdmin(serverName: String): Boolean =
        _adminDisabledServers.value.any { it.equals(serverName, ignoreCase = true) } ||
            _mcpServers.value.any { it.name.equals(serverName, ignoreCase = true) && it.disabledByAdmin } ||
            _nativeMcpSnapshot.value?.servers.orEmpty()
                .any { it.name.equals(serverName, ignoreCase = true) && it.disabledByAdmin }

    fun isToolDisabledByAdmin(serverName: String, toolName: String): Boolean {
        if (!isSafeMcpName(serverName) || !isSafeMcpName(toolName)) return true
        return isServerDisabledByAdmin(serverName)
    }

    suspend fun observeNativeMcp(onSnapshot: (AgyMcpService.Snapshot?) -> Unit = {}) {
        val origin = readOrigin()
        _nativeMcpSnapshot.value = null
        _nativeMcpStreamError.value = null
        try {
            AgyMcpService.instance.subscribe().collect { update ->
                check(readOrigin() == origin) { "Hub 已切换，请刷新。" }
                val normalized = update.copy(servers = sanitizeAndSortServers(update.servers))
                _adminDisabledServers.value = normalized.servers
                    .filter { it.disabledByAdmin }
                    .map { it.name }
                    .toSet()
                _nativeMcpSnapshot.value = normalized
                onSnapshot(normalized)
            }
            _nativeMcpStreamError.value = "原生 MCP 状态订阅已结束；可手动刷新。"
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            _nativeMcpStreamError.value = "原生 MCP 状态订阅不可用；可手动刷新。"
        } finally {
            _nativeMcpSnapshot.value = null
            onSnapshot(null)
        }
    }

    private var loadMcpJob: Job? = null
    fun loadMcpServers() {
        loadMcpJob?.cancel()
        loadMcpJob = backendScope.launch { loadMcpServersNow() }
    }

    private suspend fun loadMcpServersNow(): Boolean {
        _isMcpLoading.value = true
        _mcpErrorMessage.value = null
        _mcpReadOrigin.value = null
        _mcpServers.value = emptyList()
        _adminDisabledServers.value = emptySet()
        val origin = readOrigin()
        val hubUrl = origin.hub
        try {
            // 1. Fetch live states from AGY daemon
            val liveResult = agyHubClient.getMcpServerStates(hubUrl)
            var fetchError: String? = null
            if (liveResult.isFailure) {
                val err = liveResult.exceptionOrNull()?.message ?: "无法连接 Antigravity Hub"
                Log.w(TAG, "loadMcpServers liveResult failed: $err")
                fetchError = err
            }
            val liveList = liveResult.getOrDefault(emptyList())
                .filter { isSafeMcpName(it.name) }
                .toMutableList()

            // 2. Read persistent config from mcp_config.json to ensure any unstarted / disabled servers are also represented
            val configRaw = ai.antigem.data.daemon.IdeApiClient.getMcpConfig()
            if (!configRaw.isNullOrBlank()) {
                try {
                    val cfgJson = JSONObject(configRaw)
                    val serversObj = cfgJson.optJSONObject("mcpServers")
                    if (serversObj != null) {
                        val keys = serversObj.keys()
                        while (keys.hasNext()) {
                            val serverName = keys.next()
                            if (!isSafeMcpName(serverName)) {
                                Log.w(TAG, "Skipping unsafe MCP server name in mcp_config.json")
                                continue
                            }
                            val sObj = serversObj.optJSONObject(serverName) ?: continue
                            val existing = liveList.find { it.name == serverName }
                            val disabled = sObj.optBoolean("disabled", false)

                            val command = sObj.optString("command", "")
                            val argsList = mutableListOf<String>()
                            sObj.optJSONArray("args")?.let { arr ->
                                for (i in 0 until arr.length()) argsList.add(arr.optString(i))
                            }
                            val envMap = mutableMapOf<String, String>()
                            sObj.optJSONObject("env")?.let { envObj ->
                                val envKeys = envObj.keys()
                                while (envKeys.hasNext()) {
                                    val k = envKeys.next()
                                    envMap[k] = envObj.optString(k, "")
                                }
                            }
                            val serverUrl = sObj.optString("serverUrl", "")
                            val headersMap = mutableMapOf<String, String>()
                            sObj.optJSONObject("headers")?.let { hObj ->
                                val hKeys = hObj.keys()
                                while (hKeys.hasNext()) {
                                    val k = hKeys.next()
                                    headersMap[k] = hObj.optString(k, "")
                                }
                            }
                            val cwd = sObj.optString("cwd", "")

                            val parsedSpec = McpServerSpec(
                                serverName = serverName,
                                command = command,
                                args = argsList,
                                env = envMap,
                                serverUrl = serverUrl,
                                headers = headersMap,
                                disabled = disabled,
                                cwd = cwd
                            )

                            if (existing == null) {
                                liveList.add(
                                    McpServerState(
                                        name = serverName,
                                        spec = parsedSpec,
                                        status = "MCP_SERVER_STATUS_UNKNOWN",
                                        isEnabled = !disabled
                                    )
                                )
                            } else {
                                val updatedSpec = existing.spec ?: parsedSpec
                                val idx = liveList.indexOf(existing)
                                liveList[idx] = existing.copy(
                                    spec = updatedSpec,
                                    isEnabled = !updatedSpec.disabled && !existing.disabledByAdmin
                                )
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error parsing mcp_config.json: ${e.message}")
                }
            }

            if (fetchError != null) {
                _mcpErrorMessage.value = "无法连接 Antigravity 守护进程（$hubUrl）：$fetchError"
            }

            currentCoroutineContext().ensureActive()
            check(readOrigin() == origin) {
                "Hub 已切换，请刷新。"
            }
            val sorted = sanitizeAndSortServers(liveList)
            _mcpServers.value = sorted
            _adminDisabledServers.value = sorted.filter { it.disabledByAdmin }.map { it.name }.toSet()
            _mcpReadOrigin.value = origin
            return liveResult.isSuccess
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            _mcpServers.value = emptyList()
            _adminDisabledServers.value = emptySet()
            _mcpErrorMessage.value = e.message
            return false
        } finally {
            _isMcpLoading.value = false
        }
    }

    fun refreshMcpServers(targetServer: String? = null) {
        backendScope.launch {
            _isMcpRefreshing.value = true
            _refreshingMcpServer.value = targetServer
            _mcpErrorMessage.value = null
            _mcpStatusMessage.value = null
            try {
                val origin = readOrigin()
                val res = agyHubClient.refreshMcpServers(origin.hub)
                if (readOrigin() != origin) return@launch
                if (res.isFailure) {
                    val err = res.exceptionOrNull()?.message ?: "刷新失败"
                    _mcpErrorMessage.value = "守护进程刷新出错（${origin.hub}）：$err"
                    return@launch
                }
                loadMcpJob?.cancel()
                if (!loadMcpServersNow()) return@launch
                if (targetServer != null) {
                    val s = _mcpServers.value.find { it.name.equals(targetServer, ignoreCase = true) }
                    if (s != null && s.disabledByAdmin) {
                        _mcpStatusMessage.value = "'$targetServer': disabled by admin"
                    } else if (s != null && !s.error.isNullOrBlank()) {
                        _mcpErrorMessage.value = "'$targetServer': ${s.error}"
                    } else if (s != null && s.tools.isNotEmpty()) {
                        _mcpStatusMessage.value = "Refreshed '$targetServer': ${s.tools.size} tool(s) available"
                    } else {
                        _mcpStatusMessage.value = "Refreshed '$targetServer'"
                    }
                } else {
                    val count = _mcpServers.value.size
                    val toolsCount = _mcpServers.value.sumOf { it.tools.size }
                    _mcpStatusMessage.value = "已刷新：配置了 $count 个服务器，发现 $toolsCount 个工具"
                }
            } catch (e: Exception) {
                _mcpErrorMessage.value = e.message
            } finally {
                _isMcpRefreshing.value = false
                _refreshingMcpServer.value = null
            }
        }
    }

    fun toggleMcpServer(serverName: String, enabled: Boolean) {
        if (!isSafeMcpName(serverName)) {
            _mcpErrorMessage.value = "无效的 MCP 服务器名称。"
            return
        }
        if (isServerDisabledByAdmin(serverName)) {
            _mcpErrorMessage.value = "“$serverName”已被管理员停用，无法更改状态。"
            return
        }
        val origin = readOrigin()
        backendScope.launch {
            if (readOrigin() != origin) return@launch
            val response = agyHubClient.toggleMcpServer(serverName, enabled, origin.hub)
            if (readOrigin() != origin) return@launch
            val persistenceError = if (response.isSuccess) {
                try {
                    val raw = ai.antigem.data.daemon.IdeApiClient.getMcpConfig()
                        ?: error("无法读取原生 MCP 配置。")
                    val config = JSONObject(raw)
                    val target = config.optJSONObject("mcpServers")?.optJSONObject(serverName)
                    if (readOrigin() != origin) return@launch
                    if (target != null && target.optBoolean("disabled", false) == enabled) {
                        target.put("disabled", !enabled)
                        check(ai.antigem.data.daemon.IdeApiClient.saveMcpConfig(config.toString(2))) {
                            "无法保存 MCP 启停配置。"
                        }
                    }
                    null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    "原生启停已返回，但持久配置未确认：${failure.message}"
                }
            } else response.exceptionOrNull()?.message ?: "MCP 启停失败。"
            if (readOrigin() != origin) return@launch
            loadMcpJob?.cancel()
            loadMcpServersNow()
            if (readOrigin() == origin && persistenceError != null) _mcpErrorMessage.value = persistenceError
        }
    }

    /** Disconnects stored MCP OAuth credentials for [serverName] via Hub's DisconnectMcpOAuth RPC. */
    fun disconnectOAuth(serverName: String, account: String = "") {
        if (!isSafeMcpName(serverName)) {
            _mcpErrorMessage.value = "无效的 MCP 服务器名称。"
            return
        }
        if (isServerDisabledByAdmin(serverName)) {
            _mcpErrorMessage.value = "“$serverName”已被管理员停用。"
            return
        }
        val origin = readOrigin()
        backendScope.launch {
            _disconnectingOAuthServer.value = serverName
            _mcpErrorMessage.value = null
            _mcpStatusMessage.value = null
            try {
                if (readOrigin() != origin) return@launch
                val res = withAgyHubAccount(origin.hub) { client ->
                    client.DisconnectMcpOAuth().execute(
                        DisconnectMcpOAuthRequest(
                            server_name = serverName,
                            account = account.trim()
                        )
                    )
                    Unit
                }
                if (readOrigin() != origin) return@launch
                if (res.isSuccess) {
                    loadMcpJob?.cancel()
                    loadMcpServersNow()
                    if (readOrigin() == origin) {
                        _mcpStatusMessage.value = "已断开“$serverName”的 OAuth 授权。"
                    }
                } else {
                    _mcpErrorMessage.value = res.exceptionOrNull()?.message ?: "断开 OAuth 授权失败。"
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                if (readOrigin() == origin) {
                    _mcpErrorMessage.value = e.message ?: "断开 OAuth 授权失败。"
                }
            } finally {
                if (_disconnectingOAuthServer.value == serverName) {
                    _disconnectingOAuthServer.value = null
                }
            }
        }
    }

    fun saveMcpServer(spec: McpServerSpec, rawJsonString: String? = null) {
        backendScope.launch {
            _isMcpLoading.value = true
            _mcpErrorMessage.value = null
            _mcpStatusMessage.value = null
            try {
                require(isSafeMcpName(spec.serverName)) { "无效的 MCP 服务器名称：禁止路径分隔符、遍历段或控制字符。" }
                val origin = readOrigin()
                val rawConfig = ai.antigem.data.daemon.IdeApiClient.getMcpConfig()
                    ?: error("无法读取原生 MCP 配置。")
                val json = JSONObject(rawConfig)
                val serversObj = json.optJSONObject("mcpServers") ?: JSONObject().also { json.put("mcpServers", it) }

                val serverObj: JSONObject = if (!rawJsonString.isNullOrBlank()) {
                    JSONObject(rawJsonString).also { validateServerConfigSecurity(it) }
                } else {
                    if (spec.serverUrl.isNotBlank()) {
                        require(isCleanHttpOrHttpsUrl(spec.serverUrl)) { "无效的 MCP 服务器地址：仅允许合法的 http/https URL，且不能包含内嵌凭据或控制字符。" }
                    }
                    JSONObject().apply {
                        if (spec.serverUrl.isNotBlank()) {
                            put("serverUrl", spec.serverUrl)
                            if (spec.headers.isNotEmpty()) {
                                val hObj = JSONObject()
                                spec.headers.forEach { (k, v) -> hObj.put(k, v) }
                                put("headers", hObj)
                            }
                        } else {
                            put("command", spec.command)
                            if (spec.args.isNotEmpty()) {
                                val argsArr = JSONArray()
                                spec.args.forEach { argsArr.put(it) }
                                put("args", argsArr)
                            }
                            if (spec.cwd.isNotBlank()) {
                                put("cwd", spec.cwd)
                            }
                            val envMap = spec.env.toMutableMap()
                            processEnvironmentDefaults().forEach { (key, value) -> envMap.putIfAbsent(key, value) }
                            if (envMap.isNotEmpty()) {
                                val envObj = JSONObject()
                                envMap.forEach { (k, v) -> envObj.put(k, v) }
                                put("env", envObj)
                            }
                        }
                        if (spec.disabled) {
                            put("disabled", true)
                        }
                    }
                }
                serversObj.put(spec.serverName, serverObj)

                check(readOrigin() == origin) { "Hub 已切换，请刷新。" }
                check(ai.antigem.data.daemon.IdeApiClient.saveMcpConfig(json.toString(2))) { "无法将配置保存到 mcp_config.json" }
                if (readOrigin() != origin) return@launch
                val refresh = agyHubClient.refreshMcpServers(origin.hub)
                if (readOrigin() != origin) return@launch
                loadMcpServers()
                if (refresh.isSuccess) _mcpStatusMessage.value = "已保存“${spec.serverName}”。"
                else _mcpErrorMessage.value = "配置已保存，但原生刷新失败：${refresh.exceptionOrNull()?.message}"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                Log.e(TAG, "saveMcpServer error: ${e.message}", e)
                _mcpErrorMessage.value = e.message
            } finally {
                _isMcpLoading.value = false
            }
        }
    }

    fun deleteMcpServer(serverName: String) {
        backendScope.launch {
            _isMcpLoading.value = true
            _mcpErrorMessage.value = null
            _mcpStatusMessage.value = null
            try {
                require(isSafeMcpName(serverName)) { "无效的 MCP 服务器名称。" }
                val origin = readOrigin()
                val rawConfig = ai.antigem.data.daemon.IdeApiClient.getMcpConfig()
                    ?: error("无法读取原生 MCP 配置。")
                val json = JSONObject(rawConfig)
                val serversObj = json.optJSONObject("mcpServers")
                check(serversObj != null && serversObj.has(serverName)) { "该服务不在用户 MCP 配置中，请在所属插件或工作区管理。" }
                serversObj.remove(serverName)
                check(readOrigin() == origin) { "Hub 已切换，请刷新。" }
                check(ai.antigem.data.daemon.IdeApiClient.saveMcpConfig(json.toString(2))) { "无法删除原生 MCP 配置。" }
                if (readOrigin() != origin) return@launch
                val refresh = agyHubClient.refreshMcpServers(origin.hub)
                if (readOrigin() != origin) return@launch
                loadMcpServers()
                if (refresh.isSuccess) _mcpStatusMessage.value = "已删除“$serverName”的配置。"
                else _mcpErrorMessage.value = "配置已删除，但原生刷新失败：${refresh.exceptionOrNull()?.message}"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                Log.e(TAG, "deleteMcpServer error: ${e.message}", e)
                _mcpErrorMessage.value = e.message
            } finally {
                _isMcpLoading.value = false
            }
        }
    }

    fun loadAvailableCascadePlugins(query: String = "") {
        backendScope.launch {
            _isCascadePluginsLoading.value = true
            _cascadePluginsError.value = null
            try {
                val res = agyHubClient.getAvailableCascadePlugins(os = "linux", searchQuery = query)
                if (res.isSuccess) {
                    _availableCascadePlugins.value = res.getOrDefault(emptyList())
                } else {
                    val err = res.exceptionOrNull()?.message ?: "无法读取官方 MCP 目录，请确认 Antigravity Hub 已连接。"
                    _cascadePluginsError.value = err
                    Log.w(TAG, "loadAvailableCascadePlugins error: $err")
                }
            } catch (e: Exception) {
                _cascadePluginsError.value = e.message ?: "加载官方 MCP 目录失败。"
                Log.e(TAG, "loadAvailableCascadePlugins failed: ${e.message}", e)
            } finally {
                _isCascadePluginsLoading.value = false
            }
        }
    }

    private fun processEnvironmentDefaults(): Map<String, String> =
        if (AuthPreferences.isRemoteEndpoint()) emptyMap()
        else RuntimeEnvironments.current(context).processEnvironmentDefaults()

    fun installCascadeMcpPlugin(plugin: ai.antigem.data.remote.dto.AvailableCascadePluginDto) {
        backendScope.launch {
            _installingCascadePluginId.value = plugin.id
            _mcpErrorMessage.value = null
            _mcpStatusMessage.value = null
            try {
                val runtime = RuntimeEnvironments.current(context).takeUnless { AuthPreferences.isRemoteEndpoint() }
                val res = agyHubClient.installCascadePlugin(
                    plugin,
                    processEnvironmentDefaults = runtime?.processEnvironmentDefaults().orEmpty(),
                    runtimeHomePath = runtime?.homePath
                )
                if (res.isSuccess) {
                    _mcpStatusMessage.value = "已安装并激活“${plugin.title}”MCP 服务器"
                    delay(500)
                    loadMcpServers()
                } else {
                    val err = res.exceptionOrNull()?.message ?: "安装失败"
                    _mcpErrorMessage.value = "安装 ${plugin.title} 失败：$err"
                }
            } catch (e: Exception) {
                _mcpErrorMessage.value = "安装 ${plugin.title} 时出错：${e.message}"
            } finally {
                _installingCascadePluginId.value = null
            }
        }
    }

    companion object {
        private const val TAG = "AgyMcpManager"
        const val STATUS_DISABLED_BY_ADMIN = "MCP_SERVER_STATUS_DISABLED_BY_ADMIN"
        private const val MAX_URL_LENGTH = 8192

        private val MCP_TOOL_COMPARATOR =
            compareBy<McpToolInfo>({ it.name.lowercase(Locale.ROOT) }, { it.name })
        private val MCP_SERVER_COMPARATOR =
            compareBy<McpServerState>({ it.name.lowercase(Locale.ROOT) }, { it.name })

        /** Rejects path separators, traversal segments, control characters, and Unicode format characters. */
        fun isSafeMcpName(name: String): Boolean {
            if (name.isBlank() || name.length > 256) return false
            if (name == "." || name == "..") return false
            if (name.contains('/') || name.contains('\\') || name.contains("..")) return false
            return name.none { ch ->
                ch.isISOControl() || ch == '\u0000' || Character.getType(ch) == Character.FORMAT.toInt()
            }
        }

        /**
         * Validates OAuth endpoints per Antigravity CLI 1.6.0: requires `https://` without embedded
         * credentials or control characters; allows loopback `http://` only when [serverUrl] is also
         * a loopback `http://` MCP server.
         */
        fun isValidOAuthUrl(oauthUrl: String, serverUrl: String? = null): Boolean {
            val parsed = parseCleanHttpUrl(oauthUrl) ?: return false
            if (parsed.isHttps) return true
            if (parsed.scheme != "http" || !isLoopbackHost(parsed.host)) return false
            val server = serverUrl?.let(::parseCleanHttpUrl) ?: return false
            return server.scheme == "http" && isLoopbackHost(server.host)
        }

        /** Clean http/https URL without embedded credentials, whitespace, or control/format characters. */
        fun isCleanHttpOrHttpsUrl(rawUrl: String): Boolean = parseCleanHttpUrl(rawUrl) != null

        private fun parseCleanHttpUrl(rawUrl: String): okhttp3.HttpUrl? {
            if (rawUrl.isBlank() || rawUrl.length > MAX_URL_LENGTH) return null
            if (rawUrl.any { ch ->
                    ch.isWhitespace() || ch.isISOControl() || Character.getType(ch) == Character.FORMAT.toInt()
                }
            ) return null
            val parsed = rawUrl.toHttpUrlOrNull() ?: return null
            if (parsed.scheme != "https" && parsed.scheme != "http") return null
            if (parsed.host.isBlank() || parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
            return parsed
        }

        private fun isLoopbackHost(host: String): Boolean {
            val lower = host.lowercase(Locale.ROOT).trim('[', ']')
            if (lower == "localhost" || lower == "::1") return true
            val octets = lower.split('.')
            if (octets.size == 4 && octets[0] == "127") {
                return octets.all { part -> part.toIntOrNull()?.let { it in 0..255 } == true }
            }
            return false
        }

        /** Consumer Auto-mode read-only safety predicate: readOnlyHint == true && !destructiveHint. */
        fun isReadOnlySafe(readOnlyHint: Boolean?, destructiveHint: Boolean?): Boolean =
            readOnlyHint == true && destructiveHint != true

        /** Extracts readOnlyHint/destructiveHint from a tool's schema/annotations JSON (fail-closed). */
        fun extractToolSafetyHints(schemaJson: String): McpToolSafetyHints {
            if (schemaJson.isBlank()) return McpToolSafetyHints()
            val root = runCatching { JSONObject(schemaJson) }.getOrNull() ?: return McpToolSafetyHints()
            val annotations = root.optJSONObject("annotations")
            fun optBool(obj: JSONObject?, vararg keys: String): Boolean? {
                if (obj == null) return null
                for (key in keys) {
                    if (obj.has(key) && !obj.isNull(key)) {
                        val raw = obj.opt(key)
                        if (raw is Boolean) return raw
                    }
                }
                return null
            }
            val readOnly = optBool(annotations, "readOnlyHint", "read_only_hint")
                ?: optBool(root, "readOnlyHint", "read_only_hint")
            val destructive = optBool(annotations, "destructiveHint", "destructive_hint")
                ?: optBool(root, "destructiveHint", "destructive_hint")
            return McpToolSafetyHints(readOnlyHint = readOnly, destructiveHint = destructive)
        }

        /** Deterministically sorts servers and their tools by name while filtering unsafe names. */
        fun sanitizeAndSortServers(servers: List<McpServerState>): List<McpServerState> =
            servers.asSequence()
                .filter { isSafeMcpName(it.name) }
                .map { server ->
                    val sortedTools = server.tools
                        .filter { isSafeMcpName(it.name) }
                        .sortedWith(MCP_TOOL_COMPARATOR)
                    server.copy(
                        tools = sortedTools,
                        isEnabled = server.isEnabled && !server.disabledByAdmin
                    )
                }
                .sortedWith(MCP_SERVER_COMPARATOR)
                .toList()

        private fun validateServerConfigSecurity(serverObj: JSONObject) {
            val serverUrl = serverObj.optString("serverUrl", "")
                .ifBlank { serverObj.optString("url", "") }
            if (serverUrl.isNotBlank()) {
                require(isCleanHttpOrHttpsUrl(serverUrl)) {
                    "无效的 MCP 服务器地址：仅允许合法的 http/https URL，且不能包含内嵌凭据或控制字符。"
                }
            }
            val oauthObj = serverObj.optJSONObject("oauth") ?: return
            val oauthUrlKeys = listOf(
                "authorizationUrl", "authorization_url", "authUrl", "auth_url",
                "tokenUrl", "token_url", "registrationUrl", "registration_url",
                "issuer", "metadataUrl", "metadata_url"
            )
            for (key in oauthUrlKeys) {
                val value = oauthObj.optString(key, "").trim()
                if (value.isNotEmpty()) {
                    require(isValidOAuthUrl(value, serverUrl.takeIf { it.isNotBlank() })) {
                        "不安全的 OAuth 地址（$key）：必须使用 https://（仅当 MCP 服务为本机回环 http:// 时允许回环 http://）。"
                    }
                }
            }
        }
    }
}
