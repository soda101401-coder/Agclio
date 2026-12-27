package ai.antigem.ui.opencode

import ai.antigem.theme.rememberDsPopupTriggerState
import ai.antigem.ui.designsystem.dsPopupMenuTrigger
import ai.antigem.core.resources.R
import androidx.compose.material3.MaterialTheme
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.data.agent.opencode.OpenCodeBridgeClient
import ai.antigem.data.agent.opencode.OpenCodeSessionFacade
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.*
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsSection
import ai.antigem.ui.settings.SettingsSheet
import ai.antigem.ui.settings.rememberSettingsOperation
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Icon

/** Project-scoped grants created by OpenCode's native "always" approval decision. */
@Composable
internal fun OpenCodeSavedPermissionsPanel(backend: OpenCodeSessionFacade, directory: String?) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var permissions by remember(directory) {
        mutableStateOf<List<OpenCodeBridgeClient.OpenCodeSavedPermission>?>(null)
    }
    var location by remember(directory) { mutableStateOf<OpenCodeBridgeClient.McpLocation?>(null) }
    var loading by remember(directory) { mutableStateOf(false) }
    var failure by remember(directory) { mutableStateOf<String?>(null) }
    val operation = rememberSettingsOperation(backend, directory)
    val busy by operation.busy
    var editing by remember(directory) { mutableStateOf<OpenCodeBridgeClient.OpenCodeSavedPermission?>(null) }
    var removing by remember(directory) { mutableStateOf<OpenCodeBridgeClient.OpenCodeSavedPermission?>(null) }
    var editAction by remember(directory) { mutableStateOf("") }
    var editResource by remember(directory) { mutableStateOf("") }

    suspend fun readPermissions() {
        loading = true
        failure = null
        try {
            val current = backend.client.mcpLocation(directory, existingObservedOnly = true)
            if (current.isNative && !current.isNativeConnected) error(context.getString(R.string.open_code_saved_rules_native_unconnected))
            val result = backend.client.savedPermissions(current).getOrThrow()
            location = current
            permissions = result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            location = null
            permissions = null
            failure = error.message ?: context.getString(R.string.open_code_saved_rules_read_failed)
        } finally {
            loading = false
        }
    }

    suspend fun reload() = operation.run { readPermissions() }

    LaunchedEffect(directory, backend) { reload() }
    val canEdit = location?.let {
        !it.isNative || it.isNativeConnected
    } == true
    val canRemove = location?.let {
        !it.isNative || it.isNativeConnected
    } == true

    val unsupportedNote = if (location?.isNative == true && (!canEdit || !canRemove) && permissions.orEmpty().isNotEmpty()) {
        val unavailable = listOfNotNull(
            stringResource(R.string.open_code_saved_rules_edit).takeIf { !canEdit },
            stringResource(R.string.open_code_saved_rules_revoke).takeIf { !canRemove }
        ).joinToString(" / ")
        stringResource(R.string.open_code_saved_rules_unsupported, unavailable)
    } else null
    val footerText = listOfNotNull(
        stringResource(R.string.open_code_saved_rules_scope),
        unsupportedNote
    ).joinToString("\n")

    val rulesList = permissions.orEmpty()
    val headerSubtitle = listOf(
        permissions?.let { stringResource(R.string.open_code_saved_rules_count, it.size) }
            ?: stringResource(R.string.open_code_saved_rules_project_scoped),
        directory?.let { stringResource(R.string.open_code_saved_rules_current_workspace, it) }
            ?: stringResource(R.string.open_code_saved_rules_default_workspace)
    ).joinToString(" · ")
    SettingsSection(footer = footerText) {
        DsSectionHeader(
            title = stringResource(R.string.open_code_saved_rules_title),
            subtitle = headerSubtitle
        )
        failure?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
        if (loading && permissions == null) {
            SettingsContentCard {
                DsLoadingRow(label = stringResource(R.string.open_code_saved_rules_loading))
            }
        } else if (!loading && failure == null && permissions?.isEmpty() == true) {
            SettingsContentCard {
                DsEmptyState(
                    icon = DsRoundedIcons.Security,
                    title = stringResource(R.string.open_code_saved_rules_empty),
                    kind = DsEmptyStateKind.INLINE
                )
            }
        }
        if (rulesList.isNotEmpty()) {
            DsSettingsGroup(count = rulesList.size, dividerStartIndent = 54.dp) { index ->
                val rule = rulesList[index]
                val actionLabel = when (rule.action.trim().lowercase()) {
                    "allow" -> stringResource(R.string.open_code_saved_rules_allow)
                    "ask" -> stringResource(R.string.open_code_saved_rules_ask)
                    "deny" -> stringResource(R.string.open_code_saved_rules_deny)
                    else -> rule.action
                }
                var ruleMenuOpen by remember(rule) { mutableStateOf(false) }
                DsSettingsRow(
                    title = actionLabel,
                    subtitle = rule.resource.ifBlank { stringResource(R.string.open_code_saved_rules_any_resource) },
                    trailing = {
                        Box {
                            val popupTrigger = rememberDsPopupTriggerState()
                            DsIconButton(
                                icon = DsRoundedIcons.More,
                                label = stringResource(R.string.open_code_saved_rules_more),
                                enabled = !busy && (canEdit || canRemove),
                                onClick = { ruleMenuOpen = true },
                                modifier = Modifier.dsPopupMenuTrigger(expanded = ruleMenuOpen, trigger = popupTrigger, onOpen = { ruleMenuOpen = true }, enabled = !busy && (canEdit || canRemove)),
                            )
                            DsAnchoredPopup(
                                expanded = ruleMenuOpen, trigger = popupTrigger,
                                onDismissRequest = { ruleMenuOpen = false },
                                fitContent = true
                            ) {
                                if (canEdit) {
                                    DsActionItem(
                                        text = { Text(stringResource(R.string.open_code_saved_rules_edit)) },
                                        leadingIcon = { Icon(DsRoundedIcons.Edit, contentDescription = null) },
                                        onClick = {
                                            ruleMenuOpen = false
                                            editAction = rule.action
                                            editResource = rule.resource
                                            editing = rule
                                        }
                                    )
                                }
                                if (canRemove) {
                                    DsActionItem(
                                        text = { Text(stringResource(R.string.open_code_saved_rules_revoke), color = MaterialTheme.colorScheme.error) },
                                        leadingIcon = { Icon(DsRoundedIcons.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
                                        onClick = {
                                            ruleMenuOpen = false
                                            removing = rule
                                        }
                                    )
                                }
                            }
                        }
                    }
                )
            }
        }
    }

    editing?.let { rule ->
        SettingsSheet(
            title = stringResource(R.string.open_code_saved_rules_edit_title),
            subtitle = stringResource(R.string.open_code_saved_rules_edit_message),
            onDismiss = { if (!busy) editing = null },
            footer = {
                DsActionPair(
                    secondaryLabel = stringResource(R.string.accounts_ui_cancel),
                    primaryLabel = stringResource(R.string.open_code_saved_rules_save),
                    secondaryEnabled = !busy,
                    primaryEnabled = !busy && editAction.isNotBlank(),
                    onSecondary = { if (!busy) editing = null },
                    onPrimary = {
                        val current = location
                        val action = editAction.trim()
                        val resource = editResource.trim()
                        if (current != null && action.isNotBlank()) {
                            scope.launch {
                                operation.run {
                                    backend.client.updateSavedPermission(rule.id, action, resource, current)
                                        .onSuccess {
                                            editing = null
                                            readPermissions()
                                        }
                                        .onFailure { failure = it.message ?: context.getString(R.string.open_code_saved_rules_update_failed) }
                                }
                            }
                        }
                    }
                )
            }
        ) {
            val standardActions = listOf(
                DsSegmentOption("allow", stringResource(R.string.open_code_saved_rules_allow)),
                DsSegmentOption("ask", stringResource(R.string.open_code_saved_rules_ask)),
                DsSegmentOption("deny", stringResource(R.string.open_code_saved_rules_deny))
            )
            val normalizedAction = editAction.trim().lowercase()
            val isStandardAction = normalizedAction.isBlank() || standardActions.any { it.value == normalizedAction }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (isStandardAction) {
                    DsOptionRow(
                        title = stringResource(R.string.open_code_saved_rules_action),
                        options = standardActions,
                        selected = normalizedAction.ifBlank { "allow" },
                        onSelect = { selectedAction -> editAction = selectedAction },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    DsTextField(
                        value = editAction,
                        onValueChange = { editAction = it },
                        label = stringResource(R.string.open_code_saved_rules_action),
                        singleLine = true,
                        enabled = !busy,
                        colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor())
                    )
                }
                DsTextField(
                    value = editResource,
                    onValueChange = { editResource = it },
                    label = stringResource(R.string.open_code_saved_rules_resource_pattern),
                    supportingText = stringResource(R.string.open_code_saved_rules_resource_hint),
                    singleLine = false,
                    minLines = 2,
                    maxLines = 4,
                    enabled = !busy
                )
            }
        }
    }

    removing?.let { rule ->
        val actionLabel = when (rule.action.trim().lowercase()) {
            "allow" -> stringResource(R.string.open_code_saved_rules_allow)
            "ask" -> stringResource(R.string.open_code_saved_rules_ask)
            "deny" -> stringResource(R.string.open_code_saved_rules_deny)
            else -> rule.action
        }
        val resourceLabel = rule.resource.ifBlank { stringResource(R.string.open_code_saved_rules_any_resource) }
        DsConfirmDialog(
            title = stringResource(R.string.open_code_saved_rules_revoke_title),
            message = stringResource(R.string.open_code_saved_rules_revoke_message, actionLabel, resourceLabel),
            confirmLabel = stringResource(R.string.open_code_saved_rules_confirm_revoke),
            dismissLabel = stringResource(R.string.open_code_saved_rules_keep),
            destructive = true,
            confirmEnabled = !busy,
            onDismiss = { if (!busy) removing = null },
            onConfirm = {
                val current = location
                if (current != null) {
                    scope.launch {
                        operation.run {
                            backend.client.removeSavedPermission(rule.id, current)
                                .onSuccess {
                                    removing = null
                                    readPermissions()
                                }
                                .onFailure { failure = it.message ?: context.getString(R.string.open_code_saved_rules_revoke_failed) }
                        }
                    }
                }
            }
        )
    }
}
