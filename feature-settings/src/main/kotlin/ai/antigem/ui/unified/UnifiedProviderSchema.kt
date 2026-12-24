package ai.antigem.ui.unified

import ai.antigem.data.session.ConfigOption
import ai.antigem.data.session.ProviderCapabilities
import ai.antigem.data.session.ProviderControlCatalog
import ai.antigem.data.session.ProviderId
import ai.antigem.domain.model.AgentKind
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Single presentation lookup for [ProviderId] display metadata.
 *
 * Following the Vibe Kanban / Zed boundary, provider names and icons live only in this
 * descriptor table—all settings sections, form fields, and capability slots are rendered
 * generically from schema/catalog data with zero per-provider UI branches.
 */
data class UnifiedProviderDescriptor(
    val provider: ProviderId,
    val displayName: String,
    val agentKind: AgentKind? = null,
)

object UnifiedProviderRegistry {
    val all: List<UnifiedProviderDescriptor> = listOf(
        UnifiedProviderDescriptor(ProviderId.CLAUDE, "Claude Code", AgentKind.CLAUDE),
        UnifiedProviderDescriptor(ProviderId.CODEX, "Codex", AgentKind.CODEX),
        UnifiedProviderDescriptor(ProviderId.OPENCODE, "OpenCode", AgentKind.OPENCODE),
        UnifiedProviderDescriptor(ProviderId.DSH, "DeepSeek DSH", AgentKind.DSH),
        UnifiedProviderDescriptor(ProviderId.AGY, "Antigravity", AgentKind.AGY),
        UnifiedProviderDescriptor(ProviderId.PASEO, "Paseo", null),
        UnifiedProviderDescriptor(ProviderId.ACP, "ACP", null),
    )

    fun descriptorFor(provider: ProviderId): UnifiedProviderDescriptor =
        all.firstOrNull { it.provider == provider }
            ?: UnifiedProviderDescriptor(provider, provider.wire.replaceFirstChar { it.uppercase() })
}

enum class SelectDisplayStyle {
    AUTO,
    SEGMENTED,
    SHEET,
}

data class UnifiedSelectOption(
    val value: String,
    val label: String,
    val subtitle: String? = null,
    val groupLabel: String? = null,
)

data class UnifiedNumberPreset(
    val label: String,
    val value: Long?,
)

sealed interface UnifiedSettingField {
    val id: String
    val label: String
    val description: String?
    val lockedReason: String?

    data class ToggleField(
        override val id: String,
        override val label: String,
        override val description: String? = null,
        val value: Boolean,
        override val lockedReason: String? = null,
    ) : UnifiedSettingField

    data class SelectField(
        override val id: String,
        override val label: String,
        override val description: String? = null,
        val value: String?,
        val options: List<UnifiedSelectOption>,
        val nullable: Boolean = false,
        val nullLabel: String = "Default",
        val displayStyle: SelectDisplayStyle = SelectDisplayStyle.AUTO,
        override val lockedReason: String? = null,
    ) : UnifiedSettingField

    data class TextField(
        override val id: String,
        override val label: String,
        override val description: String? = null,
        val value: String,
        val placeholder: String = "",
        val secret: Boolean = false,
        val multiline: Boolean = false,
        override val lockedReason: String? = null,
    ) : UnifiedSettingField

    data class NumberField(
        override val id: String,
        override val label: String,
        override val description: String? = null,
        val value: Long?,
        val min: Long? = null,
        val max: Long? = null,
        val unit: String? = null,
        val presets: List<UnifiedNumberPreset> = emptyList(),
        override val lockedReason: String? = null,
    ) : UnifiedSettingField

    data class KeyValueField(
        override val id: String,
        override val label: String,
        override val description: String? = null,
        val entries: Map<String, String>,
        val keyPlaceholder: String = "KEY",
        val valuePlaceholder: String = "value",
        val secretValues: Boolean = false,
        override val lockedReason: String? = null,
    ) : UnifiedSettingField

