package ai.antigem.data.agent.paseo

/** A request description kept independent from Android/JSON so the wire contract is unit-testable. */
enum class PaseoStartupPolicy {
    DISCOVERY_ONLY,
    MANAGED;

    companion object {
        fun fromStored(value: String?): PaseoStartupPolicy =
            entries.firstOrNull { it.name == value } ?: DISCOVERY_ONLY
    }
}

data class PaseoSelectionState(
    val hostId: String? = null,
    val workspaceId: String? = null,
    val provider: String? = null,
    val model: String? = null,
    val profileId: String? = null,
    val modeId: String? = null,
    val thinkingOptionId: String? = null,
    /** Raw provider options JSON. Keeping it raw preserves additive official values and nesting. */
    val featuresJson: String = "{}"
)

object PaseoSelectionPersistence {
    private const val HOST = "selected_host"
    private const val WORKSPACE = "selected_workspace"
    private const val PROVIDER = "selected_provider"
    private const val MODEL = "selected_model"
    private const val PROFILE = "selected_profile"
    private const val MODE = "selected_mode"
    private const val THINKING = "selected_thinking"
    private const val FEATURES = "selected_features_json"

    fun encode(state: PaseoSelectionState): Map<String, String> = buildMap {
        state.hostId?.takeIf(String::isNotBlank)?.let { put(HOST, it) }
        state.workspaceId?.takeIf(String::isNotBlank)?.let { put(WORKSPACE, it) }
        state.provider?.takeIf(String::isNotBlank)?.let { put(PROVIDER, it) }
        state.model?.takeIf(String::isNotBlank)?.let { put(MODEL, it) }
        state.profileId?.takeIf(String::isNotBlank)?.let { put(PROFILE, it) }
        state.modeId?.takeIf(String::isNotBlank)?.let { put(MODE, it) }
        state.thinkingOptionId?.takeIf(String::isNotBlank)?.let { put(THINKING, it) }
        put(FEATURES, state.featuresJson.ifBlank { "{}" })
    }

    fun decode(values: Map<String, String?>): PaseoSelectionState = PaseoSelectionState(
        hostId = values[HOST].notBlankOrNull(),
        workspaceId = values[WORKSPACE].notBlankOrNull(),
        provider = values[PROVIDER].notBlankOrNull(),
        model = values[MODEL].notBlankOrNull(),
        profileId = values[PROFILE].notBlankOrNull(),
        modeId = values[MODE].notBlankOrNull(),
        thinkingOptionId = values[THINKING].notBlankOrNull(),
        featuresJson = values[FEATURES].notBlankOrNull() ?: "{}"
    )

    fun keys(): Set<String> = setOf(HOST, WORKSPACE, PROVIDER, MODEL, PROFILE, MODE, THINKING, FEATURES)

    private fun String?.notBlankOrNull(): String? = this?.takeIf(String::isNotBlank)
}

data class PaseoHostInput(
    val connection: String,
    val label: String? = null,
    val metadata: Map<String, String> = emptyMap(),
    val sourceKey: String? = null
)

data class PaseoAgentSettings(
    val provider: String,
    val model: String? = null,
    val modeId: String? = null,
    val thinkingOptionId: String? = null,
    val features: Map<String, Any?> = emptyMap()
)

data class PaseoAgentProfile(
    val id: String,
    val name: String,
    val provider: String,
    val model: String?,
    val modeId: String?,
    val thinkingOptionId: String?,
    val options: Map<String, Any?>?,
    val notes: String? = null
) {
    fun toAgentSettings(): PaseoAgentSettings = PaseoAgentSettings(
        provider = provider,
        model = model,
        modeId = modeId,
        thinkingOptionId = thinkingOptionId,
        features = options.orEmpty()
    )
}

