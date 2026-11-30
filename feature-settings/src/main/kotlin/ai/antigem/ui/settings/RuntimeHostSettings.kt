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
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class BackgroundTarget(val distro: LinuxTerminalRuntime?, val policy: LinuxExecPolicy) {
    val title: String get() = distro?.let { it.title + " · " +
        if (policy == LinuxExecPolicy.KERNEL_EXEC) "PRoot" else "Crest" } ?: "Android Native"
}

@Composable
internal fun RuntimeHostSettings(cardBg: Color) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snapshot by RuntimeHostClient.snapshot.collectAsState()
    val connected by RuntimeHostClient.connected.collectAsState()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var target by remember { mutableStateOf<BackgroundTarget?>(null) }
    var command by remember { mutableStateOf("") }
    var requested by remember { mutableStateOf<String?>(null) }
    var stoppingAll by remember { mutableStateOf(false) }
    val app = context.applicationContext

    fun control(block: () -> Unit) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try { withContext(Dispatchers.IO) { block() } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = failure.message.orEmpty() }
            finally { busy = false }
        }
    }
    LaunchedEffect(Unit) {
        try { withContext(Dispatchers.IO) { RuntimeHostClient.connect(app) } }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { error = failure.message.orEmpty() }
    }
    val unknownLabel = stringResource(R.string.runtime_host_request_unknown)
    LaunchedEffect(requested, snapshot?.sessions?.any { it.requestId == requested }) {
        val id = requested ?: return@LaunchedEffect
        if (snapshot?.sessions?.any { it.requestId == id } == true) {
            requested = null
        } else {
            delay(10000)
            if (requested == id) {
                val result = withContext(Dispatchers.IO) { runCatching { RuntimeHostClient.inspect(app, id) }.getOrNull() }
                if (result == null) error = unknownLabel + " · " + id
                requested = null
            }
        }
    }

    Text(stringResource(R.string.runtime_host_title), style = AntiGemDesign.typography.rowSubtitle)
    DsHintBanner(text = stringResource(R.string.runtime_host_boundary), tone = DsStatusTone.WARNING)
    val status = snapshot
    if (status != null) {
        Text(stringResource(R.string.runtime_host_status, status.servicePid, status.activeCount,
            status.foreground.toString(), status.wakeHeld.toString()), style = AntiGemDesign.typography.rowSubtitle)
    }
    if (!connected) Text(stringResource(R.string.runtime_host_disconnected))
    error?.let { DsHintBanner(text = it, tone = DsStatusTone.WARNING) }
    requested?.let { Text(stringResource(R.string.runtime_host_pending, it), style = AntiGemDesign.typography.rowSubtitle) }

    val targets = buildList {
        if (AndroidHostRuntime.available() && AndroidHostRuntime.rustAvailable(context))
            add(BackgroundTarget(null, LinuxExecPolicy.DEFAULT))
        LinuxTerminalRuntime.entries.filter { LinuxEnvironmentManager.installed(context, it) }.forEach { distro ->
            LinuxExecPolicy.entries.filter { LinuxEnvironmentManager.canExecute(context, it) }.forEach { policy ->
                add(BackgroundTarget(distro, policy))
            }
        }
    }
    DsSettingsGroup(2 + targets.size, containerColor = cardBg) { index ->
        when (index) {
            0 -> DsSettingsRow(title = stringResource(R.string.runtime_host_refresh), icon = DsRoundedIcons.Terminal,
                enabled = !busy, showChevron = false, onClick = { control { RuntimeHostClient.connect(app) } })
            1 -> DsSettingsRow(title = stringResource(R.string.runtime_host_stop_all), icon = DsRoundedIcons.Stop,
                enabled = connected && !busy && (status?.activeCount ?: 0) > 0, showChevron = false,
                onClick = { stoppingAll = true })
            else -> {
                val choice = targets[index - 2]
                DsSettingsRow(title = choice.title, subtitle = stringResource(R.string.runtime_host_start),
                    icon = DsRoundedIcons.Terminal, enabled = connected && !busy && requested == null &&
                        (status?.activeCount ?: 0) < 4, showChevron = true, onClick = { command = ""; target = choice })
            }
        }
    }
    status?.sessions?.forEach { session ->
        key(session.requestId) {
            val label = stringResource(when (session.phase) {
                RuntimeHostPhase.STARTING -> R.string.runtime_host_starting
                RuntimeHostPhase.RUNNING -> R.string.runtime_host_running
                RuntimeHostPhase.STOPPING -> R.string.runtime_host_stopping
                RuntimeHostPhase.EXITED -> R.string.runtime_host_exited
                RuntimeHostPhase.NONZERO -> R.string.runtime_host_nonzero
                RuntimeHostPhase.CANCELLED -> R.string.runtime_host_cancelled
                RuntimeHostPhase.FAILED -> R.string.runtime_host_failed
                RuntimeHostPhase.LOST, RuntimeHostPhase.UNKNOWN -> R.string.runtime_host_unknown
            })
            DsSettingsGroup(1, containerColor = cardBg) {
                DsSettingsRow(title = session.environment + " · " + session.executor,
                    subtitle = label + (session.exitCode?.let { " · exit=$it" } ?: ""),
                    icon = if (session.phase.active) DsRoundedIcons.Stop else DsRoundedIcons.Terminal,
                    enabled = connected && !busy && session.phase.active && session.generation == status.generation,
                    showChevron = false, onClick = { control { RuntimeHostClient.stop(app, session.requestId) } })
            }
            session.executionId?.let { Text(it, style = AntiGemDesign.typography.rowSubtitle) }
            session.detail?.let { Text(it, style = AntiGemDesign.typography.rowSubtitle) }
            if (session.outputTail.isNotEmpty()) Text(session.outputTail, style = AntiGemDesign.typography.rowSubtitle)
        }
    }
    target?.let { choice ->
        DsConfirmDialog(title = choice.title, confirmLabel = stringResource(R.string.runtime_host_start),
            dismissLabel = stringResource(R.string.linux_dns_cancel),
            message = stringResource(R.string.runtime_host_command_hint),
            confirmEnabled = connected && command.isNotBlank() && command.toByteArray().size <= 8192,
            onDismiss = { target = null },
            onConfirm = {
                target = null
                error = null
                try {
                    // startForegroundService is called from this visible user action.
                    requested = RuntimeHostClient.start(context, command, choice.distro, choice.policy)
                } catch (failure: Exception) { error = failure.message.orEmpty() }
            }, content = {
                DsTextField(value = command, onValueChange = { command = it },
                    label = stringResource(R.string.runtime_host_command), singleLine = false, minLines = 2, maxLines = 6)
            })
    }
    if (stoppingAll) DsConfirmDialog(title = stringResource(R.string.runtime_host_stop_all),
        confirmLabel = stringResource(R.string.runtime_host_stop_all), dismissLabel = stringResource(R.string.linux_dns_cancel),
        message = stringResource(R.string.runtime_host_stop_hint), destructive = true,
        onDismiss = { stoppingAll = false }, onConfirm = { stoppingAll = false; control { RuntimeHostClient.stopAll(app) } })
}