    data class StringListField(
        override val id: String,
        override val label: String,
        override val description: String? = null,
        val items: List<String>,
        val itemPlaceholder: String = "Add item",
        override val lockedReason: String? = null,
    ) : UnifiedSettingField
}

data class UnifiedSettingSection(
    val id: String,
    val title: String,
    val description: String? = null,
    val collapsible: Boolean = false,
    val defaultExpanded: Boolean = true,
    val fields: List<UnifiedSettingField>,
)

enum class UnifiedActionCategory {
    MCP,
    HOOKS,
    RULES,
    MEMORY,
    INSTRUCTIONS,
    SCHEDULES,
    CUSTOM_PROVIDERS,
    WEB_CONSOLE,
}

data class UnifiedCapabilityAction(
    val id: String,
    val title: String,
    val subtitle: String,
    val category: UnifiedActionCategory,
    val badge: String? = null,
)

data class UnifiedSettingsSchema(
    val provider: ProviderId,
    val sections: List<UnifiedSettingSection>,
    val actions: List<UnifiedCapabilityAction> = emptyList(),
    val source: String = "native",
    val protocol: String? = null,
    val permissionModel: String? = null,
)

/**
 * Immutable draft buffer for schema-driven editing (modeled on Vibe Kanban's dirty-state + save bar).
 */
data class UnifiedSchemaDraftState(
    val schema: UnifiedSettingsSchema,
    val overrides: Map<String, Any?> = emptyMap(),
) {
    private val allFields: Map<String, UnifiedSettingField> =
        schema.sections.flatMap { it.fields }.associateBy { it.id }

    fun baselineValue(field: UnifiedSettingField): Any? = when (field) {
        is UnifiedSettingField.ToggleField -> field.value
        is UnifiedSettingField.SelectField -> field.value
        is UnifiedSettingField.TextField -> field.value
        is UnifiedSettingField.NumberField -> field.value
        is UnifiedSettingField.KeyValueField -> field.entries
        is UnifiedSettingField.StringListField -> field.items
    }

    fun currentValue(field: UnifiedSettingField): Any? =
        if (overrides.containsKey(field.id)) overrides[field.id] else baselineValue(field)

    fun withValue(fieldId: String, newValue: Any?): UnifiedSchemaDraftState {
        val field = allFields[fieldId] ?: return this
        val next = overrides.toMutableMap()
        if (baselineValue(field) == newValue) {
            next.remove(fieldId)
        } else {
            next[fieldId] = newValue
        }
        return copy(overrides = next)
    }

    fun discard(): UnifiedSchemaDraftState = copy(overrides = emptyMap())

    val isDirty: Boolean get() = overrides.isNotEmpty()

    val validationErrors: Map<String, String>
        get() {
            val errors = LinkedHashMap<String, String>()
            for ((id, field) in allFields) {
                when (field) {
                    is UnifiedSettingField.NumberField -> {
                        val current = currentValue(field) as? Long
                        if (current != null) {
                            if (field.min != null && current < field.min) {
                                errors[id] = "Must be at least ${field.min}"
                            } else if (field.max != null && current > field.max) {
                                errors[id] = "Must be at most ${field.max}"
                            }
                        }
                    }
                    is UnifiedSettingField.KeyValueField -> {
                        @Suppress("UNCHECKED_CAST")
                        val map = currentValue(field) as? Map<String, String> ?: emptyMap()
                        if (map.keys.any { it.isBlank() }) {
                            errors[id] = "Keys cannot be blank"
                        }
                    }
                    else -> Unit
                }
            }
            return errors
        }

    fun dirtyJsonPatch(): Map<String, JsonElement> {
        val patch = LinkedHashMap<String, JsonElement>()
        for ((id, raw) in overrides) {
            patch[id] = toJsonElement(raw)
        }
        return patch
    }

    private fun toJsonElement(raw: Any?): JsonElement = when (raw) {
        null -> JsonNull
        is Boolean -> JsonPrimitive(raw)
        is Number -> JsonPrimitive(raw)
        is String -> JsonPrimitive(raw)
        is List<*> -> JsonArray(raw.map { toJsonElement(it) })
        is Map<*, *> -> JsonObject(raw.entries.associate { (k, v) -> k.toString() to toJsonElement(v) })
        else -> JsonPrimitive(raw.toString())
    }
}

