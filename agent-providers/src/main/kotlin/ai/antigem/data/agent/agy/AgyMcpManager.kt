package ai.antigem.data.agent.agy

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AgyHubClient
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ModelQuota
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.isActive
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import android.util.Log
import org.json.JSONObject
import java.util.UUID
import ai.antigem.data.agent.ChatSessionStore
import kotlinx.coroutines.CoroutineScope

/** Antigravity MCP servers and the Cascade MCP plugin marketplace. Moved out of ChatViewModel unchanged. */
class AgyMcpManager(
    private val context: Context,
    private val backendScope: CoroutineScope,
    private val agyHubClient: AgyHubClient
) {

    private val _mcpServers = MutableStateFlow<List<ai.antigem.domain.model.McpServerState>>(emptyList())
    val mcpServers: StateFlow<List<ai.antigem.domain.model.McpServerState>> = _mcpServers.asStateFlow()

    private val _isMcpLoading = MutableStateFlow(false)
    val isMcpLoading: StateFlow<Boolean> = _isMcpLoading.asStateFlow()

    private val _isMcpRefreshing = MutableStateFlow(false)
    val isMcpRefreshing: StateFlow<Boolean> = _isMcpRefreshing.asStateFlow()

    private val _refreshingMcpServer = MutableStateFlow<String?>(null)
    val refreshingMcpServer: StateFlow<String?> = _refreshingMcpServer.asStateFlow()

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

    data class ReadOrigin(val hub: String, val bridge: String, val hostGeneration: String?,
        val generation: Long?, val accountRevision: Long, val executionGeneration: Long)

    fun readOrigin(): ReadOrigin {
        val owner = ai.antigem.data.local.LocalServerManager.agyHubPreviewStatus.value
        return ReadOrigin(AuthPreferences.currentHubUrl, AuthPreferences.currentBridgeHttpUrl,
            owner.hostGeneration, owner.generation, owner.accountRevision,
            ai.antigem.data.remote.AgyAccounts.executionGeneration)
    }

    private val _mcpReadOrigin = MutableStateFlow<ReadOrigin?>(null)
    val mcpReadOrigin = _mcpReadOrigin.asStateFlow()

    // Page-scoped subscriber. Config-only rows are merged by the existing
    // loader; native rows are never inferred from the config file.
    private val _nativeMcpSnapshot = MutableStateFlow<ai.antigem.data.remote.services.AgyMcpService.Snapshot?>(null)
    val nativeMcpSnapshot = _nativeMcpSnapshot.asStateFlow()
    private val _nativeMcpStreamError = MutableStateFlow<String?>(null)
    val nativeMcpStreamError = _nativeMcpStreamError.asStateFlow()

    suspend fun observeNativeMcp(onSnapshot: (ai.antigem.data.remote.services.AgyMcpService.Snapshot?) -> Unit = {}) {
        val origin = readOrigin()
        _nativeMcpSnapshot.value = null
        _nativeMcpStreamError.value = null
        try {
            ai.antigem.data.remote.services.AgyMcpService.instance.subscribe().collect { update ->
                check(readOrigin() == origin) { "Hub 已切换，请刷新。" }
                _nativeMcpSnapshot.value = update
                onSnapshot(update)
            }
            _nativeMcpStreamError.value = "原生 MCP 状态订阅已结束；可手动刷新。"
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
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
            val origin = readOrigin()
            val hubUrl = origin.hub
            try {

                // 1. Fetch live states from AGY daemon
                val liveResult = agyHubClient.getMcpServerStates(hubUrl)
                var fetchError: String? = null
                if (liveResult.isFailure) {
                    val err = liveResult.exceptionOrNull()?.message ?: "无法连接 Antigravity Hub"
                    Log.w("ChatViewModel", "loadMcpServers liveResult failed: $err")
                    fetchError = err
                }
                val liveList = liveResult.getOrDefault(emptyList()).toMutableList()

                // 2. Read persistent config from mcp_config.json to ensure any unstarted / disabled servers are also represented
                val configRaw = ai.antigem.data.daemon.IdeApiClient.getMcpConfig()
                if (!configRaw.isNullOrBlank()) {
                    try {
                        val cfgJson = org.json.JSONObject(configRaw)
                        val serversObj = cfgJson.optJSONObject("mcpServers")
                        if (serversObj != null) {
                            val keys = serversObj.keys()
                            while (keys.hasNext()) {
                                val serverName = keys.next()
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

                                val parsedSpec = ai.antigem.domain.model.McpServerSpec(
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
                                        ai.antigem.domain.model.McpServerState(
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
                                        isEnabled = !updatedSpec.disabled
                                    )
                                }
                            }
                        }
                    } catch (e: Exception) {
                        Log.e("ChatViewModel", "Error parsing mcp_config.json: ${e.message}")
                    }
                }

                if (fetchError != null) {
                    _mcpErrorMessage.value = "无法连接 Antigravity 守护进程（$hubUrl）：$fetchError"
                }

                currentCoroutineContext().ensureActive()
                check(readOrigin() == origin) {
                    "Hub 已切换，请刷新。"
                }
                _mcpServers.value = liveList.sortedBy { it.name.lowercase() }
                _mcpReadOrigin.value = origin
                return liveResult.isSuccess
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                _mcpServers.value = emptyList()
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
                    if (s != null && !s.error.isNullOrBlank()) {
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
        val origin = readOrigin()
        backendScope.launch {
            if (readOrigin() != origin) return@launch
            val response = agyHubClient.toggleMcpServer(serverName, enabled, origin.hub)
            if (readOrigin() != origin) return@launch
            val persistenceError = if (response.isSuccess) {
                try {
                    val raw = ai.antigem.data.daemon.IdeApiClient.getMcpConfig()
                        ?: error("无法读取原生 MCP 配置。")
                    val config = org.json.JSONObject(raw)
                    val target = config.optJSONObject("mcpServers")?.optJSONObject(serverName)
                    if (readOrigin() != origin) return@launch
                    if (target != null && target.optBoolean("disabled", false) == enabled) {
                        target.put("disabled", !enabled)
                        check(ai.antigem.data.daemon.IdeApiClient.saveMcpConfig(config.toString(2))) {
                            "无法保存 MCP 启停配置。"
                        }
                    }
                    null
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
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

    fun saveMcpServer(spec: ai.antigem.domain.model.McpServerSpec, rawJsonString: String? = null) {
        backendScope.launch {
            _isMcpLoading.value = true
            _mcpErrorMessage.value = null
            _mcpStatusMessage.value = null
            try {
                val origin = readOrigin()
                val rawConfig = ai.antigem.data.daemon.IdeApiClient.getMcpConfig()
                    ?: error("无法读取原生 MCP 配置。")
                val json = org.json.JSONObject(rawConfig)
                val serversObj = json.optJSONObject("mcpServers") ?: org.json.JSONObject().also { json.put("mcpServers", it) }

                val serverObj: org.json.JSONObject = if (!rawJsonString.isNullOrBlank()) {
                    org.json.JSONObject(rawJsonString)
                } else {
                    org.json.JSONObject().apply {
                        if (spec.serverUrl.isNotBlank()) {
                            put("serverUrl", spec.serverUrl)
                            if (spec.headers.isNotEmpty()) {
                                val hObj = org.json.JSONObject()
                                spec.headers.forEach { (k, v) -> hObj.put(k, v) }
                                put("headers", hObj)
                            }
                        } else {
                            put("command", spec.command)
                            if (spec.args.isNotEmpty()) {
                                val argsArr = org.json.JSONArray()
                                spec.args.forEach { argsArr.put(it) }
                                put("args", argsArr)
                            }
                            if (spec.cwd.isNotBlank()) {
                                put("cwd", spec.cwd)
                            }
                            val envMap = spec.env.toMutableMap()
                            processEnvironmentDefaults().forEach { (key, value) -> envMap.putIfAbsent(key, value) }
                            if (envMap.isNotEmpty()) {
                                val envObj = org.json.JSONObject()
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
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                Log.e("ChatViewModel", "saveMcpServer error: ${e.message}", e)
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
                val origin = readOrigin()
                val rawConfig = ai.antigem.data.daemon.IdeApiClient.getMcpConfig()
                    ?: error("无法读取原生 MCP 配置。")
                val json = org.json.JSONObject(rawConfig)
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
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                Log.e("ChatViewModel", "deleteMcpServer error: ${e.message}", e)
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
                    Log.w("ChatViewModel", "loadAvailableCascadePlugins error: $err")
                }
            } catch (e: Exception) {
                _cascadePluginsError.value = e.message ?: "加载官方 MCP 目录失败。"
                Log.e("ChatViewModel", "loadAvailableCascadePlugins failed: ${e.message}", e)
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

}
