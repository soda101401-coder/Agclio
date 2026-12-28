package com.agclio.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.agclio.core.resources.R
import com.agclio.data.session.PaseoHostPhase
import com.agclio.data.session.PaseoHostSummary
import com.agclio.data.session.PaseoHostsClient
import com.agclio.data.session.PaseoSecurityMode
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppColors
import com.agclio.ui.designsystem.DsBlockScanIndicator
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsDangerRow
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsFormFieldRow
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsInlineHint
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsSheetHeightPolicy
import com.agclio.ui.designsystem.DsSnapBottomSheet
import com.agclio.ui.designsystem.DsStatusTone
import kotlinx.coroutines.launch

@Composable
internal fun PaseoDesktopHostsPage(
    cardBg: Color,
    showAddSheet: Boolean,
    onDismissAddSheet: () -> Unit,
    onRequestAddSheet: () -> Unit,
    onHostsChanged: (List<PaseoHostSummary>) -> Unit = {},
) {
    val client = remember { PaseoHostsClient.forSharedBridge() }
    val scope = rememberCoroutineScope()

    var hosts by remember { mutableStateOf<List<PaseoHostSummary>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var selectedHostId by remember { mutableStateOf<String?>(null) }

    fun refreshHosts(showSpinner: Boolean = false) {
        scope.launch {
            if (showSpinner) loading = true
            loadError = null
            client.listHosts()
                .onSuccess { list ->
                    hosts = list
                    onHostsChanged(list)
                }
                .onFailure { err ->
                    loadError = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                }
            loading = false
        }
    }

    LaunchedEffect(Unit) {
        refreshHosts(showSpinner = true)
    }

    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
        if (!loadError.isNullOrBlank()) {
            DsHintBanner(
                text = loadError.orEmpty(),
                tone = DsStatusTone.DANGER,
                actionLabel = stringResource(R.string.paseo_hosts_action_retry),
                onAction = { refreshHosts(showSpinner = true) },
            )
        }

        if (loading && hosts.isEmpty()) {
            DsGroupedCard(containerColor = cardBg) {
                DsLoadingRow(
                    label = stringResource(R.string.paseo_hosts_loading),
                    modifier = Modifier.padding(SettingsDesign.PageGutter),
                )
            }
        } else if (hosts.isEmpty()) {
            DsGroupedCard(containerColor = cardBg) {
                DsEmptyState(
                    icon = DsRoundedIcons.Server,
                    title = stringResource(R.string.paseo_hosts_empty_title),
                    subtitle = stringResource(R.string.paseo_hosts_empty_subtitle),
                    actionLabel = stringResource(R.string.paseo_hosts_add),
                    onAction = onRequestAddSheet,
                )
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                DsSectionHeader(stringResource(R.string.paseo_hosts_section_paired))
                DsSettingsGroup(
                    itemCount = hosts.size,
                    containerColor = cardBg,
                    dividerStartIndent = 54.dp,
                ) { index ->
                    val host = hosts[index]
                    val securityLabel = stringResource(
                        if (host.securityMode == PaseoSecurityMode.PROTECTED) {
                            R.string.paseo_hosts_security_protected
                        } else {
                            R.string.paseo_hosts_security_direct
                        },
                    )
                    val subtitle = buildString {
                        append(securityLabel)
                        if (host.endpoint.isNotBlank()) {
                            append(" · ")
                            append(host.endpoint)
                        }
                    }
                    DsSettingsRow(
                        title = host.label.ifBlank { host.hostname ?: host.endpoint },
                        subtitle = subtitle,
                        subtitleMaxLines = 1,
                        icon = DsRoundedIcons.Server,
                        trailing = {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                PaseoPhaseDot(host.phase)
                                Text(
                                    text = paseoPhaseLabel(host.phase),
                                    style = AgclioDesign.typography.rowSubtitle,
                                    color = paseoPhaseColor(host.phase),
                                )
                            }
                        },
                        showChevron = true,
                        onClick = { selectedHostId = host.id },
                    )
                }
            }
        }

        DsInlineHint(
            text = stringResource(R.string.paseo_hosts_footer_hint),
            tone = DsStatusTone.NEUTRAL,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
    }

    if (showAddSheet) {
        PaseoAddHostSheet(
            client = client,
            onDismiss = onDismissAddSheet,
            onPaired = { paired ->
                val updated = hosts.filterNot { it.id == paired.id } + paired
                hosts = updated
                onHostsChanged(updated)
                onDismissAddSheet()
            },
        )
    }

    val selectedHost = selectedHostId?.let { id -> hosts.firstOrNull { it.id == id } }
    if (selectedHost != null) {
        PaseoHostDetailSheet(
            host = selectedHost,
            client = client,
            onDismiss = { selectedHostId = null },
            onUpdated = { updatedHost ->
                val updated = hosts.map { if (it.id == updatedHost.id) updatedHost else it }
                hosts = updated
                onHostsChanged(updated)
            },
            onRemoved = { removedId ->
                val updated = hosts.filterNot { it.id == removedId }
                hosts = updated
                onHostsChanged(updated)
                selectedHostId = null
            },
        )
    }
}