/**
 * Pure mapper from Rust `/api/v2/providers/controls` + `/api/v2/providers` into [UnifiedSettingsSchema].
 * Contains zero provider-name branches.
 */
object UnifiedProviderSchemaMapper {

    private val coreCategories = setOf("model", "mode", "thought_level", "reasoning", "speed", "permission", "review")

    fun fromCatalog(
        provider: ProviderId,
        catalog: ProviderControlCatalog?,
        capabilities: ProviderCapabilities? = null,
        source: String = "native",
    ): UnifiedSettingsSchema {
        val options = catalog?.configOptions.orEmpty()
        val coreFields = mutableListOf<UnifiedSettingField>()
        val advancedFields = mutableListOf<UnifiedSettingField>()

        for (opt in options) {
            val field = mapOption(opt)
            val cat = opt.category.trim().lowercase()
            if (cat in coreCategories) {
                coreFields += field
            } else {
                advancedFields += field
            }
        }

        val sections = buildList {
            if (coreFields.isNotEmpty()) {
                add(
                    UnifiedSettingSection(
                        id = "runtime_controls",
                        title = "Model & Runtime Controls",
                        description = "Synced directly from the unified Rust control catalog",
                        collapsible = false,
                        defaultExpanded = true,
                        fields = coreFields,
                    )
                )
            }
            if (advancedFields.isNotEmpty()) {
                add(
                    UnifiedSettingSection(
                        id = "advanced_options",
                        title = "Additional Options",
                        description = "Provider-advertised configuration parameters",
                        collapsible = coreFields.isNotEmpty(),
                        defaultExpanded = coreFields.isEmpty(),
                        fields = advancedFields,
                    )
                )
            }
        }

        val actions = capabilities?.let(::buildCapabilityActions).orEmpty()

        return UnifiedSettingsSchema(
            provider = provider,
            sections = sections,
            actions = actions,
            source = source,
            protocol = capabilities?.protocol?.takeIf { it.isNotBlank() },
            permissionModel = capabilities?.permissionModel?.takeIf { it.isNotBlank() },
        )
    }

