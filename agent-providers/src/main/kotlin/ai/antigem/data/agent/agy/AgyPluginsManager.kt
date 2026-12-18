package ai.antigem.data.agent.agy

import ai.antigem.data.agent.ChatSessionStore
import ai.antigem.data.remote.AgyHubClient
import ai.antigem.data.remote.dto.BuildWithGooglePluginItemDto
import ai.antigem.data.remote.dto.InstalledPluginDto
import ai.antigem.data.remote.dto.InstalledSkillDto
import ai.antigem.data.remote.dto.SkillDefinitionDto
import ai.antigem.data.remote.services.withAgyHubAccount
import exa.language_server_pb.GetAllPluginsRequest
import exa.language_server_pb.ReadFileRequest
import exa.language_server_pb.RefreshMcpServersRequest
import exa.language_server_pb.WriteFileRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okio.ByteString.Companion.encodeUtf8
import org.json.JSONObject

/** Hub-reported enablement and admin-block state for an installed plugin. */
data class HubPluginState(
    val name: String,
    val displayName: String,
    val path: String,
    val enabled: Boolean,
    val disabledByAdmin: Boolean = false,
    val disabledReason: String? = null,
    val isBuiltin: Boolean = false,
    val isGlobal: Boolean = false
)

/** Antigravity skills, installed plugins and the Google plugins catalog. */
class AgyPluginsManager(
    private val backendScope: CoroutineScope,
    private val agyHubClient: AgyHubClient,
    private val store: ChatSessionStore,
    private val mcpManager: AgyMcpManager
) {

    private val _currentConversation = store.currentConversation

    private fun loadMcpServers() = mcpManager.loadMcpServers()

    private val _allSkills = MutableStateFlow<List<SkillDefinitionDto>>(emptyList())
    val allSkills: StateFlow<List<SkillDefinitionDto>> = _allSkills.asStateFlow()

    private val _isSkillsLoading = MutableStateFlow(false)
    val isSkillsLoading: StateFlow<Boolean> = _isSkillsLoading.asStateFlow()

    private val _skillsFilterScope = MutableStateFlow("GLOBAL") // "GLOBAL", "WORKSPACE", "ALL"
    val skillsFilterScope: StateFlow<String> = _skillsFilterScope.asStateFlow()

    private val _installedPlugins = MutableStateFlow<List<InstalledPluginDto>>(emptyList())
    val installedPlugins: StateFlow<List<InstalledPluginDto>> = _installedPlugins.asStateFlow()

    private val _pluginStates = MutableStateFlow<Map<String, HubPluginState>>(emptyMap())
    val pluginStates: StateFlow<Map<String, HubPluginState>> = _pluginStates.asStateFlow()

    private val _isInstalledPluginsLoading = MutableStateFlow(false)
    val isInstalledPluginsLoading: StateFlow<Boolean> = _isInstalledPluginsLoading.asStateFlow()

    private val _googlePluginsCatalog = MutableStateFlow<List<BuildWithGooglePluginItemDto>>(emptyList())
    val googlePluginsCatalog: StateFlow<List<BuildWithGooglePluginItemDto>> = _googlePluginsCatalog.asStateFlow()

    private val _isGooglePluginsLoading = MutableStateFlow(false)
    val isGooglePluginsLoading: StateFlow<Boolean> = _isGooglePluginsLoading.asStateFlow()

    private val _installingGooglePluginId = MutableStateFlow<String?>(null)
    val installingGooglePluginId: StateFlow<String?> = _installingGooglePluginId.asStateFlow()

    private val _deletingPluginId = MutableStateFlow<String?>(null)
    val deletingPluginId: StateFlow<String?> = _deletingPluginId.asStateFlow()

    private val _togglingPluginId = MutableStateFlow<String?>(null)
    val togglingPluginId: StateFlow<String?> = _togglingPluginId.asStateFlow()

    private val _pluginActionStatusMessage = MutableStateFlow<String?>(null)
    val pluginActionStatusMessage: StateFlow<String?> = _pluginActionStatusMessage.asStateFlow()

    private val _pluginActionErrorMessage = MutableStateFlow<String?>(null)
    val pluginActionErrorMessage: StateFlow<String?> = _pluginActionErrorMessage.asStateFlow()

    fun clearPluginActionStatus() {
        _pluginActionStatusMessage.value = null
        _pluginActionErrorMessage.value = null
    }

    fun setSkillsFilterScope(scope: String) {
        _skillsFilterScope.value = scope
        loadAllSkills(scope)
    }

    fun isPluginEnabled(pluginId: String): Boolean =
        _pluginStates.value[pluginId]?.let { it.enabled && !it.disabledByAdmin } ?: true

    fun isPluginDisabledByAdmin(pluginId: String): Boolean =
        _pluginStates.value[pluginId]?.disabledByAdmin == true

    private var skillsJob: Job? = null
    private var installedPluginsJob: Job? = null
    private var catalogJob: Job? = null
    private var installedOrigin: AgyMcpManager.ReadOrigin? = null
    private var catalogOrigin: AgyMcpManager.ReadOrigin? = null

    fun readOrigin() = mcpManager.readOrigin()

    fun loadAllSkills(scope: String = _skillsFilterScope.value) {
        val origin = mcpManager.readOrigin()
        skillsJob?.cancel()
        _allSkills.value = emptyList()
        _isSkillsLoading.value = true
        skillsJob = backendScope.launch {
            try {
                val workspaceUris: List<String> = when (scope) {
                    "WORKSPACE", "ALL" -> {
                        val currentWs = ai.antigem.data.daemon.IdeDaemonManager.activeProject.value?.path
                            ?: _currentConversation.value?.workspaceUri
                            ?: ""
                        if (currentWs.isNotBlank()) {
                            listOf(if (currentWs.startsWith("file://")) currentWs else "file://$currentWs")
                        } else emptyList()
                    }
                    else -> emptyList() // "GLOBAL" default
                }
                val res = agyHubClient.getAllSkills(workspaceUris, origin.hub)
                currentCoroutineContext().ensureActive()
                if (mcpManager.readOrigin() != origin) return@launch
                if (res.isSuccess) {
                    var skills = res.getOrDefault(emptyList())
                    if (scope == "GLOBAL") {
                        skills = skills.filter {
                            it.isBuiltin ||
                                it.discoveryCategory == "DISCOVERY_CATEGORY_BUILTIN" ||
                                it.discoveryCategory == "DISCOVERY_CATEGORY_GLOBAL" ||
                                it.discoveryCategory == "DISCOVERY_CATEGORY_INSTALLED"
                        }
                    } else if (scope == "WORKSPACE") {
                        skills = skills.filter {
                            it.discoveryCategory == "DISCOVERY_CATEGORY_WORKSPACE" ||
                                it.scope?.workspaceScope != null
                        }
                    }
                    _allSkills.value = skills
                } else {
                    _pluginActionErrorMessage.value = "加载技能失败：${res.exceptionOrNull()?.message}"
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                if (mcpManager.readOrigin() == origin) _pluginActionErrorMessage.value = e.message
            } finally {
                if (currentCoroutineContext().isActive) _isSkillsLoading.value = false
            }
        }
    }

    fun loadAllInstalledPlugins() {
        val origin = mcpManager.readOrigin()
        installedPluginsJob?.cancel()
        installedOrigin = null
        _installedPlugins.value = emptyList()
        _pluginStates.value = emptyMap()
        _isInstalledPluginsLoading.value = true
        installedPluginsJob = backendScope.launch {
            try {
                val protoRes = withAgyHubAccount(origin.hub) { client ->
                    client.GetAllPlugins().execute(GetAllPluginsRequest()).plugins
                }
                currentCoroutineContext().ensureActive()
                if (mcpManager.readOrigin() != origin) return@launch
                if (protoRes.isSuccess) {
                    val plugins = protoRes.getOrDefault(emptyList())
                    installedOrigin = origin
                    _installedPlugins.value = plugins.map { p ->
                        InstalledPluginDto(
                            name = p.name,
                            displayName = p.display_name.ifBlank { p.name },
                            description = p.description,
                            version = p.version,
                            logo = p.logo,
                            path = p.path,
                            isGlobal = p.is_global,
                            skills = p.skills.map { s ->
                                InstalledSkillDto(
                                    name = s.name,
                                    description = s.description,
                                    path = s.path,
                                    content = s.content,
                                    baseDir = s.base_dir
                                )
                            }
                        )
                    }
                    _pluginStates.value = plugins.associate { p ->
                        p.name to HubPluginState(
                            name = p.name,
                            displayName = p.display_name.ifBlank { p.name },
                            path = p.path,
                            enabled = !p.disabled && !p.force_disabled,
                            disabledByAdmin = p.force_disabled,
                            disabledReason = p.disabled_reason.takeIf { it.isNotBlank() },
                            isBuiltin = p.is_builtin,
                            isGlobal = p.is_global
                        )
                    }
                } else {
                    val fallbackRes = agyHubClient.getAllPlugins(origin.hub)
                    currentCoroutineContext().ensureActive()
                    if (mcpManager.readOrigin() != origin) return@launch
                    if (fallbackRes.isSuccess) {
                        val list = fallbackRes.getOrDefault(emptyList())
                        installedOrigin = origin
                        _installedPlugins.value = list
                        _pluginStates.value = list.associate { p ->
                            p.name to HubPluginState(
                                name = p.name,
                                displayName = p.displayName.ifBlank { p.name },
                                path = p.path,
                                enabled = true,
                                isGlobal = p.isGlobal
                            )
                        }
                    } else {
                        _pluginActionErrorMessage.value = "加载插件失败：${fallbackRes.exceptionOrNull()?.message}"
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                if (mcpManager.readOrigin() == origin) _pluginActionErrorMessage.value = e.message
            } finally {
                if (currentCoroutineContext().isActive) _isInstalledPluginsLoading.value = false
            }
        }
    }

    fun enablePlugin(pluginId: String, pluginName: String = pluginId) =
        setPluginEnabled(pluginId, enabled = true, pluginName = pluginName)

    fun disablePlugin(pluginId: String, pluginName: String = pluginId) =
        setPluginEnabled(pluginId, enabled = false, pluginName = pluginName)

    /**
     * Enables or disables a Hub-managed plugin by persisting `"disabled"` in `<pluginPath>/config.json`
     * (preserving existing user config fields) and refreshing Hub MCP servers, plugins, and skills.
     */
    fun setPluginEnabled(pluginId: String, enabled: Boolean, pluginName: String = pluginId) {
        val origin = installedOrigin?.takeIf { it == readOrigin() } ?: run {
            loadAllInstalledPlugins()
            return
        }
        val state = _pluginStates.value[pluginId]
        if (state?.disabledByAdmin == true) {
            val reason = state.disabledReason?.let { "：$it" }.orEmpty()
            _pluginActionErrorMessage.value = "“$pluginName”已被管理员停用，无法更改状态$reason。"
            return
        }
        val pluginPath = state?.path?.takeIf { it.isNotBlank() }
            ?: _installedPlugins.value.find { it.name == pluginId }?.path?.takeIf { it.isNotBlank() }
        if (pluginPath == null) {
            _pluginActionErrorMessage.value = "未找到插件“$pluginName”的安装路径，请刷新后重试。"
            return
        }
        backendScope.launch {
            _togglingPluginId.value = pluginId
            _pluginActionErrorMessage.value = null
            _pluginActionStatusMessage.value = null
            try {
                if (origin != readOrigin()) return@launch
                val configUri = buildPluginConfigUri(pluginPath)
                val res = withAgyHubAccount(origin.hub) { client ->
                    val existingJson = runCatching {
                        val readResp = client.ReadFile().execute(ReadFileRequest(uri = configUri))
                        val raw = readResp.content.utf8().removePrefix("\uFEFF").trim()
                        if (raw.startsWith("{")) JSONObject(raw) else JSONObject()
                    }.getOrElse { JSONObject() }
                    existingJson.put("disabled", !enabled)
                    client.WriteFile().execute(
                        WriteFileRequest(
                            uri = configUri,
                            content = (existingJson.toString(2) + "\n").encodeUtf8(),
                            overwrite = true
                        )
                    )
                    client.RefreshMcpServers().execute(RefreshMcpServersRequest())
                    Unit
                }
                if (origin != readOrigin()) return@launch
                if (res.isSuccess) {
                    _pluginActionStatusMessage.value = if (enabled) "已启用 $pluginName。" else "已停用 $pluginName。"
                    delay(400)
                    if (origin != readOrigin()) return@launch
                    loadAllInstalledPlugins()
                    loadAllSkills()
                    loadMcpServers()
                    ai.antigem.data.remote.SlashCommandsCache.refresh()
                } else {
                    _pluginActionErrorMessage.value = res.exceptionOrNull()?.message
                        ?: if (enabled) "启用 $pluginName 失败。" else "停用 $pluginName 失败。"
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                if (origin == readOrigin()) _pluginActionErrorMessage.value = e.message
            } finally {
                if (_togglingPluginId.value == pluginId) _togglingPluginId.value = null
            }
        }
    }

    fun loadGooglePluginsCatalog() {
        val origin = mcpManager.readOrigin()
        catalogJob?.cancel()
        catalogOrigin = null
        _googlePluginsCatalog.value = emptyList()
        _isGooglePluginsLoading.value = true
        catalogJob = backendScope.launch {
            try {
                val res = agyHubClient.getBuildWithGooglePlugins(origin.hub)
                currentCoroutineContext().ensureActive()
                if (mcpManager.readOrigin() != origin) return@launch
                if (res.isSuccess) {
                    catalogOrigin = origin
                    _googlePluginsCatalog.value = res.getOrDefault(emptyList())
                } else {
                    _pluginActionErrorMessage.value = "加载 Google 插件失败：${res.exceptionOrNull()?.message}"
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                if (mcpManager.readOrigin() == origin) _pluginActionErrorMessage.value = e.message
            } finally {
                if (currentCoroutineContext().isActive) _isGooglePluginsLoading.value = false
            }
        }
    }

    fun installGooglePlugin(pluginId: String, pluginName: String = pluginId) {
        val origin = catalogOrigin?.takeIf { it == readOrigin() } ?: run {
            loadGooglePluginsCatalog()
            return
        }
        backendScope.launch {
            _installingGooglePluginId.value = pluginId
            _pluginActionErrorMessage.value = null
            _pluginActionStatusMessage.value = null
            try {
                if (origin != readOrigin()) return@launch
                val res = agyHubClient.downloadBuildWithGooglePlugin(pluginId, origin.hub)
                if (origin != readOrigin()) return@launch
                if (res.isSuccess) {
                    _pluginActionStatusMessage.value = "已成功安装 $pluginName！"
                    delay(400)
                    if (origin != readOrigin()) return@launch
                    loadAllInstalledPlugins()
                    loadAllSkills()
                    loadMcpServers()
                    // the plugin's skills join (or leave) the "/" menu
                    ai.antigem.data.remote.SlashCommandsCache.refresh()
                } else {
                    _pluginActionErrorMessage.value = res.exceptionOrNull()?.message ?: "Failed to install $pluginName"
                }
            } catch (e: Exception) {
                _pluginActionErrorMessage.value = e.message
            } finally {
                _installingGooglePluginId.value = null
            }
        }
    }

    fun deleteInstalledPlugin(pluginId: String, pluginName: String = pluginId) {
        val origin = installedOrigin?.takeIf { it == readOrigin() } ?: run {
            loadAllInstalledPlugins()
            return
        }
        backendScope.launch {
            _deletingPluginId.value = pluginId
            _pluginActionErrorMessage.value = null
            _pluginActionStatusMessage.value = null
            try {
                if (origin != readOrigin()) return@launch
                val res = agyHubClient.deletePlugin(pluginId, origin.hub)
                if (origin != readOrigin()) return@launch
                if (res.isSuccess) {
                    _pluginActionStatusMessage.value = "已成功卸载 $pluginName。"
                    delay(400)
                    if (origin != readOrigin()) return@launch
                    loadAllInstalledPlugins()
                    loadAllSkills()
                    loadMcpServers()
                    // the plugin's skills join (or leave) the "/" menu
                    ai.antigem.data.remote.SlashCommandsCache.refresh()
                } else {
                    _pluginActionErrorMessage.value = res.exceptionOrNull()?.message ?: "Failed to delete $pluginName"
                }
            } catch (e: Exception) {
                _pluginActionErrorMessage.value = e.message
            } finally {
                _deletingPluginId.value = null
            }
        }
    }

    companion object {
        private fun buildPluginConfigUri(pluginPath: String): String {
            val trimmed = pluginPath.trim().trimEnd('/')
            val baseUri = if (trimmed.startsWith("file://")) trimmed else "file://$trimmed"
            return "$baseUri/config.json"
        }
    }
}
