package ai.antigem.data.agent.team

import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.RustLocalBridge
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.teamRoles
import ai.antigem.domain.model.AgentKind
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.json.JSONObject
import java.io.File
import java.util.Locale

@Serializable
data class TeamRoleConfig(
    val id: String,
    val displayName: String,
    val summary: String = "",
    val agentKind: AgentKind = AgentKind.AGY,
    val modelId: String = "",
    val enabled: Boolean = false,
    val approvedContent: String? = null,
    val builtIn: Boolean = false,
    val updatedAtMs: Long = 0L,
    val acpProviderId: String? = null,
)

@Serializable
data class TeamSettingsConfig(
    val maxDepth: Int = DEFAULT_MAX_DEPTH,
) {
    companion object {
        const val MIN_MAX_DEPTH = 1
        const val MAX_MAX_DEPTH = 5
        const val DEFAULT_MAX_DEPTH = 3
    }
}


data class TeamRoleRecord(
    val config: TeamRoleConfig,
    val markdownFile: File,
    val markdownContent: String,
    private val description: String = config.summary,
) {
    val id: String get() = config.id
    val markdownFileName: String get() = markdownFile.name
    val markdownPath: String get() = markdownFile.absolutePath

    fun toMemberProfile() = TeamMemberProfile(
        id = config.id,
        displayName = config.displayName,
        agentKind = config.agentKind,
        modelId = config.modelId,
        roleDescription = description,
        available = config.enabled,
        roleInstructions = markdownContent,
        acpProviderId = config.acpProviderId,
    )
}

