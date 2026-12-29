package com.agclio.data.skills

import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.local.LocalSkillsService
import com.agclio.data.local.ComponentTasks
import com.agclio.data.remote.AgyBridgeService
import com.agclio.domain.model.AgentKind
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** Where a skill folder came from (its `.antigem-source.json`), when it was added from GitHub. */
@Serializable
data class SkillSourceDto(
    val repo: String = "",
    val ref: String = "",
    val path: String = "",
    @SerialName("installed_at") val installedAt: String = ""
)

/** One skill in an agent's own skills folder. kind: skill, or plugin (a Claude Code plugin folder kept there). */
@Serializable
data class AgentSkillDto(
    val id: String = "",
    val name: String = "",
    val description: String = "",
    val path: String = "",
    val kind: String = "skill",
    val source: SkillSourceDto? = null,
    val assigned: List<String> = emptyList(),
    val shared: Boolean = false,
    val trust: String? = null,
    val license: String? = null,
    val compatibility: String? = null,
    val metadata: Map<String, String> = emptyMap(),
    val allowedTools: List<String> = emptyList(),
    val validationWarnings: List<String> = emptyList(),
)

/** One skill found in a GitHub repository; [exists]: the agent already has a folder with this id. */
@Serializable
data class RepoSkillDto(
    val path: String = "",
    val id: String = "",
    val name: String = "",
    val description: String = "",
    val exists: Boolean = false,
    @SerialName("same_source") val sameSource: Boolean = false
)

@Serializable
data class AgentSkillsListResponse(
    val success: Boolean = false,
    val error: String? = null,
    val dir: String = "",
    val skills: List<AgentSkillDto> = emptyList()
)

/** pluginKinds: claude-marketplace, claude-plugin, codex-plugin, agy-plugin (the plugin formats the repo holds). */
@Serializable
data class RepoSkillsInspectResponse(
    val success: Boolean = false,
    val error: String? = null,
    val repo: String = "",
    val ref: String = "",
    val subpath: String = "",
    val skills: List<RepoSkillDto> = emptyList(),
    @SerialName("plugin_kinds") val pluginKinds: List<String> = emptyList()
)

@Serializable
data class AgentSkillsInstallResponse(
    val success: Boolean = false,
    val error: String? = null,
    val installed: List<String> = emptyList(),
    val replaced: List<String> = emptyList()
)

@Serializable
private data class SimpleReply(val success: Boolean = false, val error: String? = null, val output: String? = null)

/**
 * The bridge's `/api/agent-skills/` endpoints: each agent's own skills folder (add from GitHub, update, remove)
 * and Antigravity plugins installed from GitHub with agy's own installer. The bridge does the downloads and file
 * work where the agents run (this phone, or the PC in server mode).
 */
object AgentSkillsClient {
    const val SHARED_AGENTS_TARGET_ID = "agents"

    data class Target(val runtimeId: String?, val remoteUrl: String?, val profile: String? = null)
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    private val _changes = kotlinx.coroutines.flow.MutableSharedFlow<AgentKind>(extraBufferCapacity = 8)
    /** An agent's skills or plugins were changed here: its "/" menu is read again (the app's view model listens). */
    val changes: kotlinx.coroutines.flow.SharedFlow<AgentKind> = _changes
    fun notifyChanged(agent: AgentKind) { _changes.tryEmit(agent) }
    private val jsonType = "application/json".toMediaType()

    /** Downloads and agy's installer can take a while on a phone. */
    private val slowClient by lazy {
        AgyBridgeService.instance.client.newBuilder().readTimeout(6, TimeUnit.MINUTES).callTimeout(7, TimeUnit.MINUTES).build()
    }

    fun agentId(agent: AgentKind?): String = when (agent) {
        null -> "shared"
        AgentKind.CLAUDE -> "claude"
        AgentKind.CODEX -> "codex"
        AgentKind.AGY -> "agy"
        AgentKind.OPENCODE -> "opencode"
        AgentKind.DSH -> "dsh"
    }

    private fun url(path: String, target: Target? = null): String {
        val current = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
        if (target != null) check(target.runtimeId == null && target.remoteUrl == current && AuthPreferences.isRemoteEndpoint()) {
            "Skills 运行环境已切换，请刷新。"
        }
        return current + "/api/agent-skills" + path
    }