@Composable
private fun PaseoAddHostSheet(
    client: PaseoHostsClient,
    onDismiss: () -> Unit,
    onPaired: (PaseoHostSummary) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var input by remember { mutableStateOf("") }
    var label by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var submitting by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    DsSnapBottomSheet(
        onDismiss = { if (!submitting) onDismiss() },
        dismissible = !submitting,
        heightPolicy = DsSheetHeightPolicy.CONTENT_FIT,
    ) { dismissSheet ->
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = SettingsDesign.PageGutter, vertical = AgclioDesign.spacing.md),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = stringResource(R.string.paseo_hosts_add_title),
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = stringResource(R.string.paseo_hosts_add_subtitle),
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            DsGroupedCard {
                Column(modifier = Modifier.fillMaxWidth()) {
                    DsFormFieldRow(
                        label = stringResource(R.string.paseo_hosts_field_input),
                        value = input,
                        onValueChange = {
                            input = it
                            errorMessage = null
                        },
                        placeholder = stringResource(R.string.paseo_hosts_field_input_placeholder),
                        enabled = !submitting,
                        isUrl = true,
                        required = true,
                        imeAction = ImeAction.Next,
                        showDivider = true,
                    )
                    DsFormFieldRow(
                        label = stringResource(R.string.paseo_hosts_field_label),
                        value = label,
                        onValueChange = { label = it },
                        placeholder = stringResource(R.string.paseo_hosts_field_label_placeholder),
                        enabled = !submitting,
                        imeAction = ImeAction.Next,
                        showDivider = true,
                    )
                    DsFormFieldRow(
                        label = stringResource(R.string.paseo_hosts_field_password),
                        value = password,
                        onValueChange = { password = it },
                        placeholder = stringResource(R.string.paseo_hosts_field_password_placeholder),
                        enabled = !submitting,
                        visualTransformation = PasswordVisualTransformation(),
                        imeAction = ImeAction.Done,
                        showDivider = false,
                    )
                }
            }

            if (submitting) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DsBlockScanIndicator(
                        blockCount = 5,
                        blockWidth = 6.dp,
                        blockHeight = 10.dp,
                        blockSpacing = 3.dp,
                        lift = 2.dp,
                    )
                    Text(
                        text = stringResource(R.string.paseo_hosts_pairing_progress),
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (!errorMessage.isNullOrBlank()) {
                DsHintBanner(
                    text = errorMessage.orEmpty(),
                    tone = DsStatusTone.DANGER,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
            ) {
                DsButton(
                    text = stringResource(R.string.accounts_ui_cancel),
                    onClick = { dismissSheet() },
                    kind = DsButtonKind.SECONDARY,
                    enabled = !submitting,
                    modifier = Modifier.weight(1f),
                )
                DsButton(
                    text = stringResource(R.string.paseo_hosts_action_connect_save),
                    onClick = {
                        val trimmed = input.trim()
                        if (trimmed.isEmpty()) return@DsButton
                        submitting = true
                        errorMessage = null
                        scope.launch {
                            client.pairHost(
                                input = trimmed,
                                label = label.trim().takeIf { it.isNotEmpty() },
                                password = password.takeIf { it.isNotEmpty() },
                                connect = true,
                            ).onSuccess { paired ->
                                submitting = false
                                onPaired(paired)
                            }.onFailure { err ->
                                submitting = false
                                errorMessage = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                            }
                        }
                    },
                    enabled = input.isNotBlank() && !submitting,
                    loading = submitting,
                    modifier = Modifier.weight(1.4f),
                )
            }

            Spacer(Modifier.height(AgclioDesign.spacing.xs))
        }
    }
}

