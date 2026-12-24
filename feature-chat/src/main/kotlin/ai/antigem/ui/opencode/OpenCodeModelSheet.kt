package ai.antigem.ui.opencode

import ai.antigem.core.resources.R
import ai.antigem.data.agent.opencode.OpenCodeSessionFacade
import ai.antigem.domain.model.AiModel
import ai.antigem.ui.components.ModelBrandLogo
import ai.antigem.ui.components.BrandLogoTone
import androidx.compose.ui.unit.dp
import ai.antigem.ui.models.ModelChoiceAction
import ai.antigem.ui.models.ModelChoiceGroupLabel
import ai.antigem.ui.models.ModelChoiceMessage
import ai.antigem.ui.models.ModelChoiceRow
import ai.antigem.ui.models.ModelChoiceSheet
import ai.antigem.ui.models.modelMatches
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource

@Composable
fun OpenCodeModelSheet(backend: OpenCodeSessionFacade, onOpenSettings: () -> Unit, onDismiss: () -> Unit) {
    val models by backend.chatAvailableModels.collectAsStateWithLifecycle()
    val selected by backend.selectedModelId.collectAsStateWithLifecycle()
    val refreshing by backend.chatIsRefreshingModels.collectAsStateWithLifecycle()
    val error by backend.chatModelsError.collectAsStateWithLifecycle()
    val speedBases by remember(backend) { backend.observeSpeedBaseIds() }.collectAsStateWithLifecycle(initialValue = emptyMap())
    val (pickerModels, selectedBase) = rememberOpenCodeModelChoices(speedBases, models, selected)
    val groups = remember(pickerModels) { pickerModels.groupBy { it.baseName.ifBlank { it.id.substringBefore('/') } } }
    val conversation by backend.currentConversation.collectAsStateWithLifecycle()
    val conversationId = conversation?.id
    LaunchedEffect(backend, conversationId) { backend.refreshChatModels() }

    ModelChoiceSheet(onDismiss, refreshing, { backend.refreshChatModels() }, modelCount = pickerModels.size) { query, noMatches, choose ->
        if (error != null) item("error") { ModelChoiceMessage(error.orEmpty(), error = true) }
        var first = true
        groups.forEach { (provider, modelsInGroup) ->
            val shown = modelsInGroup.filter { modelMatches(query, provider, it.displayName, it.id, it.description) }
            if (shown.isNotEmpty()) {
                val firstGroup = first
                first = false
                item("provider:$provider") { ModelChoiceGroupLabel(provider, shown.size, firstGroup) }
                itemsIndexed(shown, key = { _, model -> "model:${model.id}" }, contentType = { _, _ -> "model" }) { index, model ->
                    val title = model.displayName.ifBlank { model.id.substringAfter('/') }
                    val metadata = model.description.removePrefix(provider).trimStart(' ', '·')
                    val rawId = model.id.substringAfter('/').takeIf {
                        it.isNotBlank() && !it.equals(title, ignoreCase = true) && !metadata.contains(it, ignoreCase = true)
                    }
                    val description = buildList {
                        if (metadata.isNotBlank()) add(metadata)
                        if (model.isDefault) add(stringResource(R.string.codex_chat_ui_default_suffix).trimStart(' ', '·'))
                        if (rawId != null) add(rawId)
                    }.joinToString(" · ")
                    ModelChoiceRow(title, description, index, shown.size, model.id == selectedBase, {
                        choose {
                            if (backend.currentConversation.value?.id == conversationId &&
                                backend.chatAvailableModels.value.any { it.id == model.id } &&
                                model.id != selectedBase) backend.selectModel(model.id)
                        }
                    }, leading = {
                        ModelBrandLogo(modelId = model.id, displayName = model.displayName,
                            size = ai.antigem.ui.components.BrandLogoSizes.Menu, tone = BrandLogoTone.BrandColor)
                    })
                }
            }
        }
        if (first && error == null) item("empty") {
            ModelChoiceMessage(if (query.isNotEmpty()) noMatches else stringResource(R.string.main_ui_no_models_loaded))
        }
        item("providers") {
            ModelChoiceAction(
                title = stringResource(R.string.open_code_model_sheet_configure_providers),
                subtitle = stringResource(R.string.open_code_model_sheet_connect_providers_or_add_an_openai_compatible),
            ) {
                onDismiss()
                onOpenSettings()
            }
        }
    }
}

/** Native speed entries share their base model row in both model pickers. */
@Composable
internal fun rememberOpenCodeModelChoices(
    speedBases: Map<String, String>,
    models: List<AiModel>,
    selected: String,
): Pair<List<AiModel>, String> {
    val pickerModels = remember(models, speedBases) {
        val ids = models.map { it.id }.toSet()
        models.filter { speedBases[it.id] !in ids }
    }
    val selectedBase = speedBases[selected]?.takeIf { base -> pickerModels.any { it.id == base } } ?: selected
    return pickerModels to selectedBase
}
