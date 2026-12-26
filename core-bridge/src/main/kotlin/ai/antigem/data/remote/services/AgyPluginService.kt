package ai.antigem.data.remote.services

import android.util.Log
import ai.antigem.data.daemon.IdeApiClient
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.dto.*
import exa.language_server_pb.DeletePluginRequest
import exa.language_server_pb.DownloadBuildWithGooglePluginRequest
import exa.language_server_pb.GetAllSkillsRequest
import exa.language_server_pb.GetAvailableCascadePluginsRequest
import exa.language_server_pb.GetBuildWithGooglePluginsRequest
import exa.language_server_pb.Metadata
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Service for Google Plugins, Cascade Marketplace, Skills, and MCP auto-configuration.
 * Uses typed Square Wire AgyLanguageService gRPC client.
 */
class AgyPluginService(
    private val mcpService: AgyMcpService = AgyMcpService.instance
) {
    companion object {
        private const val TAG = "AgyPluginService"
        val instance by lazy { AgyPluginService() }
    }

    /**
     * Queries available Cascade plugins & MCP packages.
     */
    suspend fun getAvailableCascadePlugins(
        os: String = "linux",
        searchQuery: String = "",
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<List<AvailableCascadePluginDto>> = withContext(Dispatchers.IO) {
        val req = GetAvailableCascadePluginsRequest(
            os = os,
            search_query = searchQuery,
            metadata = Metadata()
        )
        withAgyHubAccount(hubUrl) { it.GetAvailableCascadePlugins().execute(req) }.map { res ->
            res.plugins.map { p ->
                val localDto = p.local?.let { loc ->
                    CascadePluginLocalDto(
                        commands = loc.commands.mapValues { (_, cmdVal) ->
                            CascadePluginCommandWrapperDto(
                                template = cmdVal.template?.let { t ->
                                    CascadePluginCommandTemplateDto(
                                        command = t.command,
                                        args = t.args,
                                        env = t.env
                                    )
                                }
                            )
                        }
                    )
                }

                val remoteDto = p.remote?.let { rem ->
                    CascadePluginRemoteDto(
                        template = rem.template?.let { t ->
                            CascadePluginRemoteTemplateDto(
                                serverUrl = t.server_url,
                                authProviderType = t.auth_provider_type
                            )
                        }
                    )
                }

                AvailableCascadePluginDto(
                    id = p.id,
                    title = p.title,
                    description = p.description,
                    link = p.link,
                    readme = p.readme,
                    trustLevel = p.trust_level,
                    local = localDto,
                    remote = remoteDto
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
            val initialAccount = ai.antigem.data.remote.AgyAccounts.executionGeneration
            val initialStatus = ai.antigem.data.local.LocalServerManager.agyHubPreviewStatus.value
            val initialRust = ai.antigem.data.local.LocalServerManager.ownsAgyHub()
            val initialBinding = ai.antigem.data.local.LocalServerManager.currentAgyHubRpcBinding()
            fun verify() {
                val current = ai.antigem.data.local.LocalServerManager.agyHubPreviewStatus.value
                check(stillCurrent() && !AuthPreferences.isRemoteEndpoint() && hubUrl == initialHub && AuthPreferences.currentHubUrl == initialHub &&
                    AuthPreferences.currentBridgeHttpUrl == initialBridge &&
                    ai.antigem.data.remote.AgyAccounts.executionGeneration == initialAccount &&
                    current.accountRevision == initialStatus.accountRevision &&
                    current.hostGeneration == initialStatus.hostGeneration &&
                    current.generation == initialStatus.generation &&
                    ai.antigem.data.local.LocalServerManager.ownsAgyHub() == initialRust &&
                    (!initialRust || (initialBinding != null &&
                        ai.antigem.data.local.LocalServerManager.isCurrentAgyHubRpcBinding(initialBinding)))) {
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
        val req = GetBuildWithGooglePluginsRequest()
        withAgyHubAccount(hubUrl) { it.GetBuildWithGooglePlugins().execute(req) }.map { res ->
            res.plugins.map { item ->
                val pluginDto = item.plugin?.let { p ->
                    val localDto = p.local?.let { loc ->
                        PluginLocalConfigDto(
                            commands = loc.commands.mapValues { (_, cmdVal) ->
                                PluginCommandSpecDto(
                                    commandTemplate = cmdVal.command_template?.let { t ->
                                        PluginCommandTemplateDto(
                                            command = t.command,
                                            args = t.args,
                                            env = t.env
                                        )
                                    },
                                    variables = cmdVal.variables.map { v ->
                                        PluginConfigVariableDto(
                                            name = v.name,
                                            title = v.title,
                                            description = v.description
                                        )
                                    }
                                )
                            }
                        )
                    }

                    val remoteDto = p.remote?.let { rem ->
                        PluginRemoteConfigDto(
                            remoteTemplate = rem.remote_template?.let { t ->
                                PluginRemoteTemplateDto(serverUrl = t.server_url)
                            }
                        )
                    }

                    BuildWithGooglePluginDto(
                        name = p.name,
                        uid = p.uid,
                        description = p.description,
                        trustLevel = p.trust_level,
                        local = localDto,
                        remote = remoteDto
                    )
                }

                BuildWithGooglePluginItemDto(
                    plugin = pluginDto,
                    gstatic = item.gstatic?.let { GstaticLinkDto(link = it.link) },
                    versionShas = item.version_shas,
                    visibility = item.visibility.name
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
        val req = DownloadBuildWithGooglePluginRequest(plugin_id = pluginId)
        withAgyHubAccount(hubUrl) { client ->
            val origin = AgyHubPinnedOperation.capture()
            val res = client.DownloadBuildWithGooglePlugin().execute(req)
            check(res.success) { res.message.ifBlank { "Download failed" } }
            // The mutation is already confirmed; refresh is a separate native
            // read/refresh concern, never repeat the installation or deletion.
            val refresh = mcpService.refreshMcpServers(hubUrl, stillCurrent = { origin.verifyWorkspaceScope(); true })
            if (refresh.isSuccess) res.message.ifBlank { "Plugin installed successfully" }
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
        val req = DeletePluginRequest(plugin_id = pluginId)
        withAgyHubAccount(hubUrl) { client ->
            val origin = AgyHubPinnedOperation.capture()
            val res = client.DeletePlugin().execute(req)
            check(res.success) { res.message.ifBlank { "Delete failed" } }
            // The mutation is already confirmed; refresh is a separate native
            // read/refresh concern, never repeat the installation or deletion.
            val refresh = mcpService.refreshMcpServers(hubUrl, stillCurrent = { origin.verifyWorkspaceScope(); true })
            if (refresh.isSuccess) res.message.ifBlank { "Plugin deleted successfully" }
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
        val req = GetAllSkillsRequest(workspace_uris = workspaceUris)
        withAgyHubAccount(hubUrl) { it.GetAllSkills().execute(req) }.map { res ->
            val list = res.skills.map { s ->
                SkillDefinitionDto(
                    path = s.path,
                    name = s.name,
                    displayName = s.display_name.ifBlank { s.name },
                    description = s.description,
                    content = s.content,
                    isBuiltin = s.is_builtin,
                    pluginName = s.plugin_name.takeIf { it.isNotBlank() },
                    logo = s.logo.takeIf { it.isNotBlank() },
                    baseDir = s.base_dir,
                    discoveredIn = s.discovered_in,
                    discoveryCategory = s.discovery_category.name
                )
            }

            list
        }
    }
}
