package ai.antigem.ui.dsh

import ai.antigem.core.resources.R
import ai.antigem.data.agent.dsh.DshAccountManager
import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.ui.models.GroupedModelChoiceSheet
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle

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

    val signedOut = accountState.phase == DshAccountManager.Phase.SIGNED_OUT
    GroupedModelChoiceSheet(
        groups = groups,
        modelCount = models.size,
        selectedModelId = selected,
        refreshing = refreshing,
        onRefresh = { backend.refreshModels() },
        onDismiss = onDismiss,
        onSelect = { model ->
            if (model.id != selected) {
                onSelectModel(model.id)
            }
        },
        error = error,
        emptyMessage = {
            when {
                !connected -> stringResource(R.string.dsh_model_picker_disconnected)
                signedOut -> stringResource(R.string.dsh_model_picker_signed_out)
                else -> stringResource(R.string.main_ui_no_models_loaded)
            }
        },
        titleFor = { model -> model.displayName.ifBlank { model.id.substringAfter(':') } },
        descriptionFor = { _, model ->
            val title = model.displayName.ifBlank { model.id.substringAfter(':') }
            val rawId = model.id.substringAfter(':').takeIf {
                it.isNotBlank() && !it.equals(title, ignoreCase = true)
            }
            buildList {
                model.nativeMaxTokens?.takeIf { it > 0 }?.let { tokens ->
                    val count = if (tokens >= 1000) "${tokens / 1000}K" else "$tokens"
                    add(stringResource(R.string.dsh_model_picker_context, count))
                }
                if (model.supportsThinking) add(stringResource(R.string.dsh_model_picker_reasoning))
                if (model.supportsImages == true) add(stringResource(R.string.dsh_model_picker_images))
                if (model.isDefault) add(stringResource(R.string.dsh_model_picker_default))
                if (rawId != null) add(rawId)
            }.joinToString(" · ")
        },
        footerActionTitle = stringResource(if (signedOut) R.string.dsh_model_picker_sign_in else R.string.dsh_model_picker_manage),
        footerActionSubtitle = if (signedOut) null else stringResource(R.string.dsh_model_picker_manage_detail),
        onFooterAction = onOpenSettings,
        footerActionKey = "dsh_settings",
    )
}
