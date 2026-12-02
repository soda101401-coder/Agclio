package ai.antigem.data.agent.agy

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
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

/** Antigravity skills, installed plugins and the Google plugins catalog. Moved out of ChatViewModel unchanged. */
class AgyPluginsManager(
    private val backendScope: CoroutineScope,
    private val agyHubClient: AgyHubClient,
    private val store: ChatSessionStore,
    private val mcpManager: AgyMcpManager
) {

    private val _currentConversation = store.currentConversation

    private fun loadMcpServers() = mcpManager.loadMcpServers()

    private val _allSkills = MutableStateFlow<List<ai.antigem.data.remote.dto.SkillDefinitionDto>>(emptyList())
    val allSkills: StateFlow<List<ai.antigem.data.remote.dto.SkillDefinitionDto>> = _allSkills.asStateFlow()

    private val _isSkillsLoading = MutableStateFlow(false)
    val isSkillsLoading: StateFlow<Boolean> = _isSkillsLoading.asStateFlow()

    private val _skillsFilterScope = MutableStateFlow("GLOBAL") // "GLOBAL", "WORKSPACE", "ALL"
    val skillsFilterScope: StateFlow<String> = _skillsFilterScope.asStateFlow()

    private val _installedPlugins = MutableStateFlow<List<ai.antigem.data.remote.dto.InstalledPluginDto>>(emptyList())
    val installedPlugins: StateFlow<List<ai.antigem.data.remote.dto.InstalledPluginDto>> = _installedPlugins.asStateFlow()

    private val _isInstalledPluginsLoading = MutableStateFlow(false)
    val isInstalledPluginsLoading: StateFlow<Boolean> = _isInstalledPluginsLoading.asStateFlow()

    private val _googlePluginsCatalog = MutableStateFlow<List<ai.antigem.data.remote.dto.BuildWithGooglePluginItemDto>>(emptyList())
    val googlePluginsCatalog: StateFlow<List<ai.antigem.data.remote.dto.BuildWithGooglePluginItemDto>> = _googlePluginsCatalog.asStateFlow()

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
                        skills = skills.filter { it.isBuiltin || it.discoveryCategory == "DISCOVERY_CATEGORY_BUILTIN" || it.discoveryCategory == "DISCOVERY_CATEGORY_GLOBAL" || it.discoveryCategory == "DISCOVERY_CATEGORY_INSTALLED" }
                    } else if (scope == "WORKSPACE") {
                        skills = skills.filter { it.discoveryCategory == "DISCOVERY_CATEGORY_WORKSPACE" || it.scope?.workspaceScope != null }
                    }
                    _allSkills.value = skills
                } else {
                    _pluginActionErrorMessage.value = "加载技能失败：${res.exceptionOrNull()?.message}"
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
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
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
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
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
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

}
