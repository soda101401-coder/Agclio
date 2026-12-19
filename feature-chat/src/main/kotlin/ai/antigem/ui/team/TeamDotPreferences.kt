package ai.antigem.ui.team

import ai.antigem.domain.model.AgentKind
import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.io.File

/**
 * Isolated preferences for Team Dot, strictly separating:
 * 1) Dot text chat profile (user-chosen concrete model + reasoning tier only; zero permission knobs).
 * 2) Voice call fast profile (defaults to auto-picking the fastest low-latency model + low/off reasoning).
 */
internal data class TeamDotConfig(
    val dotAgent: AgentKind? = null,
    val dotModelId: String = "",
    val dotReasoningOptionId: String = "",
    val dotReasoningChoiceId: String = "",
    val voiceAutoFastModel: Boolean = true,
    val voiceAgent: AgentKind? = null,
    val voiceModelId: String = "",
)

internal class TeamDotPreferences private constructor(appContext: Context) {
    private val dir = File(appContext.filesDir, "team_dot")
    private val file = File(dir, "team_dot_prefs.json")
    private val _config = MutableStateFlow(loadFromDisk())
    val config: StateFlow<TeamDotConfig> = _config.asStateFlow()

    fun update(transform: (TeamDotConfig) -> TeamDotConfig) {
        val next = transform(_config.value)
        if (next == _config.value) return
        _config.value = next
        saveToDisk(next)
    }

    fun setDotModel(agent: AgentKind, modelId: String) {
        update { prev ->
            val modelChanged = prev.dotAgent != agent || prev.dotModelId != modelId
            prev.copy(
                dotAgent = agent,
                dotModelId = modelId,
                dotReasoningOptionId = if (modelChanged) "" else prev.dotReasoningOptionId,
                dotReasoningChoiceId = if (modelChanged) "" else prev.dotReasoningChoiceId,
            )
        }
    }

    fun setDotReasoningTier(optionId: String, choiceId: String) {
        update { prev ->
            prev.copy(
                dotReasoningOptionId = optionId,
                dotReasoningChoiceId = choiceId,
            )
        }
    }

    fun setVoiceFastMode(autoFast: Boolean, agent: AgentKind? = null, modelId: String = "") {
        update { prev ->
            if (autoFast) {
                prev.copy(voiceAutoFastModel = true, voiceAgent = null, voiceModelId = "")
            } else {
                prev.copy(
                    voiceAutoFastModel = false,
                    voiceAgent = agent ?: prev.voiceAgent,
                    voiceModelId = modelId.ifBlank { prev.voiceModelId },
                )
            }
        }
    }

    private fun loadFromDisk(): TeamDotConfig {
        if (!file.exists()) return TeamDotConfig()
        return runCatching {
            val obj = JSONObject(file.readText(Charsets.UTF_8))
            TeamDotConfig(
                dotAgent = obj.optString("dotAgent", "").takeIf { it.isNotBlank() }?.let { runCatching { AgentKind.valueOf(it) }.getOrNull() },
                dotModelId = obj.optString("dotModelId", ""),
                dotReasoningOptionId = obj.optString("dotReasoningOptionId", ""),
                dotReasoningChoiceId = obj.optString("dotReasoningChoiceId", ""),
                voiceAutoFastModel = obj.optBoolean("voiceAutoFastModel", true),
                voiceAgent = obj.optString("voiceAgent", "").takeIf { it.isNotBlank() }?.let { runCatching { AgentKind.valueOf(it) }.getOrNull() },
                voiceModelId = obj.optString("voiceModelId", ""),
            )
        }.getOrDefault(TeamDotConfig())
    }

    private fun saveToDisk(cfg: TeamDotConfig) {
        runCatching {
            dir.mkdirs()
            val obj = JSONObject().apply {
                put("dotAgent", cfg.dotAgent?.name ?: "")
                put("dotModelId", cfg.dotModelId)
                put("dotReasoningOptionId", cfg.dotReasoningOptionId)
                put("dotReasoningChoiceId", cfg.dotReasoningChoiceId)
                put("voiceAutoFastModel", cfg.voiceAutoFastModel)
                put("voiceAgent", cfg.voiceAgent?.name ?: "")
                put("voiceModelId", cfg.voiceModelId)
            }
            val tmp = File(dir, "${file.name}.tmp")
            tmp.writeText(obj.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(obj.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    companion object {
        @Volatile
        private var instance: TeamDotPreferences? = null

        fun get(context: Context): TeamDotPreferences =
            instance ?: synchronized(this) {
                instance ?: TeamDotPreferences(context.applicationContext).also { instance = it }
            }
    }
}