    private suspend fun send(request: Request, slow: Boolean): String = withContext(Dispatchers.IO) {
        (if (slow) slowClient else AgyBridgeService.instance.client).newCall(request).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!text.trimStart().startsWith("{")) {
                // a bridge from before this feature answers a plain 404
                if (resp.code == 404) error("The local server is older than the app. Restart the app (or update the server) to manage skills here.")
                error("HTTP ${resp.code}" + text.trim().take(120).let { if (it.isBlank()) "" else ": $it" })
            }
            text
        }
    }

    private suspend inline fun <reified T> post(path: String, body: kotlinx.serialization.json.JsonObject,
        slow: Boolean = true, target: Target? = null): T {
        val local = if (target?.remoteUrl != null) null else LocalSkillsService.request(path, body.toString(), target?.runtimeId, target?.profile)
        return json.decodeFromString(local ?: send(Request.Builder().url(url(path, target))
            .post(body.toString().toRequestBody(jsonType)).build(), slow))
    }

    suspend fun list(agent: AgentKind?, target: Target? = null): Result<AgentSkillsListResponse> = runCatching {
        val local = if (target?.remoteUrl != null) null else LocalSkillsService.list(agentId(agent), target?.runtimeId, target?.profile)
        val res: AgentSkillsListResponse = json.decodeFromString(local ?:
            send(Request.Builder().url(url("/?agent=" + agentId(agent), target)).get().build(), slow = false))
        if (!res.success) error(res.error ?: "Could not list the skills")
        res
    }

    @Serializable
    private data class SharedPreview(val success: Boolean = false, val body: String = "")

    suspend fun previewSharedLocal(id: String, runtimeId: String): Result<String> = runCatching {
        val payload = buildJsonObject { put("agent", "shared"); put("id", id) }
        val raw = checkNotNull(LocalSkillsService.request("/preview", payload.toString(), runtimeId))
        val preview = json.decodeFromString<SharedPreview>(raw)
        check(preview.success) { "Could not read the installed shared skill" }
        preview.body
    }

    suspend fun inspect(agent: AgentKind?, source: String, target: Target? = null): Result<RepoSkillsInspectResponse> = runCatching {
        val res: RepoSkillsInspectResponse = post("/inspect", buildJsonObject { put("source", source); put("agent", agentId(agent)) }, target = target)
        if (!res.success) error(res.error ?: "无法读取仓库")
        res
    }

    private suspend fun <T> runLocalSkillWrite(agent: AgentKind?, target: Target?, operation: suspend () -> T): T {
        val runtimeId = target?.runtimeId
        return if (runtimeId == null || target?.remoteUrl != null) operation() else
            ComponentTasks.awaitOwned("skills:write:$runtimeId:${target.profile.orEmpty()}:${agentId(agent)}", "A skill download is already running.", operation)
    }

    /** [paths]: repository folders of the skills to add (empty = all); [replace]: also replace different skills of the same name. */
    suspend fun install(agent: AgentKind?, source: String, paths: List<String>, replace: Boolean, target: Target? = null): Result<AgentSkillsInstallResponse> = runCatching {
        // Copy the UI selection before handing the task to the application owner.
        val body = buildJsonObject {
            put("agent", agentId(agent))
            put("source", source)
            put("paths", JsonArray(paths.map { JsonPrimitive(it) }))
            put("replace", replace)
        }
        runLocalSkillWrite(agent, target) {
            val res: AgentSkillsInstallResponse = post("/install", body, target = target)
            if (!res.success) error(res.error ?: "Could not add the skills")
            if (agent != null) _changes.tryEmit(agent) else AgentKind.entries.forEach { _changes.tryEmit(it) }
            res
        }
    }

    suspend fun inspectLocal(agent:AgentKind?,stage:com.agclio.data.local.LocalSkillImportStage):Result<RepoSkillsInspectResponse> = runCatching{
        json.decodeFromString<RepoSkillsInspectResponse>(stage.inspect(agentId(agent))).also{check(it.success){"Could not inspect local skill"}}
    }
    suspend fun installLocal(agent:AgentKind?,stage:com.agclio.data.local.LocalSkillImportStage,paths:List<String>,replace:Boolean):Result<AgentSkillsInstallResponse> = runCatching{
        json.decodeFromString<AgentSkillsInstallResponse>(stage.install(agentId(agent),paths,replace)).also{
            check(it.success){"Could not import local skills"};if(agent!=null)_changes.tryEmit(agent)else AgentKind.entries.forEach{kind->_changes.tryEmit(kind)}
        }
    }
    suspend fun update(agent: AgentKind?, id: String, target: Target? = null): Result<Unit> = runCatching {
        runLocalSkillWrite(agent, target) {
            val res: SimpleReply = post("/update", buildJsonObject { put("agent", agentId(agent)); put("id", id) }, target = target)
            if (!res.success) error(res.error ?: "Could not update $id")
            if (agent != null) _changes.tryEmit(agent) else AgentKind.entries.forEach { _changes.tryEmit(it) }
        }
    }

    suspend fun remove(agent: AgentKind?, id: String, target: Target? = null): Result<Unit> = runCatching {
        val res: SimpleReply = post("/remove", buildJsonObject { put("agent", agentId(agent)); put("id", id) }, slow = false, target = target)
        if (!res.success) error(res.error ?: "Could not remove $id")
        if (agent != null) _changes.tryEmit(agent) else AgentKind.entries.forEach { _changes.tryEmit(it) }
    }

    fun isDiscoveryTimeout(error: Throwable?): Boolean =
        error?.message?.contains("timed out", ignoreCase = true) == true

    suspend fun assignShared(agent: AgentKind, id: String, enabled: Boolean, target: Target? = null): Result<Unit> =
        assignSharedById(agentId(agent), id, enabled, target = target, notifyAgent = agent)

    suspend fun assignSharedById(
        agentId: String,
        id: String,
        enabled: Boolean,
        target: Target? = null,
        notifyAgent: AgentKind? = null,
    ): Result<Unit> = runCatching {
        val res: SimpleReply = post("/assign", buildJsonObject {
            put("agent", agentId); put("id", id); put("enabled", enabled)
        }, slow = false, target = target)
        if (!res.success) error(res.error ?: "Could not change skill assignment")
        if (notifyAgent != null) _changes.tryEmit(notifyAgent)
        else AgentKind.entries.forEach { _changes.tryEmit(it) }
    }

    /** Downloads the repository and runs `agy plugin install <folder>`; returns agy's output. */
    suspend fun installAgyPlugin(source: String): Result<String> = runCatching {
        val res: SimpleReply = post("/agy-plugin", buildJsonObject { put("source", source) })
        if (!res.success) error(listOfNotNull(res.error, res.output?.takeIf { it.isNotBlank() && res.error?.contains(it) != true }).joinToString("\n"))
        _changes.tryEmit(AgentKind.AGY)
        res.output.orEmpty()
    }
}
