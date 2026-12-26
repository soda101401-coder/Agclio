package ai.antigem.ui.dsh

import ai.antigem.core.resources.R
import ai.antigem.data.agent.dsh.DshAccountManager
import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.ui.components.BrandLogoSizes
import ai.antigem.ui.components.BrandLogoTone
import ai.antigem.ui.components.ModelBrandLogo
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
fun DshModelSheet(
    backend: DshChatBackend,
    onSelectModel: (String) -> Unit,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit
) {
    val models by backend.availableModels.collectAsStateWithLifecycle()
    val selected by backend.selectedModelId.collectAsStateWithLifecycle()
    val refreshing by backend.isRefreshingModels.collectAsStateWithLifecycle()
    val connected by backend.connected.collectAsStateWithLifecycle()
    val accountState by backend.accountState.collectAsStateWithLifecycle()
    val error by backend.conversationError.collectAsStateWithLifecycle()

    val groups = remember(models) {
        models.groupBy { model ->
            model.description.takeIf { it.isNotBlank() }
                ?: model.id.substringBefore(':', missingDelimiterValue = "DeepSeek")
        }
    }

    LaunchedEffect(backend) {
        if (backend.availableModels.value.isEmpty() || !backend.connected.value) {
            backend.refreshModels()
        }
    }

    ModelChoiceSheet(
        onDismiss = onDismiss,
        refreshing = refreshing,
        onRefresh = { backend.refreshModels() },
        modelCount = models.size
    ) { query, noMatches, choose ->
        if (!error.isNullOrBlank()) {
            item("error") { ModelChoiceMessage(error.orEmpty(), error = true) }
        }
        var first = true
        groups.forEach { (provider, modelsInGroup) ->
            val shown = modelsInGroup.filter {
                modelMatches(query, provider, it.displayName, it.id, it.description)
            }
            if (shown.isNotEmpty()) {
                val firstGroup = first
                first = false
                item("provider:$provider") { ModelChoiceGroupLabel(provider, shown.size, firstGroup) }
                itemsIndexed(
                    shown,
                    key = { _, model -> "model:${model.id}" },
                    contentType = { _, _ -> "model" }
                ) { index, model ->
                    val title = model.displayName.ifBlank { model.id.substringAfter(':') }
                    val rawId = model.id.substringAfter(':').takeIf {
                        it.isNotBlank() && !it.equals(title, ignoreCase = true)
                    }
                    val meta = buildList {
                        model.nativeMaxTokens?.takeIf { it > 0 }?.let { tokens ->
                            val count = if (tokens >= 1000) "${tokens / 1000}K" else "$tokens"
                            add(stringResource(R.string.dsh_model_picker_context, count))
                        }
                        if (model.supportsThinking) add(stringResource(R.string.dsh_model_picker_reasoning))
                        if (model.supportsImages == true) add(stringResource(R.string.dsh_model_picker_images))
                        if (model.isDefault) add(stringResource(R.string.dsh_model_picker_default))
                        if (rawId != null) add(rawId)
                    }.joinToString(" · ")
                    ModelChoiceRow(
                        title = title,
                        description = meta,
                        index = index,
                        count = shown.size,
                        selected = model.id == selected,
                        onSelect = {
                            choose {
                                if (model.id != selected) {
                                    onSelectModel(model.id)
                                }
                            }
                        },
                        leading = {
                            ModelBrandLogo(
                                modelId = model.id,
                                displayName = model.displayName,
                                size = BrandLogoSizes.Menu,
                                tone = BrandLogoTone.BrandColor
                            )
                        }
                    )
                }
            }
        }
        if (first && error.isNullOrBlank()) {
            item("empty") {
                val emptyMessage = when {
                    query.isNotEmpty() -> noMatches
                    !connected -> stringResource(R.string.dsh_model_picker_disconnected)
                    accountState.phase == DshAccountManager.Phase.SIGNED_OUT ->
                        stringResource(R.string.dsh_model_picker_signed_out)
                    else -> stringResource(R.string.main_ui_no_models_loaded)
                }
                ModelChoiceMessage(emptyMessage)
            }
        }
        item("dsh_settings") {
            val signedOut = accountState.phase == DshAccountManager.Phase.SIGNED_OUT
            ModelChoiceAction(
                title = stringResource(if (signedOut) R.string.dsh_model_picker_sign_in else R.string.dsh_model_picker_manage),
                subtitle = if (signedOut) null else stringResource(R.string.dsh_model_picker_manage_detail),
            ) {
                onDismiss()
                onOpenSettings()
            }
        }
    }
}
