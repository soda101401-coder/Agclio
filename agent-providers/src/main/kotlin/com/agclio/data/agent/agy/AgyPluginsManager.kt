package com.agclio.data.agent.agy

import com.agclio.data.agent.ChatSessionStore
import com.agclio.data.remote.AgyHubClient
import com.agclio.data.remote.dto.BuildWithGooglePluginItemDto
import com.agclio.data.remote.dto.InstalledPluginDto
import com.agclio.data.remote.dto.SkillDefinitionDto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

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
                        val chat = _currentConversation.value?.takeIf {
                            it.agent == com.agclio.domain.model.AgentKind.AGY && it.acpProvider == null
                        }
                        val currentWs = if (origin.runtimeId == null) {
                            com.agclio.data.daemon.IdeDaemonManager.activeProject.value?.path ?: chat?.workspaceUri.orEmpty()
                        } else if (chat?.isCloud == true) "" else
                            chat?.workspaceUri?.takeIf(String::isNotBlank) ?: mcpManager.defaultWorkspaceForOrigin(origin).orEmpty()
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
        _isInstalledPluginsLoading.value = true
        installedPluginsJob = backendScope.launch {
            try {
                val res = agyHubClient.getAllPlugins(origin.hub)
                currentCoroutineContext().ensureActive()
                if (mcpManager.readOrigin() != origin) return@launch
                if (res.isSuccess) {
                    installedOrigin = origin
                    _installedPlugins.value = res.getOrDefault(emptyList())
                } else {
                    _pluginActionErrorMessage.value = "加载插件失败：${res.exceptionOrNull()?.message}"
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
                    if (res.getOrThrow().reloadConfirmed) _pluginActionStatusMessage.value = "已成功安装 $pluginName！"
                    else _pluginActionErrorMessage.value = "插件已安装，但原生 MCP 刷新未确认。请刷新核对，不要重复安装。"
                    if (origin != readOrigin()) return@launch
                    loadAllInstalledPlugins()
                    loadAllSkills()
                    loadMcpServers()
                    // the plugin's skills join (or leave) the "/" menu
                    com.agclio.data.remote.SlashCommandsCache.refresh()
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
                    if (res.getOrThrow().reloadConfirmed) _pluginActionStatusMessage.value = "已成功卸载 $pluginName。"
                    else _pluginActionErrorMessage.value = "插件已删除，但原生 MCP 刷新未确认。请刷新核对，不要重复删除。"
                    if (origin != readOrigin()) return@launch
                    loadAllInstalledPlugins()
                    loadAllSkills()
                    loadMcpServers()
                    // the plugin's skills join (or leave) the "/" menu
                    com.agclio.data.remote.SlashCommandsCache.refresh()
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
}
