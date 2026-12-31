package com.agclio.ui.codex
import com.agclio.ui.settings.SettingsPageBody

import com.agclio.core.resources.R
import com.agclio.data.agent.codex.CodexSessionFacade
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.*
import com.agclio.ui.settings.SettingsContentCard
import com.agclio.ui.settings.SettingsSection
import com.agclio.ui.settings.rememberSettingsOperation
import com.agclio.ui.settings.SettingsDesign
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/** This manages the currently selected Codex host, not an independent cloud relay. */
@Composable
internal fun CodexRemoteControlPage(backend: CodexSessionFacade) {
    val scope = rememberCoroutineScope()
    val resources = LocalResources.current
    var status by remember { mutableStateOf<CodexSessionFacade.NativeRemoteStatus?>(null) }
    var devices by remember { mutableStateOf<List<CodexSessionFacade.NativeRemoteClient>?>(null) }
    var pairing by remember { mutableStateOf<CodexSessionFacade.NativeRemotePairing?>(null) }
    val pageOperation = rememberSettingsOperation()
    val busy by pageOperation.busy
    var notice by remember { mutableStateOf<String?>(null) }
    var noticeTone by remember { mutableStateOf(DsStatusTone.DANGER) }
    var enableConfirmation by remember { mutableStateOf<Boolean?>(null) }
    var revokeConfirmation by remember { mutableStateOf<CodexSessionFacade.NativeRemoteClient?>(null) }
    var now by remember { mutableStateOf(System.currentTimeMillis() / 1000) }

    suspend fun refresh() {
        backend.nativeRemoteStatus().onSuccess { next ->
            if (status?.environmentId != next.environmentId || next.status != "connected") {
                pairing = null
                devices = null
            }
            status = next
            val id = next.environmentId
            if (next.status == "connected" && !id.isNullOrBlank()) {
                backend.nativeRemoteClients(id).onSuccess { devices = it }.onFailure {
                    devices = null
                    notice = it.message ?: resources.getString(R.string.codex_remote_control_load_failed)
                }
            }
        }.onFailure {
            status = null
            pairing = null
            devices = null
            notice = it.message ?: resources.getString(R.string.codex_remote_control_unsupported)
        }
    }
    fun operation(block: suspend () -> Unit) {
        pageOperation.launch(scope) {
            notice = null; noticeTone = DsStatusTone.DANGER; block()
        }
    }
    LaunchedEffect(backend) { operation { refresh() } }
    LaunchedEffect(pairing) {
        val active = pairing ?: return@LaunchedEffect
        while (pairing === active) {
            now = System.currentTimeMillis() / 1000
            if (now >= active.expiresAt) { pairing = null; break }
            delay(1_000)
        }
    }
    LaunchedEffect(status?.status) {
        if (status?.status != "connecting") return@LaunchedEffect
        repeat(15) {
            delay(2_000)
            if (!busy && status?.status == "connecting") operation { refresh() }
        }
    }

    SettingsPageBody {
        SettingsSection(
            footer = stringResource(R.string.codex_remote_control_footer)
        ) {
            SettingsContentCard {
                status?.let {
                    Text(when (it.status) {
                        "disabled" -> stringResource(R.string.codex_remote_control_disabled)
                        "connecting" -> stringResource(R.string.codex_remote_control_connecting)
                        "connected" -> stringResource(R.string.codex_remote_control_connected)
                        "errored" -> stringResource(R.string.codex_remote_control_error)
                        else -> it.status
                    }, style = AgclioDesign.typography.rowTitle)
                    if (it.serverName.isNotBlank()) Text(it.serverName, style = AgclioDesign.typography.rowSubtitle)
                    if (it.status in setOf("disabled", "connecting", "connected", "errored")) {
                        val enable = it.status == "disabled"
                        DsButton(text = if (enable) stringResource(R.string.agclio_codex_settings_enable) else stringResource(R.string.codex_remote_control_disable),
                            kind = if (enable) DsButtonKind.PRIMARY else DsButtonKind.SECONDARY,
                            enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = { enableConfirmation = enable })
                    }
                }
                notice?.let { DsHintBanner(text = it, tone = noticeTone) }
            }
        }
        if (status?.status == "connected" && !status?.environmentId.isNullOrBlank()) {
            SettingsSection(
                footer = stringResource(R.string.codex_remote_control_pairing_footer)
            ) {
            SettingsContentCard {
                Text(stringResource(R.string.codex_remote_control_pair_device), style = AgclioDesign.typography.rowTitle)
                val activePairing = pairing?.takeIf { it.expiresAt > now }
                DsMorphingContent(
                    targetState = activePairing,
                    style = DsMorphSwapStyle.SCALE_MORPH,
                    contentKey = { it?.manualCode },
                    modifier = Modifier.fillMaxWidth(),
                    label = "codex_remote_pairing_code",
                ) { active ->
                    if (active != null) {
                        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
                            SelectionContainer { Text(active.manualCode, style = MaterialTheme.typography.titleLarge) }
                            Text(stringResource(R.string.codex_remote_control_seconds_left, (active.expiresAt - now).coerceAtLeast(0)), style = AgclioDesign.typography.rowSubtitle)
                            DsButton(text = stringResource(R.string.codex_remote_control_check_pairing), kind = DsButtonKind.SECONDARY, modifier = Modifier.fillMaxWidth(), enabled = !busy,
                                onClick = { operation {
                                    backend.nativeRemotePairingClaimed(active).onSuccess { claimed ->
                                        if (claimed) {
                                            pairing = null
                                            refresh()
                                            if (notice == null) {
                                                noticeTone = DsStatusTone.SUCCESS
                                                notice = resources.getString(R.string.codex_remote_control_paired)
                                            }
                                        } else {
                                            noticeTone = DsStatusTone.NEUTRAL
                                            notice = resources.getString(R.string.codex_remote_control_pairing_pending)
                                        }
                                    }.onFailure { notice = resources.getString(R.string.codex_remote_control_check_pairing_failed) }
                                } })
                        }
                    }
                }
                DsButton(text = stringResource(R.string.codex_remote_control_generate_code), kind = DsButtonKind.PRIMARY, enabled = !busy && pairing == null,
                    modifier = Modifier.fillMaxWidth(), onClick = { operation {
                        backend.nativeRemotePairing().onSuccess {
                            now = System.currentTimeMillis() / 1000
                            pairing = it
                        }.onFailure { notice = resources.getString(R.string.codex_remote_control_code_failed) }
                    } })
            }
            }
            SettingsContentCard {
                Text(stringResource(R.string.codex_remote_control_devices), style = AgclioDesign.typography.rowTitle)
                if (busy && devices == null) DsLoadingRow(label = stringResource(R.string.codex_remote_control_loading))
                if (!busy && devices?.isEmpty() == true) DsEmptyState(icon = DsRoundedIcons.Device, title = stringResource(R.string.codex_remote_control_empty), kind = DsEmptyStateKind.INLINE)
                if (!busy && devices == null) DsHintBanner(text = stringResource(R.string.codex_remote_control_not_loaded))
                devices.orEmpty().forEachIndexed { index, device ->
                    if (index > 0) com.agclio.ui.designsystem.DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(device.name, style = AgclioDesign.typography.rowTitle)
                            Text(listOfNotNull(device.device, device.platform).joinToString(" · "),
                                style = AgclioDesign.typography.rowSubtitle)
                        }
                        DsButton(
                            text = stringResource(R.string.codex_remote_control_revoke),
                            kind = DsButtonKind.TEXT,
                            size = com.agclio.ui.designsystem.DsButtonSize.COMPACT,
                            enabled = !busy,
                            onClick = { revokeConfirmation = device }
                        )
                    }
                }
            }
        }
    }
    enableConfirmation?.let { enable ->
        DsConfirmDialog(title = if (enable) stringResource(R.string.codex_remote_control_enable_title) else stringResource(R.string.codex_remote_control_disable_title),
            message = if (enable) stringResource(R.string.codex_remote_control_enable_confirm)
                else stringResource(R.string.codex_remote_control_disable_confirm),
            confirmLabel = if (enable) stringResource(R.string.agclio_codex_settings_enable) else stringResource(R.string.codex_remote_control_disable_action), dismissLabel = stringResource(R.string.accounts_ui_cancel),
            confirmEnabled = !busy, onDismiss = { enableConfirmation = null }, onConfirm = {
                enableConfirmation = null
                operation {
                    pairing = null
                    devices = null
                    backend.setNativeRemoteEnabled(enable).onSuccess { status = it; refresh() }
                        .onFailure { notice = it.message ?: resources.getString(R.string.codex_remote_control_update_failed) }
                }
            })
    }
    revokeConfirmation?.let { device ->
        val id = status?.environmentId
        DsConfirmDialog(title = stringResource(R.string.codex_remote_control_revoke_title), message = device.name,
            confirmLabel = stringResource(R.string.codex_remote_control_revoke), dismissLabel = stringResource(R.string.accounts_ui_cancel), destructive = true,
            confirmEnabled = !busy && !id.isNullOrBlank(), onDismiss = { revokeConfirmation = null },
            onConfirm = {
                revokeConfirmation = null
                if (id != null) operation {
                    backend.revokeNativeRemoteClient(id, device.id).onSuccess { refresh() }
                        .onFailure { notice = it.message ?: resources.getString(R.string.codex_remote_control_revoke_failed) }
                }
            })
    }
}
