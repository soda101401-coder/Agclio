package com.agclio.ui.settings

import com.agclio.core.resources.R
import com.agclio.data.adb.ShizukuAutomation
import com.agclio.data.automation.AutomationControl
import com.agclio.data.automation.AutomationControl.State
import com.agclio.data.automation.background.ExperimentalPhoneSession
import com.agclio.data.local.LocalServerManager
import com.agclio.data.preferences.AuthPreferences
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsSwitch
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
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
    val secondarySelected by ExperimentalPhoneSession.enabledState.collectAsStateWithLifecycle()
    val secondaryState by ExperimentalPhoneSession.state.collectAsStateWithLifecycle()
    val phoneStatus = phoneControlPresentation(running, status.state, secondarySelected, secondaryState)
    val hostStatus by LocalServerManager.status.collectAsStateWithLifecycle()
    val prefs = remember(context) { AuthPreferences.getInstance(context) }
    val remoteMode by prefs.observeRemoteMode().collectAsStateWithLifecycle(initialValue = AuthPreferences.currentRemoteMode)
    val ready = shizuku == ShizukuAutomation.Status.READY
    var prompt by remember { mutableStateOf<Int?>(null) }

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

    ExperimentalPhoneSettings()
    BackgroundPhoneSettings()

    if (running || status.state != State.READY) {
        val active = status.state == State.READY
        DsSectionHeader(
            title = stringResource(R.string.phone_controls),
            subtitle = stringResource(phoneStatus.labelRes),
        )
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
    SettingsSectionFooter(stringResource(
        R.string.phone_host_service_status, stringResource(phoneHostServiceStatusRes(remoteMode, hostStatus)),
    ))
    prompt?.let {
        DsConfirmDialog(title = stringResource(R.string.phone_system),
            message = stringResource(R.string.phone_system_note),
            confirmLabel = stringResource(R.string.phone_enable), dismissLabel = stringResource(R.string.phone_cancel),
            destructive = true, onDismiss = { prompt = null }, onConfirm = {
                prompt = null
                controller.configure(context, shell = true)
            })
    }
}
