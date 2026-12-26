package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.data.agent.paseo.PaseoAgentProfile
import ai.antigem.data.agent.paseo.PaseoProvider
import ai.antigem.data.agent.paseo.PaseoWorkspace
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.*
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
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
    var picker by remember { mutableStateOf<PaseoDraftChoice?>(null) }
    val pageState = rememberSaveableStateHolder()
    val choices = listOf(
        PaseoDraftOptions(
            PaseoDraftChoice.WORKSPACE, stringResource(R.string.workspace_picker_title),
            workspaces.map { it.id to it.displayName }, workspaceId,
        ),
        PaseoDraftOptions(
            PaseoDraftChoice.PROVIDER, stringResource(R.string.reply_usage_provider_label),
            availableProviders.map { it.id to it.id }, providerId,
        ),
        PaseoDraftOptions(
            PaseoDraftChoice.MODEL, stringResource(R.string.agclio_paseo_model),
            selectedProvider?.models.orEmpty().map { it.id to it.label }, modelId,
        ),
        PaseoDraftOptions(
            PaseoDraftChoice.PROFILE, stringResource(R.string.agent_control_profile),
            listOf("" to stringResource(R.string.paseo_delegation_no_profile)) +
                profiles.filter { profile -> availableProviders.any { it.id == profile.provider } }
                    .map { it.id to it.name }, profileId.orEmpty(),
        ),
    )
    val choose: (PaseoDraftChoice, String) -> Unit = { field, id ->
        when (field) {
            PaseoDraftChoice.WORKSPACE -> workspaceId = id
            PaseoDraftChoice.PROVIDER -> {
                providerId = id
                modelId = ""
                profileId = null
            }
            PaseoDraftChoice.MODEL -> {
                modelId = id
                profileId = null
            }
            PaseoDraftChoice.PROFILE -> {
                profileId = id.takeIf(String::isNotBlank)
                profiles.firstOrNull { it.id == id }?.let { profile ->
                    providerId = profile.provider
                    modelId = profile.model.orEmpty()
                }
            }
        }
    }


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
        dismissible = !creating,
    ) {
        BackHandler(enabled = picker != null) { picker = null }
        Column(
            modifier = Modifier.fillMaxWidth().dsSheetHeightCap(0.85f),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
        ) {
            DsSheetHeader(
                title = choices.firstOrNull { it.field == picker }?.label
                    ?: stringResource(R.string.paseo_composer_delegate),
                modifier = Modifier.padding(horizontal = AgclioDesign.spacing.lg),
                leading = if (picker != null) {
                    {
                        DsIconButton(
                            icon = DsRoundedIcons.Back,
                            label = stringResource(R.string.chat_app_skill_back),
                            onClick = { picker = null },
                        )
                    }
                } else null,
                actions = if (picker == null) {
                    {
                        DsIconButton(
                            icon = DsRoundedIcons.Check,
                            label = stringResource(R.string.paseo_delegation_create_send),
                            enabled = !creating,
                            loading = creating,
                            onClick = submit,
                        )
                    }
                } else null,
            )
            DsMorphingContent(
                targetState = picker,
                modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                direction = { _, to -> if (to == null) -1 else 1 },
                label = "paseo_delegation_choice_route",
            ) { field ->
                pageState.SaveableStateProvider(field?.name ?: "form") {
                    if (field != null) {
                        choices.firstOrNull { it.field == field }?.let { options ->
                            PaseoChildChoicePage(options) { id ->
                                if (picker == field && options.values.any { it.first == id }) {
                                    choose(field, id)
                                    picker = null
                                }
                            }
                        }
                    } else {
                        DsSheetScrollColumn(
                            contentPadding = PaddingValues(
                                horizontal = AgclioDesign.spacing.lg,
                                vertical = AgclioDesign.spacing.md,
                            ),
                            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
                        ) {
                            failure?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
                            DsFormGroup {
                                DsFormFieldRow(
                                    label = stringResource(R.string.paseo_delegation_title_optional),
                                    value = title,
                                    onValueChange = { title = it },
                                    enabled = !creating,
                                    showDivider = false,
                                )
                            }
                            DsTextField(
                                value = prompt,
                                onValueChange = { prompt = it },
                                modifier = Modifier.fillMaxWidth(),
                                label = stringResource(R.string.paseo_delegation_task_prompt),
                                enabled = !creating,
                                singleLine = false,
                                minLines = 4,
                            )
                            DsSettingsGroup(count = choices.size) { index ->
                                val options = choices[index]
                                PaseoChildChoiceRow(
                                    options = options,
                                    enabled = !creating,
                                    onOpenList = { picker = options.field },
                                    onSelected = { choose(options.field, it) },
                                )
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
        }
    }
}

private enum class PaseoDraftChoice { WORKSPACE, PROVIDER, MODEL, PROFILE }

private data class PaseoDraftOptions(
    val field: PaseoDraftChoice,
    val label: String,
    val values: List<Pair<String, String>>,
    val selectedId: String,
)

@Composable
private fun PaseoChildChoiceRow(
    options: PaseoDraftOptions,
    enabled: Boolean,
    onOpenList: () -> Unit,
    onSelected: (String) -> Unit,
) {
    val values = options.values
    val selected = values.firstOrNull { it.first == options.selectedId }?.second
    val summary = selected ?: stringResource(
        if (values.isEmpty()) R.string.paseo_delegation_no_options else R.string.paseo_delegation_no_selection
    )
    when (values.size) {
        0 -> DsSettingsRow(title = options.label, trailingText = summary, enabled = false)
        1 -> DsSettingsRow(
            title = options.label,
            subtitle = values.single().second.takeIf { selected == null },
            trailingText = summary,
            enabled = enabled,
            onClick = if (selected == null) ({ onSelected(values.single().first) }) else null,
        )
        in 2..5 -> DsOptionRow(
            title = options.label,
            options = values.map { (id, name) -> DsSegmentOption(id, name) },
            selected = options.selectedId,
            selectedLabel = summary,
            enabled = enabled,
            onSelect = onSelected,
        )
        else -> DsSettingsRow(
            title = options.label,
            trailingText = summary,
            showChevron = true,
            enabled = enabled,
            onClick = onOpenList,
        )
    }
}

/** L4: reuse the half-sheet for this form's own step instead of stacking a picker's sheet. */
@Composable
private fun PaseoChildChoicePage(options: PaseoDraftOptions, onSelected: (String) -> Unit) {
    var query by remember(options.field) { mutableStateOf("") }
    val search = if (options.values.size >= 10) query.trim() else ""
    val filtered = options.values.filter { (id, name) ->
        search.isEmpty() || id.contains(search, ignoreCase = true) || name.contains(search, ignoreCase = true)
    }
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = AgclioDesign.spacing.lg),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
    ) {
        if (options.values.size >= 10) {
            DsCompactSearchField(
                value = query,
                onValueChange = { query = it },
                placeholder = stringResource(R.string.paseo_delegation_search_options),
                clearDescription = stringResource(R.string.paseo_delegation_clear_search),
                onRequestFocus = {},
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (filtered.isEmpty()) {
            DsEmptyState(
                icon = DsRoundedIcons.SearchOff,
                title = stringResource(R.string.paseo_delegation_no_matches),
                kind = DsEmptyStateKind.SEARCH,
            )
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                contentPadding = PaddingValues(bottom = AgclioDesign.spacing.md),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
            ) {
                items(filtered) { (id, name) ->
                    DsChoiceRow(
                        title = name,
                        selected = id == options.selectedId,
                        onClick = { onSelected(id) },
                    )
                }
            }
        }
    }
}