/** Client projection of the single Rust Team role registry. */
class AgentTeamRepository internal constructor(
    private val profile: String,
    private val rolesDir: File,
    private val call: suspend (JsonObject, RustLocalBridge.Session?) -> JsonObject?,
) : TeamProfileDirectory {
    @Serializable
    private data class WireRecord(val config: TeamRoleConfig, val markdown: String, val description: String)

    @Serializable
    private data class WireSnapshot(
        val roles: List<WireRecord>,
        val settings: TeamSettingsConfig,
        val syncedAtMs: Long,
        val draftTemplate: String,
        val changedId: String? = null,
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val writes = Mutex()
    private val _roles = MutableStateFlow<List<TeamRoleRecord>>(emptyList())
    val roles: StateFlow<List<TeamRoleRecord>> = _roles.asStateFlow()
    private val _teamSettings = MutableStateFlow(TeamSettingsConfig())
    val teamSettings: StateFlow<TeamSettingsConfig> = _teamSettings.asStateFlow()
    private val _lastSyncedAtMs = MutableStateFlow(0L)
    val lastSyncedAtMs: StateFlow<Long> = _lastSyncedAtMs.asStateFlow()
    val rolesDirectoryPath: String get() = rolesDir.absolutePath
    private var draftTemplate: String? = null

    private suspend fun request(
        action: String,
        extra: JsonObject = buildJsonObject {},
        expectedHost: RustLocalBridge.Session? = null,
    ): JsonObject =
        checkNotNull(call(buildJsonObject {
            put("profile", profile)
            put("action", action)
            extra.forEach { (key, value) -> put(key, value) }
        }, expectedHost)) { "Rust Team roles are unavailable" }

    private fun WireRecord.asUiRecord() =
        TeamRoleRecord(config, File(rolesDir, "${config.id}.md"), markdown, description)

    private fun publish(snapshot: WireSnapshot): List<TeamRoleRecord> {
        val records = snapshot.roles.map { it.asUiRecord() }
        draftTemplate = snapshot.draftTemplate
        _teamSettings.value = snapshot.settings
        _roles.value = records
        _lastSyncedAtMs.value = snapshot.syncedAtMs
        return records
    }

    suspend fun syncFromDisk(): List<TeamRoleRecord> = writes.withLock {
        publish(json.decodeFromJsonElement(WireSnapshot.serializer(), request("list")))
    }

    internal suspend fun nativeMaxDepth(expectedHost: RustLocalBridge.Session): Int =
        request("depth", expectedHost = expectedHost).settings().maxDepth

    private fun JsonObject.settings(): TeamSettingsConfig =
        json.decodeFromJsonElement(TeamSettingsConfig.serializer(), getValue("settings"))

    suspend fun updateTeamSettings(maxDepth: Int): Result<TeamSettingsConfig> = try {
        Result.success(writes.withLock {
            request("set_depth", buildJsonObject { put("max_depth", maxDepth) }).settings()
                .also { _teamSettings.value = it }
        })
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    private fun wireDraft(
        name: String, summary: String, agent: AgentKind, model: String, enabled: Boolean,
        markdown: String, acpProviderId: String?,
    ) = buildJsonObject {
        put("displayName", name)
        put("summary", summary)
        put("agentKind", agent.name)
        put("modelId", model)
        put("enabled", enabled)
        put("markdown", markdown)
        if (acpProviderId != null) put("acpProviderId", acpProviderId)
    }

    private suspend fun edit(action: String, data: JsonObject): Pair<String?, List<TeamRoleRecord>> =
        writes.withLock {
            val snapshot = json.decodeFromJsonElement(WireSnapshot.serializer(), request(action, data))
            snapshot.changedId to publish(snapshot)
        }

    suspend fun createRole(
        idInput: String, displayName: String, summary: String, agentKind: AgentKind, modelId: String,
        markdownContent: String, enabled: Boolean, acpProviderId: String?,
    ): TeamRoleRecord = edit("create", buildJsonObject {
        put("id", idInput)
        put("draft", wireDraft(displayName, summary, agentKind, modelId, enabled, markdownContent, acpProviderId))
    }).let { (id, records) -> records.first { it.id == id } }

    suspend fun updateRole(
        id: String, expectedMarkdown: String, displayName: String, summary: String, agentKind: AgentKind,
        modelId: String, enabled: Boolean, markdownContent: String, acpProviderId: String?,
    ): TeamRoleRecord = edit("update", buildJsonObject {
        put("id", id)
        put("expected_markdown", expectedMarkdown)
        put("draft", wireDraft(displayName, summary, agentKind, modelId, enabled, markdownContent, acpProviderId))
    }).second.first { it.id == id }

    suspend fun setRoleEnabled(record: TeamRoleRecord, enabled: Boolean): TeamRoleRecord? =
        edit("enable", buildJsonObject {
            put("id", record.id)
            put("enabled", enabled)
            if (enabled) put("viewed_markdown", record.markdownContent)
        }).second.firstOrNull { it.id == record.id }

    suspend fun deleteCustomRole(record: TeamRoleRecord): Boolean =
        edit("delete", expected(record)).let { (id, _) -> id == record.id }

    suspend fun resetBuiltInRole(record: TeamRoleRecord): TeamRoleRecord? =
        edit("reset", expected(record)).second.firstOrNull { it.id == record.id }

    private fun expected(record: TeamRoleRecord) = buildJsonObject {
        put("id", record.id)
        put("expected_markdown", record.markdownContent)
    }

    override suspend fun listProfiles(providerFilter: AgentKind?): List<TeamMemberProfile> =
        nativeProfiles(providerFilter, expectedHost = null)

    internal suspend fun nativeProfiles(
        providerFilter: AgentKind?, expectedHost: RustLocalBridge.Session?,
    ): List<TeamMemberProfile> {
        val snapshot = json.decodeFromJsonElement(WireSnapshot.serializer(), request("lookup", expectedHost = expectedHost))
        return snapshot.roles.asSequence()
            .filter { providerFilter == null || it.config.agentKind == providerFilter }
            .map { it.asUiRecord().toMemberProfile() }
            .toList()
    }

    fun draftFor(displayName: String, summary: String): String? =
        draftTemplate?.let { template ->
            val title = displayName.trim().ifBlank { "Custom Role" }
            val intro = summary.trim().ifBlank { "Define this role's scope, boundaries, and deliverables." }
            template.substringBefore("{title}") + title +
                template.substringAfter("{title}").substringBefore("{intro}") + intro +
                template.substringAfter("{intro}")
        }

    companion object {
        private val stores = mutableMapOf<String, AgentTeamRepository>()

        fun get(context: Context): AgentTeamRepository =
            forProfile(AgentPersistentStorage.activeProfile(context), context)

        internal fun forProfile(profile: String, context: Context): AgentTeamRepository = synchronized(stores) {
            val id = AgentPersistentStorage.normalizeProfile(profile)
            val app = context.applicationContext
            stores.getOrPut(id) {
                AgentTeamRepository(id, File(app.filesDir, "agclio_team/$id/roles")) { request, host ->
                    RustPublicServices.teamRoles(app, JSONObject(request.toString()), expectedHost = host)
                        ?.let { Json.parseToJsonElement(it.toString()).jsonObject }
                }
            }
        }

        /** Immediate editor preview only; Rust validates and assigns the persisted role ID. */
        fun sanitizeRoleId(raw: String): String = buildString {
            for (ch in raw.trim().lowercase(Locale.ROOT)) {
                when {
                    ch in 'a'..'z' || ch in '0'..'9' -> append(ch)
                    (ch == '_' || ch == '-' || ch == '.' || ch.isWhitespace()) &&
                        isNotEmpty() && last() != '-' -> append('-')
                }
            }
        }.trim('-').take(48).trimEnd('-')
    }
}