    private fun mapOption(option: ConfigOption): UnifiedSettingField {
        val label = option.label.ifBlank { option.id }
        val desc = option.description?.takeIf { it.isNotBlank() }
        val rawPrim = option.value as? JsonPrimitive
        val isBooleanControl = option.controlType.equals("boolean", ignoreCase = true) ||
            (rawPrim != null && !rawPrim.isString && rawPrim.booleanOrNull != null && option.choices.isEmpty())

        if (isBooleanControl) {
            val boolVal = rawPrim?.booleanOrNull
                ?: rawPrim?.contentOrNull?.equals("true", ignoreCase = true)
                ?: false
            return UnifiedSettingField.ToggleField(
                id = option.id,
                label = label,
                description = desc,
                value = boolVal,
            )
        }

        val parsedChoices = parseChoices(option.choices)
        if (parsedChoices.isNotEmpty()) {
            val selected = (option.value as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            val hasGroups = parsedChoices.any { !it.groupLabel.isNullOrBlank() }
            val style = when {
                hasGroups || parsedChoices.size > 4 -> SelectDisplayStyle.SHEET
                parsedChoices.all { it.label.length <= 12 } && parsedChoices.size in 2..4 -> SelectDisplayStyle.SEGMENTED
                else -> SelectDisplayStyle.SHEET
            }
            return UnifiedSettingField.SelectField(
                id = option.id,
                label = label,
                description = desc,
                value = selected,
                options = parsedChoices,
                nullable = selected == null,
                displayStyle = style,
            )
        }

        val prim = option.value as? JsonPrimitive
        if (prim != null && !prim.isString && prim.longOrNull != null) {
            return UnifiedSettingField.NumberField(
                id = option.id,
                label = label,
                description = desc,
                value = prim.longOrNull,
            )
        }

        return UnifiedSettingField.TextField(
            id = option.id,
            label = label,
            description = desc,
            value = prim?.contentOrNull.orEmpty(),
        )
    }

    private fun parseChoices(rawChoices: List<JsonElement>): List<UnifiedSelectOption> {
        val result = mutableListOf<UnifiedSelectOption>()
        for (el in rawChoices) {
            when (el) {
                is JsonPrimitive -> {
                    val v = el.contentOrNull?.trim().orEmpty()
                    if (v.isNotEmpty()) result += UnifiedSelectOption(value = v, label = v)
                }
                is JsonObject -> {
                    val nested = el["options"] as? JsonArray
                    if (nested != null) {
                        val groupName = (el["name"] as? JsonPrimitive)?.contentOrNull
                            ?: (el["label"] as? JsonPrimitive)?.contentOrNull
                        for (child in nested) {
                            parseSingleChoiceObject(child, groupName)?.let { result += it }
                        }
                    } else {
                        parseSingleChoiceObject(el, null)?.let { result += it }
                    }
                }
                else -> Unit
            }
        }
        return result
    }

    private fun parseSingleChoiceObject(el: JsonElement, groupLabel: String?): UnifiedSelectOption? {
        return when (el) {
            is JsonPrimitive -> {
                val v = el.contentOrNull?.trim().orEmpty()
                if (v.isEmpty()) null else UnifiedSelectOption(value = v, label = v, groupLabel = groupLabel)
            }
            is JsonObject -> {
                val value = (el["value"] as? JsonPrimitive)?.contentOrNull
                    ?: (el["id"] as? JsonPrimitive)?.contentOrNull
                    ?: return null
                val label = (el["label"] as? JsonPrimitive)?.contentOrNull
                    ?: (el["name"] as? JsonPrimitive)?.contentOrNull
                    ?: value
                val subtitle = (el["description"] as? JsonPrimitive)?.contentOrNull
                    ?.takeIf { it.isNotBlank() }
                UnifiedSelectOption(value = value, label = label, subtitle = subtitle, groupLabel = groupLabel)
            }
            else -> null
        }
    }

    private fun buildCapabilityActions(cap: ProviderCapabilities): List<UnifiedCapabilityAction> {
        val s = cap.settings
        return buildList {
            if (cap.supportsMcp) {
                add(UnifiedCapabilityAction("mcp", "MCP Servers", "Manage connected Model Context Protocol tools", UnifiedActionCategory.MCP))
            }
            if (s.supportsCustomProviders) {
                add(UnifiedCapabilityAction("custom_providers", "Custom Endpoints", "Configure custom API base URLs and routes", UnifiedActionCategory.CUSTOM_PROVIDERS))
            }
            if (s.supportsMemory) {
                add(UnifiedCapabilityAction("memory", "Memory", "View and manage provider-native memory files", UnifiedActionCategory.MEMORY))
            }
            if (s.supportsInstructions) {
                add(UnifiedCapabilityAction("instructions", "Instructions", "Edit system and workspace instructions", UnifiedActionCategory.INSTRUCTIONS))
            }
            if (s.supportsHooks) {
                add(UnifiedCapabilityAction("hooks", "Hooks", "Configure lifecycle automation hooks", UnifiedActionCategory.HOOKS))
            }
            if (s.supportsRules) {
                add(UnifiedCapabilityAction("rules", "Rules", "Manage permission and execution rules", UnifiedActionCategory.RULES))
            }
            if (s.supportsSchedules) {
                add(UnifiedCapabilityAction("schedules", "Schedules", "Manage recurring scheduled runs", UnifiedActionCategory.SCHEDULES))
            }
            if (s.supportsWebConsole) {
                add(UnifiedCapabilityAction("web_console", "Web Console", "Open the runtime's local diagnostic console", UnifiedActionCategory.WEB_CONSOLE))
            }
        }
    }
}
