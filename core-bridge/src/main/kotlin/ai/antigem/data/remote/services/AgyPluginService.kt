package ai.antigem.data.remote.services

import android.util.Base64
import android.util.Log
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.dto.*
import exa.language_server_pb.DeletePluginRequest
import exa.language_server_pb.DownloadBuildWithGooglePluginRequest
import exa.language_server_pb.GetAllPluginsRequest
import exa.language_server_pb.GetAllSkillsRequest
import exa.language_server_pb.GetAvailableCascadePluginsRequest
import exa.language_server_pb.GetBuildWithGooglePluginsRequest
import exa.language_server_pb.Metadata
import exa.language_server_pb.WriteFileRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.ByteString
import okio.ByteString.Companion.decodeBase64
import org.json.JSONArray
import org.json.JSONObject

/**
 * Service for Google Plugins, Cascade Marketplace, Skills, and MCP auto-configuration.
 * Uses typed Square Wire AgyLanguageService gRPC client.
 */
class AgyPluginService(
    private val projectService: AgyProjectService = AgyProjectService.instance,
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

    private fun getCandidateConfigUris(runtimeHomePath: String?): List<String> = buildList {
        val home = runtimeHomePath?.trimEnd('/')?.takeIf { it.isNotBlank() }
        if (home != null) {
            add("file://$home/.gemini/config/mcp_config.json")
            add("file://$home/.gemini/antigravity/mcp_config.json")
        }
    }.distinct()

    /**
     * Installs an MCP / Cascade plugin by reading mcp_config.json, merging the server spec,
     * writing via dynamic WriteFile RPC or IdeApiClient, and triggering RefreshMcpServers.
     */
    suspend fun installCascadePlugin(
        plugin: AvailableCascadePluginDto,
        hubUrl: String = AuthPreferences.currentHubUrl,
        processEnvironmentDefaults: Map<String, String> = emptyMap(),
        runtimeHomePath: String? = null
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val initialHub = AuthPreferences.currentHubUrl
            val initialBridge = AuthPreferences.currentBridgeHttpUrl
            val initialAccount = ai.antigem.data.remote.AgyAccounts.executionGeneration
            val initialStatus = ai.antigem.data.local.LocalServerManager.agyHubPreviewStatus.value
            val initialRust = ai.antigem.data.local.LocalServerManager.ownsAgyHub()
            val initialBinding = ai.antigem.data.local.LocalServerManager.currentAgyHubRpcBinding()
            val useIde = !initialRust && !AuthPreferences.isRemoteEndpoint()
            fun verify() {
                val current = ai.antigem.data.local.LocalServerManager.agyHubPreviewStatus.value
                check(hubUrl == initialHub && AuthPreferences.currentHubUrl == initialHub &&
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
            val candidateUris = getCandidateConfigUris(runtimeHomePath)
            var currentJsonStr = ""
            var targetWriteUri: String? = null

            // 1. Try reading via IdeApiClient (works on local Termux / daemon)
            try {
                val ideConfig = if (useIde) ai.antigem.data.daemon.IdeApiClient.getMcpConfig() else null
                if (!ideConfig.isNullOrBlank() && ideConfig.trim().startsWith("{")) {
                    currentJsonStr = ideConfig
                }
            } catch (e: Exception) {
                Log.w(TAG, "IdeApiClient.getMcpConfig failed: ${e.message}")
            }

            // 2. If not read yet, try reading from candidate URIs via LanguageServer ReadFile RPC
            if (currentJsonStr.isBlank()) {
                for (uri in candidateUris) {
                    val readRes = projectService.readFileAsBase64(uri, hubUrl)
                    if (readRes.isSuccess) {
                        val b64 = readRes.getOrThrow()
                        if (b64.isNotBlank()) {
                            try {
                                val decoded = String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8)
                                if (decoded.trim().startsWith("{")) {
                                    currentJsonStr = decoded
                                    targetWriteUri = uri
                                    break
                                }
                            } catch (e: Exception) {
                                Log.w(TAG, "Decode error for $uri: ${e.message}")
                            }
                        }
                    }
                }
            }

            verify()
            if (!currentJsonStr.trim().startsWith("{")) {
                if (useIde) {
                    currentJsonStr = "{}"
                } else if (candidateUris.isNotEmpty()) {
                    currentJsonStr = "{}"
                    targetWriteUri = candidateUris.first()
                }
            }
            check(currentJsonStr.trim().startsWith("{")) { "无法确认原生 MCP 配置，请使用原生配置管理或 CLI。" }
            val rootObj = JSONObject(currentJsonStr)
            val mcpServersObj = rootObj.optJSONObject("mcpServers") ?: JSONObject().also { rootObj.put("mcpServers", it) }

            val serverKey = plugin.id.ifBlank { plugin.title.lowercase().replace("\\s+".toRegex(), "-") }

            // 3. Build server config object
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

            // 4. Save updated JSON (multi-strategy: IdeApiClient + WriteFile RPC to discovered URIs)
            val updatedJsonStr = rootObj.toString(2)
            var saveSucceeded = false

            // Try IdeApiClient save
            try {
                verify()
                if (useIde && targetWriteUri == null) {
                    saveSucceeded = ai.antigem.data.daemon.IdeApiClient.saveMcpConfig(updatedJsonStr)
                }
            } catch (e: Exception) {
                Log.w(TAG, "IdeApiClient.saveMcpConfig error: ${e.message}")
            }

            // Do not write again after a successful IDE save. If the file was
            // read through native RPC, only that exact URI is eligible.
            verify()
            if (!saveSucceeded && targetWriteUri != null) {
                val updatedB64 = Base64.encodeToString(updatedJsonStr.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
                val writeRes = writeFile(targetWriteUri, updatedB64, overwrite = true, hubUrl = hubUrl)
                saveSucceeded = writeRes.isSuccess
            }

            if (!saveSucceeded) {
                return@withContext Result.failure(Exception("Failed to save mcp_config.json to phone/system paths."))
            }

            // 5. Trigger RefreshMcpServers
            verify()
            mcpService.refreshMcpServers(hubUrl).getOrThrow()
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
            val res = client.DownloadBuildWithGooglePlugin().execute(req)
            check(res.success) { res.message.ifBlank { "Download failed" } }
            // The mutation is already confirmed; refresh is a separate native
            // read/refresh concern, never repeat the installation or deletion.
            client.RefreshMcpServers().execute(exa.language_server_pb.RefreshMcpServersRequest())
            res.message.ifBlank { "Plugin installed successfully" }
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
            val res = client.DeletePlugin().execute(req)
            check(res.success) { res.message.ifBlank { "Delete failed" } }
            // The mutation is already confirmed; refresh is a separate native
            // read/refresh concern, never repeat the installation or deletion.
            client.RefreshMcpServers().execute(exa.language_server_pb.RefreshMcpServersRequest())
            res.message.ifBlank { "Plugin deleted successfully" }
        }
    }

    /**
     * Lists all locally installed plugins.
     */
    suspend fun getAllPlugins(
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<List<InstalledPluginDto>> = withContext(Dispatchers.IO) {
        val req = GetAllPluginsRequest()
        withAgyHubAccount(hubUrl) { it.GetAllPlugins().execute(req) }.map { res ->
            val list = res.plugins.map { p ->
                val skillsList = p.skills.map { s ->
                    InstalledSkillDto(
                        name = s.name,
                        description = s.description,
                        path = s.path,
                        content = s.content,
                        baseDir = s.base_dir
                    )
                }

                InstalledPluginDto(
                    name = p.name,
                    displayName = p.name,
                    description = p.description,
                    path = p.path,
                    isGlobal = p.is_global,
                    skills = skillsList
                )
            }

            list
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

    /**
     * Writes Base64 encoded content to file via WriteFile RPC.
     */
    suspend fun writeFile(
        uri: String,
        base64Content: String,
        overwrite: Boolean = true,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val formattedUri = if (uri.startsWith("file://") || uri.startsWith("http://") || uri.startsWith("https://")) {
            uri
        } else {
            "file://$uri"
        }
        val bytes = base64Content.decodeBase64() ?: ByteString.EMPTY
        val req = WriteFileRequest(
            uri = formattedUri,
            content = bytes,
            overwrite = overwrite
        )
        withAgyHubAccount(hubUrl) { it.WriteFile().execute(req); Unit }
    }
}
