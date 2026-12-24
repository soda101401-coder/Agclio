package ai.antigem.data.agent.paseo

import ai.antigem.domain.model.AgentKind
import org.json.JSONArray
import org.json.JSONObject

/** Built-in providers supported by Paseo 0.21+ (including built-in antigravity ACP provider). */
fun teamProviderId(agent: AgentKind): String? = when (agent) {
    AgentKind.CLAUDE -> "claude"
    AgentKind.CODEX -> "codex"
    AgentKind.OPENCODE -> "opencode"
    AgentKind.AGY -> "antigravity"
    AgentKind.DSH -> null
}

fun paseoAgentKind(provider: String?): AgentKind? = when (provider) {
    "claude" -> AgentKind.CLAUDE
    "codex" -> AgentKind.CODEX
    "opencode" -> AgentKind.OPENCODE
    "antigravity", "agy" -> AgentKind.AGY
    else -> null
}

data class PaseoConnectionTest(val message: String, val success: Boolean? = null)

data class PaseoPermissionAction(val id: String?, val label: String, val behavior: String)

data class PaseoPermission(val agentId: String, val request: JSONObject, val serverId: String, val responding: Boolean = false) {
    val isQuestion = request.optString("kind") == "question"
    val questionForm = if (isQuestion) PaseoQuestionForm.parse(request) else null
    val requestId = request.optString("id")
    val key = "$agentId:$requestId"
    val actions = request.optJSONArray("actions")?.let { entries ->
        (0 until entries.length()).mapNotNull { index ->
            val entry = entries.optJSONObject(index) ?: return@mapNotNull null
            val id = entry.optString("id").takeIf(String::isNotBlank) ?: return@mapNotNull null
            val behavior = entry.optString("behavior").takeIf { it == "allow" || it == "deny" }
                ?: return@mapNotNull null
            PaseoPermissionAction(id, entry.optString("label").ifBlank { id }, behavior)
        }
    } ?: listOf(PaseoPermissionAction(null, "拒绝", "deny"), PaseoPermissionAction(null, "允许", "allow"))
}
data class PaseoWorkspace(
    val id: String,
    val projectRootPath: String,
    val workspaceDirectory: String,
    val title: String? = null,
    val status: String? = null,
    val kind: String? = null
) {
    val displayName: String get() = workspaceDirectory.substringAfterLast('/').ifBlank { projectRootPath.substringAfterLast('/') }.ifBlank { projectRootPath }
    companion object {
        fun from(json: JSONObject) = PaseoWorkspace(
            id = json.optString("id"),
            projectRootPath = json.optString("projectRootPath"),
            workspaceDirectory = json.optString("workspaceDirectory"),
            title = json.optString("title").takeIf(String::isNotBlank),
            status = json.optString("status").takeIf(String::isNotBlank),
            kind = json.optString("workspaceKind").takeIf(String::isNotBlank)
        )
    }
}

data class PaseoHost(
    val registrationId: String,
    val serverId: String?,
    val label: String?,
    val enabled: Boolean,
    val status: String,
    val targetDescription: String,
    val error: String?
) {
    companion object {
        fun from(json: JSONObject) = PaseoHost(
            registrationId = json.optString("registrationId"),
            serverId = json.optString("serverId").takeIf(String::isNotBlank),
            label = json.optString("label").takeIf(String::isNotBlank),
            enabled = json.optBoolean("enabled"),
            status = json.optString("status"),
            targetDescription = json.optString("targetDescription"),
            error = json.optJSONObject("error")?.optString("message")?.takeIf(String::isNotBlank)
        )
    }
}

data class PaseoProvider(
    val id: String,
    val available: Boolean,
    val error: String?,
    var models: List<PaseoModel> = emptyList(),
    val modes: List<PaseoMode> = emptyList(),
    val defaultModeId: String? = null,
    val status: String = if (available) "ready" else "unavailable"
) {
    companion object {
        fun fromSnapshot(json: JSONObject): PaseoProvider? {
            val id = json.optString("provider").takeIf(String::isNotBlank) ?: return null
            val models = json.optJSONArray("models") ?: JSONArray()
            val modes = json.optJSONArray("modes") ?: JSONArray()
            val status = json.optString("status").ifBlank { "unavailable" }
            return PaseoProvider(
                id = id,
                available = json.optBoolean("enabled", true) && status == "ready",
                error = json.optString("error").takeIf(String::isNotBlank),
                models = (0 until models.length()).mapNotNull { models.optJSONObject(it)?.let(PaseoModel::from) },
                modes = (0 until modes.length()).mapNotNull { modes.optJSONObject(it)?.let(PaseoMode::from) },
                defaultModeId = json.optString("defaultModeId").takeIf(String::isNotBlank),
                status = status
            )
        }
    }
}
data class PaseoThinkingOption(val id: String, val label: String, val description: String? = null) {
    companion object {
        fun from(json: JSONObject) = PaseoThinkingOption(
            id = json.optString("id"),
            label = json.optString("label").ifBlank { json.optString("id") },
            description = json.optString("description").takeIf(String::isNotBlank)
        )
    }
}
data class PaseoModel(
    val id: String,
    val label: String,
    val thinkingOptions: List<PaseoThinkingOption> = emptyList(),
    val defaultThinkingOptionId: String? = null,
    val isSelectable: Boolean = true,
    val description: String? = null
) {
    companion object {
        fun from(json: JSONObject): PaseoModel {
            val thinking = json.optJSONArray("thinkingOptions") ?: JSONArray()
            return PaseoModel(
                id = json.optString("id"),
                label = json.optString("label").ifBlank { json.optString("id") },
                thinkingOptions = (0 until thinking.length()).mapNotNull {
                    thinking.optJSONObject(it)?.let(PaseoThinkingOption::from)
                },
                defaultThinkingOptionId = (json.opt("defaultThinkingOptionId") as? String)?.takeIf(String::isNotBlank),
                isSelectable = json.opt("isSelectable") != false,
                description = json.opt("description") as? String
            )
        }
    }
}
data class PaseoMode(val id: String, val label: String, val description: String?) {
    companion object {
        fun from(json: JSONObject) = PaseoMode(json.optString("id"), json.optString("label"), json.optString("description").takeIf(String::isNotBlank))
    }
}
data class PaseoAgentActivity(val agentId: String, val updateCount: Int, val content: String, val currentModeId: String?)
data class PaseoDiagnostic(
    val mode: PaseoConnectionMode,
    val endpoint: String,
    val daemonOnline: Boolean,
    val handshakeSuccessful: Boolean,
    val authenticationSuccessful: Boolean,
    val workspaceCount: Int,
    val agentCount: Int,
    val providerCount: Int,
    val error: String?,
    val serverVersion: String? = null,
    val protocolVersion: Int? = null,
    val serverFeatures: Set<String> = emptySet(),
    val serverCapabilities: Map<String, Any?> = emptyMap(),
    val unsupportedOperations: List<String> = emptyList()
)

enum class PaseoStartupPhase { IDLE, STARTING, CONNECTING, INITIALIZING, READY, FAILED }