@Composable
private fun PaseoHostDetailSheet(
    host: PaseoHostSummary,
    client: PaseoHostsClient,
    onDismiss: () -> Unit,
    onUpdated: (PaseoHostSummary) -> Unit,
    onRemoved: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var actionError by remember { mutableStateOf<String?>(null) }
    var confirmingRemove by remember { mutableStateOf(false) }

    val infoRows = buildList<Pair<String, String>> {
        add(stringResource(R.string.paseo_hosts_detail_status) to paseoPhaseLabel(host.phase))
        add(stringResource(R.string.paseo_hosts_detail_endpoint) to host.endpoint)
        add(
            stringResource(R.string.paseo_hosts_detail_security) to stringResource(
                if (host.securityMode == PaseoSecurityMode.PROTECTED) {
                    R.string.paseo_hosts_security_protected
                } else {
                    R.string.paseo_hosts_security_direct
                },
            ),
        )
        host.hostname?.takeIf { it.isNotBlank() }?.let {
            add(stringResource(R.string.paseo_hosts_detail_hostname) to it)
        }
        host.daemonVersion?.takeIf { it.isNotBlank() }?.let {
            add(stringResource(R.string.paseo_hosts_detail_version) to it)
        }
    }

    DsSnapBottomSheet(
        onDismiss = { if (!busy) onDismiss() },
        dismissible = !busy,
        heightPolicy = DsSheetHeightPolicy.CONTENT_FIT,
    ) { dismissSheet ->
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = SettingsDesign.PageGutter, vertical = AgclioDesign.spacing.md),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
            ) {
                PaseoPhaseDot(host.phase)
                Text(
                    text = host.label.ifBlank { host.hostname ?: host.endpoint },
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }

            DsSettingsGroup(itemCount = infoRows.size, dividerStartIndent = 16.dp) { index ->
                val (rowTitle, rowValue) = infoRows[index]
                DsSettingsRow(
                    title = rowTitle,
                    trailingText = rowValue,
                )
            }

            val displayError = actionError ?: host.lastError
            if (!displayError.isNullOrBlank()) {
                DsHintBanner(
                    text = displayError,
                    tone = DsStatusTone.DANGER,
                )
            }

            val isConnected = host.phase == PaseoHostPhase.CONNECTED
            DsButton(
                text = stringResource(
                    when {
                        isConnected -> R.string.paseo_hosts_action_disconnect
                        host.phase == PaseoHostPhase.ERROR -> R.string.paseo_hosts_action_reconnect
                        else -> R.string.paseo_hosts_action_connect
                    },
                ),
                kind = if (isConnected) DsButtonKind.SECONDARY else DsButtonKind.PRIMARY,
                loading = busy,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    busy = true
                    actionError = null
                    scope.launch {
                        if (isConnected) {
                            client.disconnectHost(host.id)
                                .onSuccess {
                                    onUpdated(host.copy(phase = PaseoHostPhase.DISCONNECTED, lastError = null))
                                }
                                .onFailure { err ->
                                    actionError = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                                }
                        } else {
                            client.connectHost(host.id)
                                .onSuccess { refreshed -> onUpdated(refreshed) }
                                .onFailure { err ->
                                    actionError = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                                }
                        }
                        busy = false
                    }
                },
            )

            DsDangerRow(
                label = stringResource(R.string.paseo_hosts_action_remove),
                icon = DsRoundedIcons.Delete,
                enabled = !busy,
                onClick = { confirmingRemove = true },
            )

            Spacer(Modifier.height(AgclioDesign.spacing.xs))
        }

        if (confirmingRemove) {
            DsConfirmDialog(
                title = stringResource(R.string.paseo_hosts_remove_confirm_title),
                message = stringResource(
                    R.string.paseo_hosts_remove_confirm_message,
                    host.label.ifBlank { host.endpoint },
                ),
                confirmLabel = stringResource(R.string.paseo_hosts_action_remove),
                dismissLabel = stringResource(R.string.accounts_ui_cancel),
                destructive = true,
                onConfirm = {
                    confirmingRemove = false
                    busy = true
                    scope.launch {
                        client.removeHost(host.id)
                            .onSuccess {
                                busy = false
                                dismissSheet()
                                onRemoved(host.id)
                            }
                            .onFailure { err ->
                                busy = false
                                actionError = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                            }
                    }
                },
                onDismiss = { confirmingRemove = false },
            )
        }
    }
}

@Composable
private fun PaseoPhaseDot(phase: PaseoHostPhase) {
    Box(
        modifier = Modifier
            .size(8.dp)
            .clip(CircleShape)
            .background(paseoPhaseColor(phase)),
    )
}

@Composable
private fun paseoPhaseColor(phase: PaseoHostPhase): Color = when (phase) {
    PaseoHostPhase.CONNECTED -> AppColors.current.success
    PaseoHostPhase.CONNECTING -> AppColors.current.warning
    PaseoHostPhase.ERROR -> AppColors.current.danger
    PaseoHostPhase.DISCONNECTED -> MaterialTheme.colorScheme.onSurfaceVariant
}

@Composable
private fun paseoPhaseLabel(phase: PaseoHostPhase): String = stringResource(
    when (phase) {
        PaseoHostPhase.CONNECTED -> R.string.paseo_hosts_status_connected
        PaseoHostPhase.CONNECTING -> R.string.paseo_hosts_status_connecting
        PaseoHostPhase.ERROR -> R.string.paseo_hosts_status_error
        PaseoHostPhase.DISCONNECTED -> R.string.paseo_hosts_status_disconnected
    },
)
