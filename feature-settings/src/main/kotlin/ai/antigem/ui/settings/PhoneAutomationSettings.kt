package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.adb.ShizukuAutomation
import ai.antigem.data.automation.AutomationControl
import ai.antigem.data.automation.AutomationControl.Mode
import ai.antigem.data.automation.AutomationControl.State
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsOptionRow
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.unit.dp

@Composable
internal fun PhoneAutomationSettings(
    running: Boolean,
    shizuku: ShizukuAutomation.Status,
) {
    val context = LocalContext.current
    val controller = AutomationControl
    LaunchedEffect(context) { controller.initialize(context) }
    val status by controller.status.collectAsStateWithLifecycle()
    val ready = shizuku == ShizukuAutomation.Status.READY
    var prompt by remember { mutableStateOf<Int?>(null) }

    DsGroupedCard {
        DsOptionRow(
            title = stringResource(R.string.phone_policy),
            subtitle = stringResource(if (status.mode == Mode.AUTO) R.string.phone_auto_note else R.string.phone_safe_note),
            options = listOf(
                DsSegmentOption(Mode.CONFIRM_RISK, stringResource(R.string.phone_safe)),
                DsSegmentOption(Mode.AUTO, stringResource(R.string.phone_auto))
            ),
            selected = status.mode,
            onSelect = { mode ->
                if (mode != status.mode) {
                    if (mode == Mode.AUTO) prompt = R.string.phone_auto_title
                    else controller.configure(context, mode = mode)
                }
            }
        )
    }
    SettingsSectionFooter(stringResource(R.string.phone_models_auto_note))

    val canToggle = status.shell || ready || shizuku == ShizukuAutomation.Status.UNAUTHORIZED
    DsSettingsGroup(1) { _ ->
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

    if (running || status.state != State.READY) {
        val active = status.state == State.READY
        DsSectionHeader(stringResource(R.string.phone_controls))
        DsSettingsGroup(if (status.state == State.STOPPED) 1 else 2, dividerStartIndent = 54.dp) { i ->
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
