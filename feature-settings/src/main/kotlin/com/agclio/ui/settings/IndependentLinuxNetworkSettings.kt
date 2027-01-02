package com.agclio.ui.settings

import com.agclio.core.resources.R
import com.agclio.data.local.*
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsActionPair
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsExpandableContent
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.DsInsetDivider
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.ui.designsystem.DsOptionRow
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsSpacedColumn
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsTextField
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.agclio.ui.designsystem.DsKeyValueCard
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.unit.dp

private enum class DnsAction { AUTO, ANDROID, TAKEOVER, RESTORE }

@Composable
internal fun IndependentLinuxNetworkSettings(cardBg: Color, selected: LinuxTerminalRuntime) {
    val context = LocalContext.current.applicationContext
    val states by LinuxEnvironmentManager.dnsStates.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val pageOperation = rememberSettingsOperation()
    val busy by pageOperation.busy
    var error by remember { mutableStateOf<String?>(null) }
    var action by remember { mutableStateOf<DnsAction?>(null) }
    var manualExpanded by remember(selected) { mutableStateOf(false) }
    var manual by remember(selected) { mutableStateOf("") }
    var report by remember { mutableStateOf<Pair<String, LinuxNetworkReport>?>(null) }
    LaunchedEffect(selected) {
        try { withContext(Dispatchers.IO) { LinuxEnvironmentManager.refreshDns(context, selected) } }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { error = failure.message.orEmpty() }
    }
    fun apply(block: suspend () -> Unit) {
        val target = selected
        pageOperation.launch(scope, onStart = { error = null; report = null }) {
            try { block() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = target.title + ": " + failure.message.orEmpty() }
        }
    }
    val state = states[selected]
    if (state == null) {
        DsSettingsGroup(1, containerColor = cardBg) {
            DsSettingsRow(title = stringResource(R.string.runtime_host_refresh), icon = DsRoundedIcons.Terminal,
                enabled = !busy, showChevron = false, onClick = {
                    val target = selected
                    apply { withContext(Dispatchers.IO) { LinuxEnvironmentManager.refreshDns(context, target) } }
                })
        }
    }
    state?.let { s ->
        val net = s.network
        val networkLabel = stringResource(when (net.status) {
            LinuxNetworkStatus.UNKNOWN -> R.string.linux_dns_unknown
            LinuxNetworkStatus.OFFLINE -> R.string.linux_dns_offline
            LinuxNetworkStatus.UNVALIDATED -> R.string.linux_dns_unvalidated
            LinuxNetworkStatus.VALIDATED -> R.string.linux_dns_validated
            LinuxNetworkStatus.BLOCKED -> R.string.linux_dns_blocked
        })
        val transportLabel = net.transports.joinToString(", ") { it.name }.ifBlank { "—" }
        DsKeyValueCard(
            rows = listOf(
                SettingsKeyValueItem(selected.title, "$networkLabel · $transportLabel"),
                SettingsKeyValueItem("DNS", "${s.mode.name} · ${s.configuration.name}", monospace = true),
                SettingsKeyValueItem(s.resolver.name, net.privateDns.name, monospace = true),
                SettingsKeyValueItem(stringResource(R.string.linux_dns_server_list), s.servers.joinToString(", ").ifBlank { "—" }, monospace = true)
            ),
            containerColor = cardBg
        )
        if (!s.listening) DsHintBanner(text = stringResource(R.string.linux_dns_listener), tone = DsStatusTone.WARNING)
        if (!net.directAllowed && net.present == true && s.mode != LinuxDnsMode.ANDROID && !s.automaticHttps) DsHintBanner(
            text = stringResource(R.string.linux_dns_policy), tone = DsStatusTone.WARNING)
        s.diagnostic?.let { DsHintBanner(text = it, tone = DsStatusTone.WARNING) }
        val policies = LinuxExecPolicy.selectable.filter { LinuxEnvironmentManager.canExecute(context, it) }
        DsSectionHeader(stringResource(R.string.linux_guide_dns_modes))
        val target = selected
        val requiresTakeover = s.mode in setOf(LinuxDnsMode.GUEST, LinuxDnsMode.ANDROID)
        val activeManualSummary = s.requestedServers.joinToString(", ")
            .ifBlank { s.servers.joinToString(", ").takeIf { s.mode == LinuxDnsMode.MANUAL }.orEmpty() }
            .ifBlank { null }
        val dnsOptions = listOf(
            DsSegmentOption(LinuxDnsMode.AUTO, stringResource(R.string.linux_dns_auto), enabled = !busy),
            DsSegmentOption(LinuxDnsMode.MANUAL, stringResource(R.string.linux_dns_manual), enabled = !busy),
            DsSegmentOption(LinuxDnsMode.GUEST, stringResource(R.string.linux_dns_guest), enabled = !busy),
            DsSegmentOption(LinuxDnsMode.ANDROID, stringResource(R.string.linux_dns_android_https), enabled = !busy)
        )
        val displayedMode = if (manualExpanded) LinuxDnsMode.MANUAL else s.mode
        DsGroupedCard(containerColor = cardBg) {
            Column(modifier = Modifier.fillMaxWidth()) {
                DsOptionRow(
                    title = stringResource(R.string.linux_guide_dns_modes),
                    subtitle = if (!manualExpanded) activeManualSummary else null,
                    options = dnsOptions,
                    selected = displayedMode,
                    enabled = !busy,
                    onSelect = { mode ->
                        when (mode) {
                            LinuxDnsMode.AUTO -> {
                                manualExpanded = false
                                action = DnsAction.AUTO
                            }
                            LinuxDnsMode.MANUAL -> {
                                if (!manualExpanded) {
                                    manual = s.requestedServers.joinToString(", ")
                                }
                                manualExpanded = true
                            }
                            LinuxDnsMode.GUEST -> {
                                manualExpanded = false
                                apply { withContext(Dispatchers.IO) { LinuxEnvironmentManager.useGuestDns(context, target) } }
                            }
                            LinuxDnsMode.ANDROID -> {
                                manualExpanded = false
                                action = DnsAction.ANDROID
                            }
                            LinuxDnsMode.UNAVAILABLE -> Unit
                        }
                    }
                )
                DsExpandableContent(expanded = manualExpanded) {
                    DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                    DsSpacedColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(
                                start = AgclioDesign.spacing.lg,
                                end = AgclioDesign.spacing.lg,
                                top = AgclioDesign.spacing.md,
                                bottom = AgclioDesign.spacing.lg
                            ),
                        verticalSpacing = AgclioDesign.spacing.md
                    ) {
                        Text(
                            text = stringResource(
                                if (requiresTakeover) R.string.linux_dns_takeover_hint
                                else R.string.linux_dns_change_hint
                            ),
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        DsTextField(
                            value = manual,
                            onValueChange = { manual = it },
                            label = stringResource(R.string.linux_dns_manual_input),
                            placeholder = "1.1.1.1, 8.8.8.8",
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        DsActionPair(
                            secondaryLabel = stringResource(R.string.linux_dns_cancel),
                            primaryLabel = stringResource(R.string.linux_dns_confirm),
                            onSecondary = { manualExpanded = false },
                            onPrimary = {
                                val servers = manual.split(Regex("[,\\s]+")).filter(String::isNotBlank)
                                manualExpanded = false
                                apply {
                                    withContext(Dispatchers.IO) {
                                        if (requiresTakeover) LinuxEnvironmentManager.takeOverDns(context, target, servers)
                                        else LinuxEnvironmentManager.setDnsServers(context, target, servers)
                                    }
                                }
                            },
                            primaryEnabled = !busy && manual.isNotBlank(),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        }
        DsSettingsGroup(2, containerColor = cardBg, dividerStartIndent = 54.dp) { index ->
            val title = if (index == 0) stringResource(R.string.linux_dns_takeover)
            else stringResource(R.string.linux_dns_restore)
            DsSettingsRow(
                title = title,
                icon = DsRoundedIcons.Ethernet,
                enabled = !busy && (index != 1 || s.originalSaved),
                showChevron = false,
                onClick = {
                    action = if (index == 0) DnsAction.TAKEOVER else DnsAction.RESTORE
                }
            )
        }
        if (policies.isNotEmpty()) {
            DsSectionHeader(stringResource(R.string.linux_dns_inspect))
            DsSettingsGroup(policies.size, containerColor = cardBg, dividerStartIndent = 54.dp) { index ->
                val policy = policies[index]
                val backend = when (policy) {
                    LinuxExecPolicy.AGCLIO_RT -> "Agclio-RT"
                    LinuxExecPolicy.BURROW -> "Burrow"
                    LinuxExecPolicy.ROOT -> "Root"
                    LinuxExecPolicy.DEFAULT -> "Crest"
                }
                DsSettingsRow(title = backend, icon = DsRoundedIcons.Search, enabled = !busy, onClick = {
                    apply { report = backend to LinuxEnvironmentManager.inspectNetwork(context, selected, policy) }
                })
            }
        }
    }
    if (busy) DsLoadingRow(stringResource(R.string.linux_tool_probe_running))
    error?.let { DsHintBanner(text = it, tone = DsStatusTone.WARNING) }
    report?.let { (backend, value) ->
        val checks = listOf("Android A" to value.systemA, "Android AAAA" to value.systemAAAA,
            stringResource(R.string.linux_dns_probe_guest) to value.guestDns, "HTTPS" to value.https,
            "OpenAI OAuth" to value.openAiAuth, "Google OAuth" to value.googleAuth)
        SettingsSection(
            title = "${selected.title} · $backend · ${value.configuration.name}",
            footer = stringResource(R.string.linux_dns_probe_boundary)
        ) {
            DsKeyValueCard(
                rows = checks.map { (name, observation) ->
                    val detail = observation.detail.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
                    val status = stringResource(when (observation.status) {
                        LinuxNetworkCheck.PASSED -> R.string.linux_tool_probe_passed
                        LinuxNetworkCheck.FAILED -> R.string.linux_tool_probe_failed
                        LinuxNetworkCheck.NO_DATA -> R.string.linux_dns_probe_no_data
                        LinuxNetworkCheck.MISSING -> R.string.linux_dns_probe_tool_missing
                        LinuxNetworkCheck.SKIPPED -> R.string.linux_dns_probe_skipped
                        LinuxNetworkCheck.STALE -> R.string.linux_dns_probe_stale
                        LinuxNetworkCheck.TIMEOUT -> R.string.linux_dns_probe_timeout
                    })
                    SettingsKeyValueItem(name, status + detail, monospace = true)
                },
                containerColor = cardBg
            )
        }
    }
    action?.let { selectedAction ->
        val target = selected
        val requiresTakeover = selectedAction == DnsAction.TAKEOVER ||
            state?.mode in setOf(LinuxDnsMode.GUEST, LinuxDnsMode.ANDROID)
        val title = stringResource(when (selectedAction) {
            DnsAction.AUTO -> R.string.linux_dns_auto
            DnsAction.ANDROID -> R.string.linux_dns_android_https
            DnsAction.TAKEOVER -> R.string.linux_dns_takeover
            DnsAction.RESTORE -> R.string.linux_dns_restore
        })
        DsConfirmDialog(title = title, confirmLabel = stringResource(R.string.linux_dns_confirm),
            dismissLabel = stringResource(R.string.linux_dns_cancel),
            message = stringResource(when {
                selectedAction == DnsAction.RESTORE -> R.string.linux_dns_restore_hint
                selectedAction == DnsAction.ANDROID -> R.string.linux_dns_android_https_hint
                requiresTakeover -> R.string.linux_dns_takeover_hint
                else -> R.string.linux_dns_change_hint
            }), onDismiss = { action = null },
            onConfirm = {
                action = null
                apply {
                    withContext(Dispatchers.IO) {
                        when {
                            selectedAction == DnsAction.RESTORE -> LinuxEnvironmentManager.restoreDns(context, target)
                            selectedAction == DnsAction.ANDROID -> LinuxEnvironmentManager.useAndroidHttps(context, target)
                            requiresTakeover -> LinuxEnvironmentManager.takeOverDns(context, target, null)
                            else -> LinuxEnvironmentManager.setDnsServers(context, target, null)
                        }
                    }
                }
            })
    }
}
