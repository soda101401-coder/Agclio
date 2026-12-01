package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.local.*
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class DnsAction { AUTO, MANUAL, TAKEOVER, RESTORE }

@Composable
internal fun IndependentLinuxNetworkSettings(cardBg: Color, installed: List<LinuxTerminalRuntime>) {
    if (installed.isEmpty()) return
    val context = LocalContext.current.applicationContext
    val states by LinuxEnvironmentManager.dnsStates.collectAsState()
    val scope = rememberCoroutineScope()
    var selected by remember(installed) { mutableStateOf(installed.first()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var action by remember { mutableStateOf<DnsAction?>(null) }
    var manual by remember { mutableStateOf("") }
    var report by remember { mutableStateOf<Pair<String, LinuxNetworkReport>?>(null) }
    LaunchedEffect(installed) {
        withContext(Dispatchers.IO) {
            for (distro in installed) {
                try { LinuxEnvironmentManager.refreshDns(context, distro) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { /* environment may have disappeared */ }
            }
        }
    }
    fun apply(block: suspend () -> Unit) {
        if (busy) return
        val target = selected
        busy = true
        error = null
        report = null
        scope.launch {
            try { block() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = target.title + ": " + failure.message.orEmpty() }
            finally { busy = false }
        }
    }
    val state = states[selected]
    Text(stringResource(R.string.linux_dns_title), style = AntiGemDesign.typography.rowSubtitle,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    DsSettingsGroup(installed.size, containerColor = cardBg) { index ->
        val distro = installed[index]
        val current = states[distro]
        DsSettingsRow(title = distro.title, subtitle = current?.mode?.let { mode ->
            stringResource(when (mode) {
                LinuxDnsMode.AUTO -> R.string.linux_dns_auto
                LinuxDnsMode.MANUAL -> R.string.linux_dns_manual
                LinuxDnsMode.GUEST -> R.string.linux_dns_guest
                LinuxDnsMode.UNAVAILABLE -> R.string.linux_dns_unknown
            })
        } ?: stringResource(R.string.linux_dns_unknown), icon = DsRoundedIcons.Terminal,
            enabled = !busy, showChevron = true, onClick = { selected = distro; report = null; error = null })
    }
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
        Text(selected.title + " · " + networkLabel + " · " + net.transports.joinToString { it.name },
            style = AntiGemDesign.typography.rowSubtitle)
        Text(stringResource(R.string.linux_dns_details, s.configuration.name, s.resolver.name,
            net.privateDns.name, s.servers.joinToString(", ").ifBlank { "—" }),
            style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (!s.listening) DsHintBanner(text = stringResource(R.string.linux_dns_listener), tone = DsStatusTone.WARNING)
        if (!net.directAllowed && net.present == true) DsHintBanner(
            text = stringResource(R.string.linux_dns_policy), tone = DsStatusTone.WARNING)
        s.diagnostic?.let { DsHintBanner(text = it, tone = DsStatusTone.WARNING) }
        val policies = LinuxExecPolicy.entries.filter { LinuxEnvironmentManager.canExecute(context, it) }
        DsSettingsGroup(5 + policies.size, containerColor = cardBg) { index ->
            val target = selected
            val title = when (index) {
                0 -> stringResource(R.string.linux_dns_auto)
                1 -> stringResource(R.string.linux_dns_manual)
                2 -> stringResource(R.string.linux_dns_guest)
                3 -> stringResource(R.string.linux_dns_takeover)
                4 -> stringResource(R.string.linux_dns_restore)
                else -> stringResource(R.string.linux_dns_inspect) + " · " +
                    if (policies[index - 5] == LinuxExecPolicy.KERNEL_EXEC) "PRoot" else "Crest"
            }
            DsSettingsRow(title = title, icon = DsRoundedIcons.Terminal,
                enabled = !busy && (index != 4 || s.originalSaved), showChevron = false, onClick = {
                    when (index) {
                        0 -> action = DnsAction.AUTO
                        1 -> { manual = s.requestedServers.joinToString(", "); action = DnsAction.MANUAL }
                        2 -> apply { withContext(Dispatchers.IO) { LinuxEnvironmentManager.useGuestDns(context, target) } }
                        3 -> action = DnsAction.TAKEOVER
                        4 -> action = DnsAction.RESTORE
                        else -> {
                            val policy = policies[index - 5]
                            apply {
                                report = (if (policy == LinuxExecPolicy.KERNEL_EXEC) "PRoot" else "Crest") to
                                    LinuxEnvironmentManager.inspectNetwork(context, target, policy)
                            }
                        }
                    }
                })
        }
    }
    if (busy) Text(stringResource(R.string.linux_tool_probe_running))
    error?.let { DsHintBanner(text = it, tone = DsStatusTone.WARNING) }
    report?.let { (backend, value) ->
        Text(selected.title + " · " + backend + " · " + value.configuration.name)
        val checks = listOf("Android A" to value.systemA, "Android AAAA" to value.systemAAAA,
            "Guest DNS" to value.guestDns, "HTTPS" to value.https,
            "OpenAI OAuth" to value.openAiAuth, "Google OAuth" to value.googleAuth)
        for ((name, observation) in checks) {
            Text(name + " · " + observation.status.name + " · " + observation.detail,
                style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(stringResource(R.string.linux_dns_probe_boundary), style = AntiGemDesign.typography.rowSubtitle)
    }
    action?.let { selectedAction ->
        val target = selected
        val requiresTakeover = selectedAction == DnsAction.TAKEOVER || state?.mode == LinuxDnsMode.GUEST
        val title = stringResource(when (selectedAction) {
            DnsAction.AUTO -> R.string.linux_dns_auto
            DnsAction.MANUAL -> R.string.linux_dns_manual
            DnsAction.TAKEOVER -> R.string.linux_dns_takeover
            DnsAction.RESTORE -> R.string.linux_dns_restore
        })
        DsConfirmDialog(title = title, confirmLabel = stringResource(R.string.linux_dns_confirm),
            dismissLabel = stringResource(R.string.linux_dns_cancel),
            message = stringResource(when {
                selectedAction == DnsAction.RESTORE -> R.string.linux_dns_restore_hint
                requiresTakeover -> R.string.linux_dns_takeover_hint
                else -> R.string.linux_dns_change_hint
            }), onDismiss = { action = null },
            confirmEnabled = selectedAction != DnsAction.MANUAL || manual.isNotBlank(),
            onConfirm = {
                val servers = if (selectedAction == DnsAction.MANUAL)
                    manual.split(Regex("[,\\s]+")).filter(String::isNotBlank) else null
                action = null
                apply {
                    withContext(Dispatchers.IO) {
                        when {
                            selectedAction == DnsAction.RESTORE -> LinuxEnvironmentManager.restoreDns(context, target)
                            requiresTakeover -> LinuxEnvironmentManager.takeOverDns(context, target, servers)
                            else -> LinuxEnvironmentManager.setDnsServers(context, target, servers)
                        }
                    }
                }
            }, content = if (selectedAction == DnsAction.MANUAL) {
                { DsTextField(value = manual, onValueChange = { manual = it },
                    label = stringResource(R.string.linux_dns_manual_input)) }
            } else null)
    }
}
