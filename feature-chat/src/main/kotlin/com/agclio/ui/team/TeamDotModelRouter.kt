package com.agclio.ui.team

import com.agclio.data.agent.AgentControl
import com.agclio.data.agent.AgentControlCategory
import com.agclio.data.agent.AgentControlType
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.AiModel
import com.agclio.domain.model.ModelFamily
import com.agclio.domain.model.nativeCatalogDisplayName
import com.agclio.core.resources.R
import android.app.Application
import com.agclio.data.agent.acp.AcpPreferences
import com.agclio.data.local.AgentPersistentStorage
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.localTeamHosts
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.session.AgclioSessionClient
import com.agclio.data.session.RustBridgeControlStore
import com.agclio.data.session.projectModelBoundDraftControls
import com.agclio.data.session.toAgentControl
import android.content.Context
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import com.agclio.ui.chat.ChatViewModel

/**
 * Shared zero-LLM-cost task complexity detector and reasoning-tier resolver used by both
 * Coordinator (Solo) mode and Group Chat mode for session-aware monotonic ("low" -> sticky "high") tiering.
 */
internal object TeamDotEffortPolicy {
    const val EFFORT_LOW = "low"
    const val EFFORT_HIGH = "high"

    private val complexSignalPattern = Regex(
        """(```|\.(kt|java|rs|ts|tsx|js|py|go|cpp|gradle|toml|yaml|yml|json)\b|\b(refactor|architect|architecture|debug|compile|build|crash|exception|stacktrace|migration|benchmark|optimize|implement|patch|diff)\b|重构|架构|排查|调试|编译|构建|报错|崩溃|异常|迁移|优化|实现|改代码|写代码|修\s*bug)""",
        RegexOption.IGNORE_CASE,
    )

    fun isComplexTaskPrompt(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.length >= 280) return true
        return complexSignalPattern.containsMatchIn(trimmed)
    }

}

/**
 * Resolved fast model target for voice calls (decoupled from Dot's user-chosen text model).
 */
internal data class TeamDotFastVoiceTarget(
    val agentKind: AgentKind,
    val modelId: String,
    val displayName: String,
    val autoSelected: Boolean,
)

/**
 * Unified 5-backend (AGY, Codex, Claude, OpenCode, DSH) router for Team Dot:
 * - Exposes ONLY concrete Models + Reasoning Tiers (`AgentControlCategory.REASONING`),
 *   intentionally hiding all permissions, approval modes, and sandbox knobs.
 * - Keeps Dot text chat model/tier completely separate from Voice Call's fast low-latency model.
 */
internal object TeamDotModelRouter {

    fun collectAvailableModels(
        viewModel: ChatViewModel,
        selectedAgent: AgentKind,
        selectedModelId: String,
    ): List<TeamDotModelOption> {
        val enabled = viewModel.enabledAgents.value
            .ifEmpty { setOf(selectedAgent) }
            .toList()
        val options = mutableListOf<TeamDotModelOption>()
        enabled.forEach { kind ->
            val models = viewModel.availableModelsFor(kind)
            if (models.isEmpty()) {
                options += TeamDotModelOption(
                    agentKind = kind,
                    modelId = "",
                    displayName = agentDisplayName(kind),
                    selected = kind == selectedAgent && selectedModelId.isBlank(),
                )
            } else {
                models.forEach { model ->
                    val name = model.nativeCatalogDisplayName(kind)
                        ?: viewModel.getApplication<Application>().getString(R.string.chat_local_team_mention_model_unsynced)
                    options += TeamDotModelOption(
                        agentKind = kind,
                        modelId = model.id,
                        displayName = name,
                        manufacturer = dotModelManufacturer(kind, model),
                        selected = kind == selectedAgent && (
                            selectedModelId == model.id ||
                                (selectedModelId.isBlank() && options.none { it.selected })
                            ),
                    )
                }
            }
        }
        return options
    }

    /** Dot owns its selected model and its Team runtime, not the focused developer chat. */
    fun reasoningOwner(context: Context, viewModel: ChatViewModel, agent: AgentKind, modelId: String): TeamDotReasoningOwner? {
        if (AuthPreferences.isRemoteEndpoint()) return null
        // ACP config options must be negotiated on its own session, not borrowed from a native CLI.
        if (AcpPreferences.get(context).selection(agent).isNotBlank()) return null
        val host = RustPublicServices.localTeamHosts.value?.takeIf { it.isAlive } ?: return null
        val runtime = RuntimeEnvironments.current(context)
        val profile = AgentPersistentStorage.activeProfile(context)
        val effectiveModel = modelId.ifBlank { viewModel.availableModelsFor(agent).firstOrNull()?.id.orEmpty() }
        if (effectiveModel.isBlank()) return null
        val provider = RustBridgeControlStore.providerIdFor(agent)
        return TeamDotReasoningOwner(agent, effectiveModel, profile, runtime.id, runtime.identity,
            host, RustBridgeControlStore.controlAccountBinding(profile, provider, runtime.id))
    }

