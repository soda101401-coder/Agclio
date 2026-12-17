package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.adb.ShizukuAutomation
import ai.antigem.data.agent.codex.CodexChatBackend
import ai.antigem.data.agent.codex.connectPhoneAutomation
import ai.antigem.data.automation.AutomationControl
import ai.antigem.data.automation.AutomationControl.Mode
import ai.antigem.data.automation.AutomationControl.State
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.PhoneAgentMcp
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsRadioButton
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun PhoneAutomationSettings(
    codex: CodexChatBackend?,
    running: Boolean,
    shizuku: ShizukuAutomation.Status,
    authorize: (() -> Unit) -> Unit,
    onOpenSharedMcp: () -> Unit
) {
    val context = LocalContext.current
    val controller = AutomationControl
    LaunchedEffect(context) { controller.initialize(context) }
    val status by controller.status.collectAsState()
    val scope = rememberCoroutineScope()
    val ready = shizuku == ShizukuAutomation.Status.READY
    val local = codex != null && !AuthPreferences.isRemoteEndpoint()
    var prompt by remember { mutableStateOf<Int?>(null) }
    var busy by remember { mutableStateOf(false) }
    var count by remember(codex) { mutableStateOf<Int?>(null) }

    LaunchedEffect(running) { if (!running) count = null }

    fun connect() {
        if (busy || codex == null) return
        busy = true
        scope.launch {
            count = try {
                codex.connectPhoneAutomation()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                -1
            } finally {
                busy = false
            }
        }
    }

    DsSectionHeader(stringResource(R.string.phone_policy))
    DsSettingsGroup(2) { i ->
        val mode = if (i == 0) Mode.CONFIRM_RISK else Mode.AUTO
        DsSettingsRow(
            stringResource(if (i == 0) R.string.phone_safe else R.string.phone_auto),
            icon = if (i == 0) DsRoundedIcons.Security else DsRoundedIcons.Play,
            trailing = { DsRadioButton(selected = status.mode == mode, onClick = null) },
            onClick = {
                if (mode != status.mode) {
                    if (mode == Mode.AUTO) prompt = R.string.phone_auto_title
                    else controller.configure(context, mode = mode)
                }
            }
        )
    }
    SettingsSectionFooter(stringResource(if (status.mode == Mode.AUTO) R.string.phone_auto_note else R.string.phone_safe_note))

    val canToggle = status.shell || ready || shizuku == ShizukuAutomation.Status.UNAUTHORIZED
    val discovered by PhoneAgentMcp.discovered.collectAsState()
    val localMode = !AuthPreferences.isRemoteEndpoint() && !AuthPreferences.currentRemoteMode
    DsSettingsGroup(if (status.shareWithLocalAgents) 3 else 4) { i ->
        if (i == 0) {
            val enabled = status.shareWithLocalAgents
            DsSettingsRow(stringResource(R.string.phone_local_agents), icon = DsRoundedIcons.Mcp,
                subtitle = stringResource(when {
                    !localMode -> R.string.phone_local_agents_remote
                    !enabled -> R.string.phone_local_agents_off
                    !running -> R.string.phone_needs_access
                    status.state != State.READY -> R.string.phone_local_agents_paused
                    discovered -> R.string.phone_local_agents_discovered
                    else -> R.string.phone_local_agents_pending
                }),
                enabled = localMode || enabled,
                trailing = { DsSwitch(checked = enabled, onCheckedChange = null, enabled = localMode || enabled) },
                onClick = { PhoneAgentMcp.setEnabled(context, !enabled) })
        } else if (i == 1) {
            DsSettingsRow(stringResource(R.string.phone_system), icon = DsRoundedIcons.Terminal,
                subtitle = if (!ready) stringResource(R.string.phone_system_offline) else null,
                trailing = { DsSwitch(checked = status.shell, onCheckedChange = null, enabled = canToggle) },
                enabled = canToggle,
                onClick = {
                    if (status.shell) controller.configure(context, shell = false)
                    else if (!ready) ShizukuAutomation.requestPermission()
                    else prompt = R.string.phone_system
                })
        } else if (!status.shareWithLocalAgents && i == 2) {
            DsSettingsRow(
                stringResource(if (count != null && count!! >= 0) R.string.phone_reconnect else R.string.phone_connect),
                icon = DsRoundedIcons.Mcp,
                subtitle = when {
                    !local -> stringResource(R.string.phone_codex_shortcut_unavailable)
                    busy -> stringResource(R.string.phone_busy)
                    !running -> stringResource(if (ready) R.string.phone_connect_access else R.string.phone_needs_access)
                    count == null -> stringResource(R.string.phone_connect_note)
                    count == -1 -> stringResource(R.string.phone_failed)
                    count == 0 -> stringResource(R.string.phone_saved)
                    else -> stringResource(R.string.phone_connected, count!!)
                },
                enabled = local && !busy && (running || ready),
                onClick = { if (running) connect() else authorize { connect() } }
            )
        } else {
            DsSettingsRow(stringResource(R.string.phone_shared_mcp), icon = DsRoundedIcons.Extensions,
                subtitle = stringResource(R.string.phone_shared_mcp_note), showChevron = true,
                onClick = onOpenSharedMcp)
        }
    }

    if (running || status.state != State.READY) {
        val active = status.state == State.READY
        DsSectionHeader(stringResource(R.string.phone_controls))
        DsSettingsGroup(if (status.state == State.STOPPED) 1 else 2) { i ->
            if (i == 0) {
                DsSettingsRow(stringResource(when (status.state) {
                    State.READY -> R.string.phone_pause
                    State.PAUSED -> R.string.phone_resume
                    State.STOPPED -> R.string.phone_restart
                }), subtitle = status.activity, icon = if (active) DsRoundedIcons.Pause else DsRoundedIcons.Play,
                    onClick = { controller.configure(context, state = if (active) State.PAUSED else State.READY) })
            } else {
                DsSettingsRow(stringResource(R.string.phone_stop), icon = DsRoundedIcons.Stop, destructive = true,
                    onClick = { controller.configure(context, state = State.STOPPED) })
            }
        }
        SettingsSectionFooter(stringResource(R.string.phone_controls_note))
    }
    val request = status.request
    if (request != null) {
        DsConfirmDialog(title = status.activity ?: stringResource(R.string.phone_review), message = request.description,
            confirmLabel = stringResource(R.string.phone_once), dismissLabel = stringResource(R.string.phone_reject),
            onConfirm = { controller.respond(context, request.id, true) },
            onDismiss = { controller.respond(context, request.id, false) })
    } else prompt?.let { title ->
        val automatic = title == R.string.phone_auto_title
        DsConfirmDialog(title = stringResource(title),
            message = stringResource(if (automatic) R.string.phone_auto_warning else R.string.phone_system_note),
            confirmLabel = stringResource(R.string.phone_enable), dismissLabel = stringResource(R.string.phone_cancel),
            destructive = true, onDismiss = { prompt = null }, onConfirm = {
                prompt = null
                if (automatic) controller.configure(context, mode = Mode.AUTO)
                else controller.configure(context, shell = true)
            })
    }
}
