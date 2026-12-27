package ai.antigem.ui.opencode

import ai.antigem.core.resources.R
import ai.antigem.data.agent.opencode.OpenCodeSessionFacade
import ai.antigem.domain.model.AiModel
import ai.antigem.ui.models.GroupedModelChoiceSheet
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle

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

    GroupedModelChoiceSheet(
        groups = groups,
        modelCount = pickerModels.size,
        selectedModelId = selectedBase,
        refreshing = refreshing,
        onRefresh = { backend.refreshChatModels() },
        onDismiss = onDismiss,
        onSelect = { model ->
            if (backend.currentConversation.value?.id == conversationId &&
                backend.chatAvailableModels.value.any { it.id == model.id } &&
                model.id != selectedBase
            ) {
                backend.selectModel(model.id)
            }
        },
        error = error,
        titleFor = { model -> model.displayName.ifBlank { model.id.substringAfter('/') } },
        descriptionFor = { provider, model ->
            val title = model.displayName.ifBlank { model.id.substringAfter('/') }
            val metadata = model.description.removePrefix(provider).trimStart(' ', '·')
            val rawId = model.id.substringAfter('/').takeIf {
                it.isNotBlank() && !it.equals(title, ignoreCase = true) && !metadata.contains(it, ignoreCase = true)
            }
            buildList {
                if (metadata.isNotBlank()) add(metadata)
                if (model.isDefault) add(stringResource(R.string.codex_chat_ui_default_suffix).trimStart(' ', '·'))
                if (rawId != null) add(rawId)
            }.joinToString(" · ")
        },
        footerActionTitle = stringResource(R.string.open_code_model_sheet_configure_providers),
        footerActionSubtitle = stringResource(R.string.open_code_model_sheet_connect_providers_or_add_an_openai_compatible),
        onFooterAction = onOpenSettings,
        footerActionKey = "providers",
    )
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