    suspend fun readReasoningControl(context: Context, viewModel: ChatViewModel, owner: TeamDotReasoningOwner): TeamDotReasoningOption? {
        val host = RustPublicServices.localTeamHosts.value ?: return null
        fun current() = host === owner.host && host.isAlive &&
            reasoningOwner(context, viewModel, owner.agent, owner.modelId) == owner
        if (!current()) return null
        val provider = RustBridgeControlStore.providerIdFor(owner.agent)
        val client = AgclioSessionClient({ host.baseUrl }, { mapOf(host.authHeaderName to "1") })
        // Use the existing native directory. A visible Dot model panel must not wake a sleeping CLI.
        val cached = client.providerControls(owner.profile, provider, runtimeId = owner.runtimeId,
            allowWake = false, cacheOnly = true).getOrNull()
        if (!current()) return null
        val receipt = cached?.takeIf { it.success && it.source in setOf("atRestCached", "native") }
            ?: client.providerControls(owner.profile, provider, runtimeId = owner.runtimeId,
                allowWake = false).getOrNull()
            ?: return null
        if (!current() || !receipt.success || receipt.source !in setOf("native", "atRestCached")) return null
        val catalog = receipt.catalog
        val exactModel = catalog.configOptions.firstOrNull { it.id == "model" }?.choices.orEmpty().any { choice ->
            val row = choice as? JsonObject
            val keys = if (row == null) listOf(choice) else listOf(row["id"], row["value"], row["catalogKey"])
            keys.any { (it as? JsonPrimitive)?.contentOrNull == owner.modelId }
        } || owner.modelId in catalog.modelBoundControls
        if (!exactModel) return null
        val control = projectModelBoundDraftControls(catalog, owner.modelId)
            .map { it.toAgentControl() }.firstOrNull(::isExposedReasoningControl) ?: return null
        return TeamDotReasoningOption(owner, control.id, control.label, "", control.choices,
            control.selectedId?.takeIf { id -> control.choices.any { it.id == id } })
    }

    /**
     * Resolves the fast/low-latency model for Voice Calls, completely independent from Dot text chat.
     * Prioritizes lightweight/fast models (`flash-lite`, `nano`, `mini`, `flash`, `haiku`, `fast`, `lite`)
     * so voice calls stream back immediately instead of stalling on slow high-reasoning models.
     */
    fun resolveFastVoiceTarget(
        viewModel: ChatViewModel,
        config: TeamDotConfig,
        fallbackAgent: AgentKind,
        modelOptions: List<TeamDotModelOption> = collectAvailableModels(viewModel, fallbackAgent, selectedModelId = ""),
    ): TeamDotFastVoiceTarget {
        val allModels = modelOptions.filter { it.agentKind == fallbackAgent }
        if (!config.voiceAutoFastModel && config.voiceAgent != null && config.voiceModelId.isNotBlank()) {
            val matched = allModels.firstOrNull {
                it.agentKind == config.voiceAgent && it.modelId == config.voiceModelId
            }
            if (matched != null) {
                return TeamDotFastVoiceTarget(
                    agentKind = matched.agentKind,
                    modelId = matched.modelId,
                    displayName = matched.displayName,
                    autoSelected = false,
                )
            }
        }
        val bestFast = allModels
            .filter { it.modelId.isNotBlank() }
            .minByOrNull { fastModelLatencyScore(it.modelId, it.displayName) }
        return if (bestFast != null) {
            TeamDotFastVoiceTarget(
                agentKind = bestFast.agentKind,
                modelId = bestFast.modelId,
                displayName = bestFast.displayName,
                autoSelected = true,
            )
        } else {
            TeamDotFastVoiceTarget(
                agentKind = fallbackAgent,
                modelId = "",
                displayName = agentDisplayName(fallbackAgent),
                autoSelected = true,
            )
        }
    }

    private fun isExposedReasoningControl(control: AgentControl): Boolean =
        control.semantic == AgentControlCategory.REASONING &&
            control.type != AgentControlType.READ_ONLY &&
            control.choices.size >= 2

    private fun fastModelLatencyScore(modelId: String, displayName: String): Int {
        val key = "${modelId.lowercase()} ${displayName.lowercase()}"
        return when {
            "flash-lite" in key || "nano" in key -> 10
            "flash" in key || "haiku" in key -> 20
            "mini" in key || "lite" in key || "fast" in key || "spark" in key -> 30
            "sonnet" in key || "v3" in key || "coder" in key -> 50
            "pro" in key || "gpt-5" in key -> 70
            "opus" in key || "ultra" in key || "max" in key || "o1" in key || "o3" in key -> 90
            else -> 60
        }
    }
}

/** Use the same provider metadata as the native model sheets; preserve the CLI/model identity. */
internal fun dotModelManufacturer(kind: AgentKind, model: AiModel): String = when (kind) {
    AgentKind.AGY -> when (model.family) {
        ModelFamily.CLAUDE -> providerDisplayName(AgentKind.CLAUDE)
        ModelFamily.GEMINI -> providerDisplayName(AgentKind.AGY)
        ModelFamily.OTHER -> providerDisplayName(kind)
    }
    AgentKind.OPENCODE -> model.baseName.ifBlank {
        model.id.substringBefore('/', missingDelimiterValue = providerDisplayName(kind))
    }
    AgentKind.DSH -> model.description.ifBlank {
        model.id.substringBefore(':', missingDelimiterValue = providerDisplayName(kind))
    }
    else -> providerDisplayName(kind)
}
