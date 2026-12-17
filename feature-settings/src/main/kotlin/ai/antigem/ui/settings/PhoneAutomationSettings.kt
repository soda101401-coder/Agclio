package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.adb.ShizukuAutomation
import ai.antigem.data.agent.extensions.SharedMcpManager
import ai.antigem.data.agent.extensions.syncPhoneAutomation
import ai.antigem.data.automation.AutomationControl
import ai.antigem.data.automation.AutomationControl.Mode
import ai.antigem.data.automation.AutomationControl.State
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AndroidLocalBridgeServer
import ai.antigem.data.remote.PhoneAgentMcp
import ai.antigem.domain.model.AgentKind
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

@Composable
internal fun PhoneAutomationSettings(
    sharedMcp: SharedMcpManager?,
    enabledAgents: Set<AgentKind>,
    running: Boolean,
    shizuku: ShizukuAutomation.Status,
    onOpenSharedMcp: () -> Unit
) {
    val context = LocalContext.current
    val controller = AutomationControl
    LaunchedEffect(context) { controller.initialize(context) }
    val status by controller.status.collectAsState()
    val scope = rememberCoroutineScope()
    val ready = shizuku == ShizukuAutomation.Status.READY
    var prompt by remember { mutableStateOf<Int?>(null) }
    var busy by remember { mutableStateOf(false) }

    fun toggleShareWithLocalAgents(enable: Boolean) {
        if (busy) return
        busy = true
        PhoneAgentMcp.setEnabled(context, enable)
        scope.launch {
            try {
                if (sharedMcp != null) {
                    val preset = if (enable) {
                        val bridge = AndroidLocalBridgeServer.instance
                        bridge.start(context)
                        withTimeoutOrNull(3_000L) {
                            while (bridge.listeningPort() == null) delay(50)
                            bridge.androidAutomationPreset()
                        }
                    } else null
                    runCatching { sharedMcp.syncPhoneAutomation(enable, preset, enabledAgents) }
                        .onFailure { if (it is CancellationException) throw it }
                }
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
    val runtime by remember(context) { RuntimeEnvironments.observeCurrent(context) }
        .collectAsState(initial = RuntimeEnvironments.current(context))
    val discoveredNames = discovered.filter { it.runtimeId == runtime.id }
        .distinctBy { it.providerId }.map { it.name }.sorted().joinToString(", ")
    val localMode = !AuthPreferences.isRemoteEndpoint() && !AuthPreferences.currentRemoteMode
    DsSettingsGroup(3) { i ->
        when (i) {
            0 -> {
                val enabled = status.shareWithLocalAgents
                DsSettingsRow(stringResource(R.string.phone_local_agents), icon = DsRoundedIcons.Mcp,
                    subtitle = when {
                        !localMode -> stringResource(R.string.phone_local_agents_remote)
                        busy -> stringResource(R.string.phone_busy)
                        !enabled -> stringResource(R.string.phone_local_agents_off)
                        !running -> stringResource(R.string.phone_needs_access)
                        status.state != State.READY -> stringResource(R.string.phone_local_agents_paused)
                        discoveredNames.isNotEmpty() -> stringResource(R.string.phone_local_agents_discovered, discoveredNames)
                        else -> stringResource(R.string.phone_local_agents_pending)
                    },
                    enabled = !busy && (localMode || enabled),
                    trailing = { DsSwitch(checked = enabled, onCheckedChange = null, enabled = !busy && (localMode || enabled)) },
                    onClick = { toggleShareWithLocalAgents(!enabled) })
            }
            1 -> {
                DsSettingsRow(stringResource(R.string.phone_system), icon = DsRoundedIcons.Terminal,
                    subtitle = if (!ready) stringResource(R.string.phone_system_offline) else null,
                    trailing = { DsSwitch(checked = status.shell, onCheckedChange = null, enabled = canToggle) },
                    enabled = canToggle,
                    onClick = {
                        if (status.shell) controller.configure(context, shell = false)
                        else if (!ready) ShizukuAutomation.requestPermission()
                        else prompt = R.string.phone_system
                    })
            }
            else -> {
                DsSettingsRow(stringResource(R.string.phone_shared_mcp), icon = DsRoundedIcons.Extensions,
                    subtitle = stringResource(R.string.phone_shared_mcp_note), showChevron = true,
                    onClick = onOpenSharedMcp)
            }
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
