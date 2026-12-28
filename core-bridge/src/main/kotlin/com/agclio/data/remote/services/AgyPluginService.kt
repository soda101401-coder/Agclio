package com.agclio.data.remote.services

import android.util.Log
import com.agclio.data.daemon.IdeApiClient
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.remote.dto.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Service for Google Plugins, Cascade Marketplace, Skills, and MCP auto-configuration.
 * Uses framed gRPC-Web JSON transport without generated protobuf stubs.
 */
class AgyPluginService(
    private val mcpService: AgyMcpService = AgyMcpService.instance
) {
    companion object {
        private const val TAG = "AgyPluginService"
        val instance by lazy { AgyPluginService() }

        private val VISIBILITY_BY_NUMBER = mapOf(
            0 to "VISIBILITY_UNSPECIFIED",
            1 to "PUBLIC",
            2 to "GOOGLE_INTERNAL",
        )

        private val DISCOVERY_CATEGORY_BY_NUMBER = mapOf(
            0 to "DISCOVERY_CATEGORY_UNSPECIFIED",
            1 to "DISCOVERY_CATEGORY_BUILTIN",
            2 to "DISCOVERY_CATEGORY_INSTALLED",
            3 to "DISCOVERY_CATEGORY_GOOGLE3",
            4 to "DISCOVERY_CATEGORY_CONFIG",
            5 to "DISCOVERY_CATEGORY_WORKSPACE",
        )
    }

    /**
     * Queries available Cascade plugins & MCP packages.
     */
    suspend fun getAvailableCascadePlugins(
        os: String = "linux",
        searchQuery: String = "",
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<List<AvailableCascadePluginDto>> = withContext(Dispatchers.IO) {
        val req = JSONObject()
            .put("metadata", JSONObject())
            .put("os", os)
            .put("searchQuery", searchQuery)
        withAgyHubJsonAccount(hubUrl) { client ->
            val res = client.unary("GetAvailableCascadePlugins", req, requireBody = true)
            res.optJSONArray("plugins").mapObjects { p ->
                val localDto = p.optJSONObject("local")?.let { loc ->
                    val commandsObj = loc.optJSONObject("commands")
                    val commands = LinkedHashMap<String, CascadePluginCommandWrapperDto>()
                    if (commandsObj != null) {
                        val keys = commandsObj.keys()
                        while (keys.hasNext()) {
                            val key = keys.next()
                            val cmdVal = commandsObj.optJSONObject(key) ?: continue
                            val tmpl = cmdVal.optJSONObject("template")?.let { t ->
                                CascadePluginCommandTemplateDto(
                                    command = t.protoString("command"),
                                    args = t.protoStringList("args"),
                                    env = t.protoStringMap("env"),
                                )
                            }
                            commands[key] = CascadePluginCommandWrapperDto(template = tmpl)
                        }
                    }
                    CascadePluginLocalDto(commands = commands)
                }

                val remoteDto = p.optJSONObject("remote")?.let { rem ->
                    CascadePluginRemoteDto(
                        template = rem.optJSONObject("template")?.let { t ->
                            CascadePluginRemoteTemplateDto(
                                serverUrl = t.protoString("serverUrl"),
                                authProviderType = t.protoString("authProviderType"),
                            )
                        }
                    )
                }

                AvailableCascadePluginDto(
                    id = p.protoString("id"),
                    title = p.protoString("title"),
                    description = p.protoString("description"),
                    link = p.protoString("link"),
                    readme = p.protoString("readme"),
                    trustLevel = p.protoString("trustLevel"),
                    local = localDto,
                    remote = remoteDto,
                )
            }
        }
    }

    /**
     * Lists all installed native AGY plugins and their bundled skills.
     */
    suspend fun getAllPlugins(
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<List<InstalledPluginDto>> = withContext(Dispatchers.IO) {
        withAgyHubJsonAccount(hubUrl) { client ->
            val res = client.unary("GetAllPlugins", JSONObject(), requireBody = true)
            res.optJSONArray("plugins").mapObjects { p ->
                val name = p.protoString("name")
                InstalledPluginDto(
                    name = name,
                    displayName = p.protoString("displayName").ifBlank { name },
                    description = p.protoString("description"),
                    version = p.protoString("version"),
                    logo = p.protoString("logo"),
                    path = p.protoString("path"),
                    isGlobal = p.protoBool("isGlobal"),
                    skills = p.optJSONArray("skills").mapObjects { s ->
                        InstalledSkillDto(
                            name = s.protoString("name"),
                            description = s.protoString("description"),
                            path = s.protoString("path"),
                            content = s.protoString("content"),
                            baseDir = s.protoString("baseDir"),
                        )
                    },
                )
            }
        }
    }

    /**
     * Applies a Cascade server definition through the selected native MCP configuration
     * service and then asks the same Hub to reload it.
     */
    suspend fun installCascadePlugin(
        plugin: AvailableCascadePluginDto,
        hubUrl: String = AuthPreferences.currentHubUrl,
        processEnvironmentDefaults: Map<String, String> = emptyMap(),
        stillCurrent: () -> Boolean
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val initialHub = AuthPreferences.currentHubUrl
            val initialBridge = AuthPreferences.currentBridgeHttpUrl
            val initialAccount = com.agclio.data.remote.AgyAccounts.executionGeneration
            val initialStatus = com.agclio.data.local.LocalServerManager.agyHubPreviewStatus.value
            val initialRust = com.agclio.data.local.LocalServerManager.ownsAgyHub()
            val initialBinding = com.agclio.data.local.LocalServerManager.currentAgyHubRpcBinding()
            fun verify() {
                val current = com.agclio.data.local.LocalServerManager.agyHubPreviewStatus.value
                check(stillCurrent() && !AuthPreferences.isRemoteEndpoint() && hubUrl == initialHub && AuthPreferences.currentHubUrl == initialHub &&
                    AuthPreferences.currentBridgeHttpUrl == initialBridge &&
                    com.agclio.data.remote.AgyAccounts.executionGeneration == initialAccount &&
                    current.accountRevision == initialStatus.accountRevision &&
                    current.hostGeneration == initialStatus.hostGeneration &&
                    current.generation == initialStatus.generation &&
                    com.agclio.data.local.LocalServerManager.ownsAgyHub() == initialRust &&
                    (!initialRust || (initialBinding != null &&
                        com.agclio.data.local.LocalServerManager.isCurrentAgyHubRpcBinding(initialBinding)))) {
                    "Hub 连接或账户已变化，请重新读取配置。"
                }
            }
            verify()
            val currentJson = checkNotNull(IdeApiClient.getMcpConfig()) { "无法确认原生 MCP 配置。" }
            verify()
            val rootObj = JSONObject(currentJson)
            val mcpServersObj = rootObj.optJSONObject("mcpServers") ?: JSONObject().also { rootObj.put("mcpServers", it) }

            val serverKey = plugin.id.ifBlank { plugin.title.lowercase().replace("\\s+".toRegex(), "-") }

            val serverSpecObj = JSONObject()
            val localPlugin = plugin.local
            val remoteTemplate = plugin.remote?.template
            if (localPlugin != null && localPlugin.commands.isNotEmpty()) {
                val cmdEntry = localPlugin.commands.values.firstOrNull()?.template
                if (cmdEntry != null) {
                    serverSpecObj.put("command", cmdEntry.command)
                    val argsArr = JSONArray()
                    cmdEntry.args.forEach { argsArr.put(it) }
                    serverSpecObj.put("args", argsArr)

                    val envMap = cmdEntry.env.toMutableMap()
                    processEnvironmentDefaults.forEach { (key, value) -> envMap.putIfAbsent(key, value) }

                    if (envMap.isNotEmpty()) {
                        val envObj = JSONObject()
                        envMap.forEach { (k, v) -> envObj.put(k, v) }
                        serverSpecObj.put("env", envObj)
                    }
                }
            } else if (remoteTemplate != null) {
                serverSpecObj.put("serverUrl", remoteTemplate.serverUrl)
                if (remoteTemplate.authProviderType.isNotBlank()) {
                    serverSpecObj.put("authProviderType", remoteTemplate.authProviderType)
                }
            }

            mcpServersObj.put(serverKey, serverSpecObj)

            verify()
            check(IdeApiClient.saveMcpConfig(rootObj.toString(), expectedContent = currentJson)) { "原生 MCP 配置写入未确认，请刷新。" }
            verify()
            mcpService.refreshMcpServers(hubUrl, stillCurrent = { verify(); true }).getOrElse { failure ->
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                throw IllegalStateException("配置已保存，但原生刷新未确认，请刷新后再试。", failure)
            }
            verify()
            Result.success(Unit)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.e(TAG, "installCascadePlugin failed: ${e.javaClass.simpleName}")
            Result.failure(e)
        }
    }

    /**
     * Discovers official Google Plugins catalog.
     */
    suspend fun getBuildWithGooglePlugins(
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<List<BuildWithGooglePluginItemDto>> = withContext(Dispatchers.IO) {
        withAgyHubJsonAccount(hubUrl) { client ->
            val res = client.unary("GetBuildWithGooglePlugins", JSONObject(), requireBody = true)
            res.optJSONArray("plugins").mapObjects { item ->
                val pluginDto = item.optJSONObject("plugin")?.let { p ->
                    val localDto = p.optJSONObject("local")?.let { loc ->
                        val commandsObj = loc.optJSONObject("commands")
                        val commands = LinkedHashMap<String, PluginCommandSpecDto>()
                        if (commandsObj != null) {
                            val keys = commandsObj.keys()
                            while (keys.hasNext()) {
                                val key = keys.next()
                                val cmdVal = commandsObj.optJSONObject(key) ?: continue
                                val tmpl = cmdVal.optJSONObject("commandTemplate")?.let { t ->
                                    PluginCommandTemplateDto(
                                        command = t.protoString("command"),
                                        args = t.protoStringList("args"),
                                        env = t.protoStringMap("env"),
                                    )
                                }
                                val variables = cmdVal.optJSONArray("variables").mapObjects { v ->
                                    PluginConfigVariableDto(
                                        name = v.protoString("name"),
                                        title = v.protoString("title"),
                                        description = v.protoString("description"),
                                    )
                                }
                                commands[key] = PluginCommandSpecDto(
                                    commandTemplate = tmpl,
                                    variables = variables,
                                )
                            }
                        }
                        PluginLocalConfigDto(commands = commands)
                    }

                    val remoteDto = p.optJSONObject("remote")?.let { rem ->
                        PluginRemoteConfigDto(
                            remoteTemplate = rem.optJSONObject("remoteTemplate")?.let { t ->
                                PluginRemoteTemplateDto(serverUrl = t.protoString("serverUrl"))
                            }
                        )
                    }

                    BuildWithGooglePluginDto(
                        name = p.protoString("name"),
                        uid = p.protoString("uid"),
                        description = p.protoString("description"),
                        trustLevel = p.protoString("trustLevel"),
                        local = localDto,
                        remote = remoteDto,
                    )
                }

                BuildWithGooglePluginItemDto(
                    plugin = pluginDto,
                    gstatic = item.optJSONObject("gstatic")?.let { GstaticLinkDto(link = it.protoString("link")) },
                    versionShas = item.protoStringMap("versionShas"),
                    visibility = item.protoEnumName("visibility", VISIBILITY_BY_NUMBER, "VISIBILITY_UNSPECIFIED"),
                )
            }
        }
    }

    /**
     * Downloads and installs an official Google Plugin bundle.
     */
    suspend fun downloadBuildWithGooglePlugin(
        pluginId: String,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<String> = withContext(Dispatchers.IO) {
        val req = JSONObject().put("pluginId", pluginId)
        withAgyHubJsonAccount(hubUrl) { client ->
            val origin = AgyHubPinnedOperation.capture()
            val res = client.unary("DownloadBuildWithGooglePlugin", req, requireBody = true)
            val message = res.protoString("message")
            check(res.protoBool("success")) { message.ifBlank { "Download failed" } }
            // The mutation is already confirmed; refresh is a separate native
            // read/refresh concern, never repeat the installation or deletion.
            val refresh = mcpService.refreshMcpServers(hubUrl, stillCurrent = { origin.verifyWorkspaceScope(); true })
            if (refresh.isSuccess) message.ifBlank { "Plugin installed successfully" }
            else "插件已安装，但原生 MCP 刷新未确认。请刷新核对，不要重复安装。"
        }
    }

    /**
     * Deletes / uninstalls a plugin bundle by its pluginId.
     */
    suspend fun deletePlugin(
        pluginId: String,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<String> = withContext(Dispatchers.IO) {
        val req = JSONObject().put("pluginId", pluginId)
        withAgyHubJsonAccount(hubUrl) { client ->
            val origin = AgyHubPinnedOperation.capture()
            val res = client.unary("DeletePlugin", req, requireBody = true)
            val message = res.protoString("message")
            check(res.protoBool("success")) { message.ifBlank { "Delete failed" } }
            // The mutation is already confirmed; refresh is a separate native
            // read/refresh concern, never repeat the installation or deletion.
            val refresh = mcpService.refreshMcpServers(hubUrl, stillCurrent = { origin.verifyWorkspaceScope(); true })
            if (refresh.isSuccess) message.ifBlank { "Plugin deleted successfully" }
            else "插件已删除，但原生 MCP 刷新未确认。请刷新核对，不要重复删除。"
        }
    }

    /**
     * Lists all skills (global or workspace-scoped).
     */
    suspend fun getAllSkills(
        workspaceUris: List<String> = emptyList(),
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<List<SkillDefinitionDto>> = withContext(Dispatchers.IO) {
        val req = JSONObject().apply {
            if (workspaceUris.isNotEmpty()) put("workspaceUris", JSONArray(workspaceUris))
        }
        withAgyHubJsonAccount(hubUrl) { client ->
            val res = client.unary("GetAllSkills", req, requireBody = true)
            res.optJSONArray("skills").mapObjects { s ->
                val name = s.protoString("name")
                SkillDefinitionDto(
                    path = s.protoString("path"),
                    name = name,
                    displayName = s.protoString("displayName").ifBlank { name },
                    description = s.protoString("description"),
                    content = s.protoString("content"),
                    isBuiltin = s.protoBool("isBuiltin"),
                    pluginName = s.protoString("pluginName").takeIf { it.isNotBlank() },
                    logo = s.protoString("logo").takeIf { it.isNotBlank() },
                    baseDir = s.protoString("baseDir"),
                    discoveredIn = s.protoString("discoveredIn"),
                    discoveryCategory = s.protoEnumName(
                        "discoveryCategory",
                        DISCOVERY_CATEGORY_BY_NUMBER,
                        "DISCOVERY_CATEGORY_UNSPECIFIED",
                    ),
                )
            }
        }
    }
}
