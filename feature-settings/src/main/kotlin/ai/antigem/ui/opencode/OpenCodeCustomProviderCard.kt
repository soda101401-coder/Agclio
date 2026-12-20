package ai.antigem.ui.opencode

import ai.antigem.core.resources.R
import ai.antigem.data.agent.opencode.OpenCodeChatBackend
import ai.antigem.data.agent.opencode.OpenCodeCustomModel
import ai.antigem.data.agent.opencode.OpenCodeCustomProvider
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsOptionRow
import ai.antigem.ui.designsystem.DsPasswordField
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.DsTopBarExpandCard
import ai.antigem.ui.settings.SettingsContentCard
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import kotlinx.coroutines.launch

@Composable
internal fun OpenCodeCustomProviderExpandCard(
    expanded: Boolean,
    backend: OpenCodeChatBackend,
    onDismiss: () -> Unit,
    onSaved: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var name by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf("openai") }
    var baseUrl by remember { mutableStateOf("") }
    var apiKey by remember { mutableStateOf("") }
    var modelInput by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var saveError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(expanded) {
        if (expanded) saveError = null
    }

    val parsedModels = remember(modelInput) {
        modelInput.split(',', '\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .map { OpenCodeCustomModel(it) }
    }
    val canSave = !saving && name.isNotBlank() && baseUrl.isNotBlank() && parsedModels.isNotEmpty()
    val openaiLabel = stringResource(R.string.open_code_custom_provider_openai_compatible)
    val kindOptions = remember(openaiLabel) {
        listOf(
            DsSegmentOption("openai", openaiLabel),
            DsSegmentOption("anthropic", "Anthropic")
        )
    }

    DsTopBarExpandCard(
        expanded = expanded,
        title = stringResource(R.string.open_code_custom_provider_add_title),
        label = "opencode_add_custom_provider_card"
    ) {
        SettingsContentCard {
            DsOptionRow(
                title = "协议类型",
                options = kindOptions,
                selected = kind,
                enabled = !saving,
                onSelect = { if (!saving) kind = it }
            )
        }
        DsSettingsGroup(4) { index ->
            Box(Modifier.padding(AgclioDesign.spacing.cardPadding)) {
                when (index) {
                    0 -> DsTextField(
                        value = name,
                        onValueChange = { name = it; saveError = null },
                        label = stringResource(R.string.open_code_custom_provider_name),
                        placeholder = stringResource(R.string.open_code_custom_provider_provider_example),
                        singleLine = true,
                        enabled = !saving,
                        modifier = Modifier.fillMaxWidth()
                    )
                    1 -> DsTextField(
                        value = baseUrl,
                        onValueChange = { baseUrl = it; saveError = null },
                        label = stringResource(R.string.claude_providers_page_base_url),
                        placeholder = if (kind == "anthropic") "https://api.example.com/v1" else "http://localhost:11434/v1",
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        singleLine = true,
                        enabled = !saving,
                        modifier = Modifier.fillMaxWidth()
                    )
                    2 -> DsPasswordField(
                        value = apiKey,
                        onValueChange = { apiKey = it; saveError = null },
                        label = stringResource(R.string.open_code_custom_provider_api_key),
                        supportingText = stringResource(R.string.open_code_custom_provider_local_key_hint),
                        showDescription = stringResource(R.string.open_code_custom_provider_show_key),
                        hideDescription = stringResource(R.string.open_code_custom_provider_hide_key),
                        enabled = !saving,
                        modifier = Modifier.fillMaxWidth()
                    )
                    else -> DsTextField(
                        value = modelInput,
                        onValueChange = { modelInput = it; saveError = null },
                        label = stringResource(R.string.open_code_custom_provider_model_id),
                        placeholder = stringResource(R.string.open_code_custom_provider_model_example),
                        singleLine = true,
                        enabled = !saving,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
        saveError?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
        DsActionPair(
            secondaryLabel = stringResource(R.string.accounts_ui_cancel),
            primaryLabel = stringResource(R.string.browser_screen_add),
            onSecondary = { if (!saving) onDismiss() },
            secondaryEnabled = !saving,
            primaryEnabled = canSave,
            primaryLoading = saving,
            onPrimary = {
                if (!canSave) return@DsActionPair
                saving = true
                saveError = null
                scope.launch {
                    try {
                        backend.client.saveCustomProvider(
                            OpenCodeCustomProvider(
                                name = name.trim(),
                                kind = kind,
                                base_url = baseUrl.trim(),
                                api_key = apiKey.trim().ifBlank { null },
                                models = parsedModels
                            )
                        ).onSuccess { saved ->
                            showOpenCodeProviderToast(context.getString(R.string.open_code_custom_provider_saved, saved.name))
                            name = ""
                            baseUrl = ""
                            apiKey = ""
                            modelInput = ""
                            onSaved()
                        }.onFailure { failure ->
                            saveError = failure.message?.takeIf(String::isNotBlank)
                                ?: context.getString(R.string.open_code_custom_provider_save_failed)
                        }
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } finally {
                        saving = false
                    }
                }
            }
        )
    }
}
