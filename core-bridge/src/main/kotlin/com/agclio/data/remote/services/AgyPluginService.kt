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
 * Managed Hub requests are executed by the existing Rust native owner. The
 * explicitly unmanaged remote Hub retains its original direct protocol.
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

    data class PluginMutationReceipt(val reloadConfirmed: Boolean, val message: String)

    private fun managedHub(): Boolean =
        !AuthPreferences.isRemoteEndpoint() || com.agclio.data.remote.RemoteServerManager.usesManagedRustAgy()

    private suspend fun <T> nativePluginRead(
        method: String, request: JSONObject, hubUrl: String, decode: (JSONObject) -> T,
    ): Result<T> {
        if (!managedHub()) return withAgyHubJsonAccount(hubUrl) { client ->
            decode(client.unary(method, request, requireBody = true))
        }
        return try {
            val params = kotlinx.serialization.json.Json.parseToJsonElement(request.toString()) as kotlinx.serialization.json.JsonObject
            val owner = captureAgyMcpOwner(hubUrl) { true }
            agyMcpOwnedAction(owner, method) {
                params.forEach { (name, value) -> put(name, value) }
            }.mapCatching { decode(JSONObject(it.toString())) }
        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (failure: Exception) { Result.failure(failure) }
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
        nativePluginRead("GetAvailableCascadePlugins", req, hubUrl) { res ->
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
        nativePluginRead("GetAllPlugins", JSONObject(), hubUrl) { res ->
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
            check(stillCurrent() && hubUrl == AuthPreferences.currentHubUrl && !AuthPreferences.isRemoteEndpoint())
            val raw = checkNotNull(IdeApiClient.getMcpConfig(stillCurrent)) { "无法确认原生 MCP 配置。" }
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

            check(serverSpecObj.has("command") || serverSpecObj.has("serverUrl")) { "原生 MCP 插件未提供可执行配置。" }
            mcpService.editConfig("set", serverKey, serverSpecObj, expectedContent = raw,
                hubUrl = hubUrl, stillCurrent = stillCurrent, requireLiveOwner = true).getOrThrow()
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
        nativePluginRead("GetBuildWithGooglePlugins", JSONObject(), hubUrl) { res ->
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

    /** A native plugin mutation and its separate MCP reload receipt. */
    private suspend fun mutatePlugin(method: String, pluginId: String, hubUrl: String): Result<PluginMutationReceipt> {
        val req = JSONObject().put("pluginId", pluginId)
        if (managedHub()) return nativePluginRead(method, req, hubUrl) { res ->
            check(res.optBoolean("mutationConfirmed")) { "原生插件操作未确认，请刷新核对。" }
            PluginMutationReceipt(res.optBoolean("reloadConfirmed"), res.protoString("message"))
        }
        // An explicitly unmanaged remote Hub keeps the original native protocol.
        // The same bound native client owns both the mutation and reload.
        return withAgyHubJsonAccount(hubUrl) { client ->
            val res = client.unary(method, req, requireBody = true)
            val message = res.protoString("message")
            check(res.protoBool("success")) { message.ifBlank { "Native plugin operation failed" } }
            val reload = try {
                client.unary("RefreshMcpServers", JSONObject(), requireBody = true)
                true
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { false }
            PluginMutationReceipt(reload, message)
        }
    }

    suspend fun downloadBuildWithGooglePlugin(
        pluginId: String, hubUrl: String = AuthPreferences.currentHubUrl,
    ): Result<PluginMutationReceipt> = withContext(Dispatchers.IO) {
        mutatePlugin("DownloadBuildWithGooglePlugin", pluginId, hubUrl)
    }

    suspend fun deletePlugin(
        pluginId: String, hubUrl: String = AuthPreferences.currentHubUrl,
    ): Result<PluginMutationReceipt> = withContext(Dispatchers.IO) {
        mutatePlugin("DeletePlugin", pluginId, hubUrl)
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
        nativePluginRead("GetAllSkills", req, hubUrl) { res ->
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
