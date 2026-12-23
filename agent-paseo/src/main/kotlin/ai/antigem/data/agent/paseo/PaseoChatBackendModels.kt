package ai.antigem.data.agent.paseo

import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.agent.AgentControlScope
import ai.antigem.data.agent.AgentControlType
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatAttachment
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

data class PaseoChatUsage(
    val contextUsed: Long? = null,
    val contextMax: Long? = null,
    val input: Long? = null,
    val output: Long? = null,
    val cacheRead: Long? = null
) {
    val contextFraction: Double?
        get() = contextUsed?.let { used -> contextMax?.let { used.toDouble() / it } }
}

data class PaseoConnectionTest(val message: String, val success: Boolean? = null)

data class PaseoSubmission(
    val id: String,
    val conversationId: String,
    val text: String,
    val failed: Boolean = false,
    val accepted: Boolean = false,
    val queued: Boolean = false,
    val initial: Boolean = false,
    val serverId: String? = null,
    val nativeQueueId: String? = null,
    val queueOperation: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
    val attachments: List<ChatAttachment> = emptyList(),
    val draftId: String? = null,
)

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

/** Native daemon option controls, shared by draft settings and running-agent controls. */
data class PaseoOptionChoice(val value: String, val label: String, val description: String? = null)

data class PaseoOptionControl(
    val key: String,
    val label: String,
    val description: String?,
    val type: String,
    val value: Any?,
    val choices: List<PaseoOptionChoice>
) {
    private fun choiceValues(): List<Pair<Any, String>> = when (type) {
        "toggle" -> listOf(true to "开启", false to "关闭")
        "select" -> choices.map { it.value to it.label }
        else -> emptyList()
    }

    /** Preserve the actual native value type, including JSON booleans. */
    fun nativeChoiceValue(id: String): Any? = choiceValues().singleOrNull { it.first.toString() == id }?.first

    fun toAgentControl(scope: AgentControlScope): AgentControl? {
        val values = choiceValues()
        if (values.isEmpty()) return null
        // Unknown values remain unselected. The shared renderer offers choices instead of
        // pretending an unknown native toggle is on or off.
        return AgentControl(key, label, values.singleOrNull { it.first == value }?.first?.toString(),
            values.map { (value, label) -> AgentControlChoice(value.toString(), label,
                choices.firstOrNull { it.value == value }?.description.orEmpty()) },
            scope = scope, type = if (type == "toggle") AgentControlType.TOGGLE else AgentControlType.SELECT,
            description = description.orEmpty())
    }
}

internal fun paseoOptionControls(payload: JSONObject): List<PaseoOptionControl> {
    val controls = payload.optJSONArray("controls") ?: return emptyList()
    val options = payload.optJSONObject("options")
    return (0 until controls.length()).mapNotNull { index ->
        val control = controls.optJSONObject(index) ?: return@mapNotNull null
        val key = control.optString("key").takeIf(String::isNotBlank) ?: return@mapNotNull null
        val type = control.optString("type")
        if (type != "toggle" && type != "select") return@mapNotNull null
        val choices = control.optJSONArray("choices")
        val nativeChoices = (0 until (choices?.length() ?: 0)).mapNotNull { n ->
            val choice = choices?.optJSONObject(n) ?: return@mapNotNull null
            val value = choice.opt("value") as? String ?: return@mapNotNull null
            PaseoOptionChoice(value, (choice.opt("label") as? String) ?: value, choice.opt("description") as? String)
        }
        val reported = options?.opt(key)
        val default = control.opt("defaultValue")
        // Match the daemon client's native option presentation, including descriptor defaults.
        val effective = if (type == "toggle") (reported as? Boolean) ?: (default as? Boolean) ?: false
            else (reported as? String)?.takeIf { value -> nativeChoices.any { it.value == value } }
                ?: (default as? String)
        PaseoOptionControl(key, control.optString("label", key),
            (control.opt("description") as? String) ?: (control.opt("tooltip") as? String), type, effective,
            nativeChoices)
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

data class PaseoLocalServiceStatus(
    val version: String? = null,
    val legacyInstalled: Boolean = false,
    val prerequisitesReady: Boolean = false,
    val installing: Boolean = false,
    val progress: String = "",
    val error: String? = null,
    val runtimeId: String? = null,
) {
    val compatibleVersion: String get() = "0.2.35"
}
