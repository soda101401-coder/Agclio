package ai.antigem.ui.dsh

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import ai.antigem.protocol.dsh.DshModelCatalog
import ai.antigem.protocol.dsh.DshSettingsNamespace
import ai.antigem.protocol.dsh.DshSettingsOp
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsPickerSubPage
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject

private data class SubagentModelRoute(
    val provider: String,
    val model: String
) {
    val key: String get() = "$provider\u0000$model"
}

private data class SubagentModelChoice(
    val route: SubagentModelRoute,
    val providerName: String,
    val modelName: String,
    val available: Boolean
)

// ── 2. Subagent Limits & Model Selection ────────────────────────────────────

@Composable
internal fun SubagentSettingsCard(
    limitsNs: DshSettingsNamespace?,
    modelNs: DshSettingsNamespace?,
    modelCatalog: DshModelCatalog,
    saving: Boolean,
    anySaving: Boolean,
    onSave: (limitOps: List<DshSettingsOp>, modelOps: List<DshSettingsOp>) -> Unit
) {
    val available = limitsNs != null || modelNs != null
    val writable = listOfNotNull(limitsNs, modelNs).all { it.writable }
    val disabled = !available || !writable || anySaving

    val savedMaxDepth = limitsNs?.value.intField("maxDepth")?.toString().orEmpty()
    val savedMaxActive = limitsNs?.value.intField("maxActiveSubagents")?.toString().orEmpty()

    val savedModelEnabled = modelNs?.value.booleanField("enabled") ?: false
    val savedAllowedModels = remember(modelNs?.revision, modelNs?.value) {
        modelNs?.value.routeListField("allowedModels")
    }
    val savedDefaultModel = remember(modelNs?.revision, modelNs?.value) {
        modelNs?.value.routeField("defaultModel")
    }

    var maxDepthText by remember(limitsNs?.revision, savedMaxDepth) { mutableStateOf(savedMaxDepth) }
    var maxActiveText by remember(limitsNs?.revision, savedMaxActive) { mutableStateOf(savedMaxActive) }
    var modelEnabled by remember(modelNs?.revision, savedModelEnabled) { mutableStateOf(savedModelEnabled) }
    var allowedKeys by remember(modelNs?.revision, savedAllowedModels) {
        mutableStateOf(savedAllowedModels.map { it.key }.toSet())
    }
    var defaultModel by remember(modelNs?.revision, savedDefaultModel) { mutableStateOf(savedDefaultModel) }
    var showDefaultPicker by remember { mutableStateOf(false) }
    val inheritModel = stringResource(R.string.agclio_dsh_engine_inherit)
    val inheritDetail = stringResource(R.string.agclio_dsh_engine_inherit_detail)

    // Join live catalog with stored routes so unavailable saved routes remain removable.
    val allChoices = remember(modelCatalog, savedAllowedModels, savedDefaultModel) {
        val seen = LinkedHashSet<String>()
        val result = mutableListOf<SubagentModelChoice>()
        modelCatalog.providers.forEach { provider ->
            provider.models.forEach { model ->
                val route = SubagentModelRoute(provider = model.providerId, model = model.modelId)
                if (seen.add(route.key)) {
                    result += SubagentModelChoice(
                        route = route,
                        providerName = model.providerName.ifBlank { provider.name },
                        modelName = model.displayName.ifBlank { model.modelId },
                        available = provider.available
                    )
                }
            }
        }
        (savedAllowedModels + listOfNotNull(savedDefaultModel)).forEach { route ->
            if (seen.add(route.key)) {
                result += SubagentModelChoice(
                    route = route,
                    providerName = route.provider,
                    modelName = route.model,
                    available = false
                )
            }
        }
        result
    }
    val choiceByKey = remember(allChoices) { allChoices.associateBy { it.route.key } }

    val maxDepthTrimmed = maxDepthText.trim()
    val parsedMaxDepth = maxDepthTrimmed.toIntOrNull()
    val maxDepthInvalid = maxDepthTrimmed.isNotEmpty() && (parsedMaxDepth == null || parsedMaxDepth < 0)

    val maxActiveTrimmed = maxActiveText.trim()
    val parsedMaxActive = maxActiveTrimmed.toIntOrNull()
    val maxActiveInvalid = maxActiveTrimmed.isNotEmpty() && (parsedMaxActive == null || parsedMaxActive < 1)

    val allowedRequiredError = modelNs != null && modelEnabled && allowedKeys.isEmpty()

    val limitsDirty = limitsNs != null && (maxDepthTrimmed != savedMaxDepth || maxActiveTrimmed != savedMaxActive)
    val savedAllowedKeySet = remember(savedAllowedModels) { savedAllowedModels.map { it.key }.toSet() }
    val modelsDirty = modelNs != null && (
        modelEnabled != savedModelEnabled ||
            allowedKeys != savedAllowedKeySet ||
            defaultModel != savedDefaultModel
        )
    val isDirty = limitsDirty || modelsDirty
    val isInvalid = maxDepthInvalid || maxActiveInvalid || allowedRequiredError

    SettingsContentCard {
        EditorStatusRow(
            subtitle = stringResource(R.string.agclio_dsh_engine_subagents_desc),
            badge = when {
                !available -> stringResource(R.string.agclio_dsh_engine_not_loaded) to DsStatusTone.NEUTRAL
                !writable -> stringResource(R.string.agclio_dsh_engine_read_only) to DsStatusTone.WARNING
                isDirty -> stringResource(R.string.agclio_dsh_engine_unsaved) to DsStatusTone.WARNING
                else -> null
            }
        )

        if (!available) {
            Text(
                stringResource(R.string.agclio_dsh_engine_sub_unavailable),
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            return@SettingsContentCard
        }

        if (limitsNs != null) {
            DsHairlineDivider()
            DsTextField(
                value = maxDepthText,
                onValueChange = { maxDepthText = it },
                label = stringResource(R.string.agclio_dsh_engine_max_depth),
                placeholder = limitsNs.base.intField("maxDepth")?.let { stringResource(R.string.agclio_dsh_engine_default_value, it) } ?: stringResource(R.string.agclio_dsh_engine_blank_default),
                supportingText = if (maxDepthInvalid) stringResource(R.string.agclio_dsh_engine_depth_invalid) else stringResource(R.string.agclio_dsh_engine_depth_help),
                isError = maxDepthInvalid,
                enabled = !disabled,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
            )
            DsTextField(
                value = maxActiveText,
                onValueChange = { maxActiveText = it },
                label = stringResource(R.string.agclio_dsh_engine_max_active),
                placeholder = limitsNs.base.intField("maxActiveSubagents")?.let { stringResource(R.string.agclio_dsh_engine_default_value, it) } ?: stringResource(R.string.agclio_dsh_engine_blank_default),
                supportingText = if (maxActiveInvalid) stringResource(R.string.agclio_dsh_engine_active_invalid) else stringResource(R.string.agclio_dsh_engine_active_help),
                isError = maxActiveInvalid,
                enabled = !disabled,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
            )
        }

        if (modelNs != null) {
            DsHairlineDivider()

            // Default model selector row
            val defaultChoice = defaultModel?.let { choiceByKey[it.key] }
            val defaultLabel = when {
                defaultModel == null -> inheritModel
                defaultChoice != null -> "${defaultChoice.providerName} / ${defaultChoice.modelName}"
                else -> "${defaultModel!!.provider} / ${defaultModel!!.model}"
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = !disabled) { showDefaultPicker = true }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(stringResource(R.string.agclio_dsh_engine_default_model), style = AgclioDesign.typography.rowTitle)
                    Text(
                        defaultLabel,
                        style = AgclioDesign.typography.rowSubtitle,
                        color = AppColors.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        stringResource(R.string.agclio_dsh_engine_default_model_help),
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                DsButton(
                    text = stringResource(R.string.agclio_dsh_engine_choose),
                    kind = DsButtonKind.SECONDARY,
                    enabled = !disabled,
                    onClick = { showDefaultPicker = true }
                )
            }

            DsHairlineDivider()

            // Allow agents to choose models toggle
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(stringResource(R.string.agclio_dsh_engine_allow_choice), style = AgclioDesign.typography.rowTitle)
                    Text(
                        if (modelEnabled) {
                            stringResource(R.string.agclio_dsh_engine_choice_enabled)
                        } else {
                            stringResource(R.string.agclio_dsh_engine_choice_disabled)
                        },
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                DsSwitch(
                    checked = modelEnabled,
                    enabled = !disabled,
                    onCheckedChange = { modelEnabled = it }
                )
            }

            if (modelEnabled) {
                Text(stringResource(R.string.agclio_dsh_engine_allowed_models), style = MaterialTheme.typography.labelLarge)
                if (allChoices.isEmpty()) {
                    Text(
                        stringResource(R.string.agclio_dsh_engine_empty_models),
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        allChoices.forEach { choice ->
                            val checked = choice.route.key in allowedKeys
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(enabled = !disabled) {
                                        allowedKeys = if (checked) allowedKeys - choice.route.key
                                        else allowedKeys + choice.route.key
                                    }
                                    .padding(vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                DsCheckbox(
                                    checked = checked,
                                    enabled = !disabled,
                                    onCheckedChange = { next ->
                                        allowedKeys = if (next) allowedKeys + choice.route.key
                                        else allowedKeys - choice.route.key
                                    }
                                )
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        choice.modelName,
                                        style = AgclioDesign.typography.rowTitle,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        "${choice.providerName} · ${choice.route.model}",
                                        style = AgclioDesign.typography.rowSubtitle.copy(fontFamily = FontFamily.Monospace),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                if (!choice.available) {
                                    DsStatusPill(label = stringResource(R.string.agclio_dsh_engine_unavailable_model), tone = DsStatusTone.WARNING)
                                }
                            }
                        }
                    }
                }
                if (allowedRequiredError) {
                    Text(
                        stringResource(R.string.agclio_dsh_engine_choose_at_least_one),
                        style = AgclioDesign.typography.rowSubtitle,
                        color = AppColors.danger
                    )
                }
            }
        }

        SectionActionRow(
            saving = saving,
            canSave = !disabled && isDirty && !isInvalid,
            canDiscard = !anySaving && isDirty,
            onDiscard = {
                maxDepthText = savedMaxDepth
                maxActiveText = savedMaxActive
                modelEnabled = savedModelEnabled
                allowedKeys = savedAllowedKeySet
                defaultModel = savedDefaultModel
            },
            onSave = {
                val limitOps = buildList {
                    if (limitsNs != null) {
                        if (maxDepthTrimmed != savedMaxDepth) {
                            if (maxDepthTrimmed.isEmpty()) add(DshSettingsOp.Unset(listOf("maxDepth")))
                            else parsedMaxDepth?.let { add(DshSettingsOp.Set(listOf("maxDepth"), JsonPrimitive(it))) }
                        }
                        if (maxActiveTrimmed != savedMaxActive) {
                            if (maxActiveTrimmed.isEmpty()) add(DshSettingsOp.Unset(listOf("maxActiveSubagents")))
                            else parsedMaxActive?.let {
                                add(DshSettingsOp.Set(listOf("maxActiveSubagents"), JsonPrimitive(it)))
                            }
                        }
                    }
                }
                val modelOps = buildList {
                    if (modelNs != null && modelsDirty) {
                        // Write only changed fields; other effective values may be inherited.
                        if (modelEnabled != savedModelEnabled) {
                            add(DshSettingsOp.Set(listOf("enabled"), JsonPrimitive(modelEnabled)))
                        }
                        if (allowedKeys != savedAllowedKeySet) add(
                            DshSettingsOp.Set(
                                path = listOf("allowedModels"),
                                value = buildJsonArray {
                                    allowedKeys.mapNotNull { key -> choiceByKey[key]?.route }.forEach { route ->
                                        add(
                                            buildJsonObject {
                                                put("provider", JsonPrimitive(route.provider))
                                                put("model", JsonPrimitive(route.model))
                                            }
                                        )
                                    }
                                }
                            )
                        )
                        if (defaultModel != savedDefaultModel) {
                            val chosen = defaultModel
                            if (chosen == null) {
                                add(DshSettingsOp.Unset(listOf("defaultModel")))
                            } else {
                                add(
                                    DshSettingsOp.Set(
                                        path = listOf("defaultModel"),
                                        value = buildJsonObject {
                                            put("provider", JsonPrimitive(chosen.provider))
                                            put("model", JsonPrimitive(chosen.model))
                                        }
                                    )
                                )
                            }
                        }
                    }
                }
                onSave(limitOps, modelOps)
            }
        )
    }

    if (showDefaultPicker) {
        SettingsPickerSubPage(
            title = stringResource(R.string.agclio_dsh_engine_model_picker),
            items = listOf(null) + allChoices,
            onBack = { showDefaultPicker = false },
            onSelect = { choice ->
                defaultModel = choice?.route
                showDefaultPicker = false
            },
            itemTitle = { choice -> choice?.modelName ?: inheritModel },
            itemSubtitle = { choice ->
                choice?.let { "${it.providerName} · ${it.route.model}" } ?: inheritDetail
            },
            isSelected = { choice ->
                if (choice == null) defaultModel == null else defaultModel?.key == choice.route.key
            },
            itemTrailing = { choice ->
                if (choice != null && !choice.available) {
                    DsStatusPill(label = stringResource(R.string.agclio_dsh_engine_unavailable_model), tone = DsStatusTone.WARNING)
                }
            },
            searchPlaceholder = stringResource(R.string.agclio_dsh_engine_search_models),
            emptyTitle = stringResource(R.string.agclio_dsh_engine_no_models)
        )
    }
}

private fun JsonObject?.routeField(key: String): SubagentModelRoute? {
    val obj = this?.get(key) as? JsonObject ?: return null
    val provider = obj.stringField("provider")?.takeIf { it.isNotBlank() } ?: return null
    val model = obj.stringField("model")?.takeIf { it.isNotBlank() } ?: return null
    return SubagentModelRoute(provider = provider, model = model)
}

private fun JsonObject?.routeListField(key: String): List<SubagentModelRoute> {
    val arr = this?.get(key) as? JsonArray ?: return emptyList()
    return arr.mapNotNull { elem ->
        val obj = elem as? JsonObject ?: return@mapNotNull null
        val provider = obj.stringField("provider")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val model = obj.stringField("model")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        SubagentModelRoute(provider = provider, model = model)
    }
}
