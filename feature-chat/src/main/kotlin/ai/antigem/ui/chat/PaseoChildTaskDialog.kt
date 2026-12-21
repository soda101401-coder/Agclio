package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.data.agent.paseo.PaseoAgentProfile
import ai.antigem.data.agent.paseo.PaseoProvider
import ai.antigem.data.agent.paseo.PaseoWorkspace
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsActivityIndicator
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSheetHeader
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.DsTopBarIconButton
import ai.antigem.ui.designsystem.dsSheetHeightCap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import java.util.UUID

enum class PaseoChildValidationError {
    EMPTY_CHILD_PROMPT,
    MISSING_WORKSPACE,
    MISSING_PROVIDER
}

data class PaseoChildTaskDraft(
    val title: String = "",
    val prompt: String = "",
    val workspaceId: String = "",
    val providerId: String = "",
    val modelId: String = "",
    val profileId: String? = null,
    val idempotencyKey: String = ""
) {
    fun validationError(): PaseoChildValidationError? = when {
        prompt.isBlank() -> PaseoChildValidationError.EMPTY_CHILD_PROMPT
        workspaceId.isBlank() -> PaseoChildValidationError.MISSING_WORKSPACE
        providerId.isBlank() -> PaseoChildValidationError.MISSING_PROVIDER
        else -> null
    }
}

@Composable
fun PaseoChildTaskDialog(
    workspaces: List<PaseoWorkspace>,
    providers: List<PaseoProvider>,
    profiles: List<PaseoAgentProfile>,
    initialWorkspaceId: String?,
    initialProviderId: String?,
    initialModelId: String?,
    onDismiss: () -> Unit,
    onCreate: suspend (PaseoChildTaskDraft) -> Unit
) {
    val scope = rememberCoroutineScope()
    val createTimeout = stringResource(R.string.paseo_delegation_create_timeout)
    val createFailed = stringResource(R.string.paseo_delegation_create_failed)
    var creating by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    var title by remember { mutableStateOf("") }
    var prompt by remember { mutableStateOf("") }
    var workspaceId by remember { mutableStateOf(initialWorkspaceId.orEmpty().ifBlank { workspaces.firstOrNull()?.id.orEmpty() }) }
    var providerId by remember { mutableStateOf(initialProviderId.orEmpty().ifBlank { providers.firstOrNull { it.available }?.id.orEmpty() }) }
    var modelId by remember { mutableStateOf(initialModelId.orEmpty()) }
    var profileId by remember { mutableStateOf<String?>(null) }
    var attempted by remember { mutableStateOf(false) }
    val availableProviders = providers.filter { it.available }
    val selectedProvider = availableProviders.firstOrNull { it.id == providerId }
    val idempotencyKey = remember(title, prompt, workspaceId, providerId, modelId, profileId) {
        "antigem-delegate:${UUID.randomUUID()}"
    }
    val draft = PaseoChildTaskDraft(title, prompt, workspaceId, selectedProvider?.id.orEmpty(), modelId, profileId, idempotencyKey)

    val submit: () -> Unit = {
        attempted = true
        if (draft.validationError() == null && !creating) {
            creating = true
            failure = null
            scope.launch {
                try {
                    onCreate(draft)
                    onDismiss()
                } catch (_: TimeoutCancellationException) {
                    failure = createTimeout
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    failure = error.message ?: createFailed
                } finally {
                    creating = false
                }
            }
        }
    }

    DsBottomSheet(
        onDismiss = { if (!creating) onDismiss() },
        skipPartiallyExpanded = true,
        imePadding = true,
        dismissible = !creating
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .dsSheetHeightCap(0.85f)
                .padding(horizontal = AgclioDesign.spacing.lg)
                .padding(bottom = AgclioDesign.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
        ) {
            DsSheetHeader(
                title = stringResource(R.string.paseo_composer_delegate),
                actions = {
                    if (creating) {
                        Box(Modifier.padding(end = AgclioDesign.spacing.xs)) {
                            DsActivityIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        }
                    } else {
                        DsTopBarIconButton(
                            icon = DsRoundedIcons.Check,
                            contentDescription = stringResource(R.string.paseo_delegation_create_send),
                            enabled = !creating,
                            contentColor = MaterialTheme.colorScheme.primary,
                            onClick = submit,
                        )
                    }
                }
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState())
                    .padding(vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                failure?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
                DsTextField(
                    value = title,
                    onValueChange = { title = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = stringResource(R.string.paseo_delegation_title_optional),
                    singleLine = true
                )
                DsTextField(
                    value = prompt,
                    onValueChange = { prompt = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = stringResource(R.string.paseo_delegation_task_prompt),
                    singleLine = false,
                    minLines = 4
                )
                PaseoChildChoice(stringResource(R.string.workspace_picker_title), workspaces.map { it.id to it.displayName }, workspaceId) { workspaceId = it }
                PaseoChildChoice(stringResource(R.string.reply_usage_provider_label), availableProviders.map { it.id to it.id }, providerId) {
                    providerId = it
                    modelId = ""
                    profileId = null
                }
                PaseoChildChoice(stringResource(R.string.agclio_paseo_model), selectedProvider?.models.orEmpty().map { it.id to it.label }, modelId) { modelId = it; profileId = null }
                PaseoChildChoice(
                    stringResource(R.string.agent_control_profile),
                    listOf("" to stringResource(R.string.paseo_delegation_no_profile)) + profiles.filter { profile -> availableProviders.any { it.id == profile.provider } }.map { it.id to it.name },
                    profileId.orEmpty()
                ) { id ->
                    profileId = id.takeIf(String::isNotBlank)
                    profiles.firstOrNull { it.id == id }?.let { profile ->
                        providerId = profile.provider
                        modelId = profile.model.orEmpty()
                    }
                }
                if (attempted) {
                    val message = when (draft.validationError()) {
                        PaseoChildValidationError.EMPTY_CHILD_PROMPT -> stringResource(R.string.paseo_delegation_required_prompt)
                        PaseoChildValidationError.MISSING_WORKSPACE -> stringResource(R.string.paseo_delegation_required_workspace)
                        PaseoChildValidationError.MISSING_PROVIDER -> stringResource(R.string.paseo_delegation_required_provider)
                        null -> null
                    }
                    message?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
                }
            }
        }
    }
}

@Composable
private fun PaseoChildChoice(
    label: String,
    values: List<Pair<String, String>>,
    selectedId: String,
    onSelected: (String) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val selected = values.firstOrNull { it.first == selectedId }?.second
    Box(Modifier.fillMaxWidth()) {
        DsButton(
            text = stringResource(
                R.string.paseo_delegation_choice_summary,
                label,
                selected ?: stringResource(
                    if (values.isEmpty()) R.string.paseo_delegation_no_options else R.string.paseo_delegation_no_selection
                )
            ),
            onClick = { expanded = true },
            kind = DsButtonKind.SECONDARY,
            enabled = values.isNotEmpty(),
            modifier = Modifier.fillMaxWidth()
        )
        DsAnchoredPopup(expanded = expanded, onDismissRequest = { expanded = false }) {
            values.forEach { (id, name) ->
                DsActionItem(
                    text = { Text(name) },
                    selected = id == selectedId,
                    onClick = {
                        expanded = false
                        onSelected(id)
                    }
                )
            }
        }
    }
}
