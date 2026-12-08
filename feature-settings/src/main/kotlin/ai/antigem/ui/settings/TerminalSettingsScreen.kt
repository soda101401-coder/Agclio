package ai.antigem.ui.settings

import androidx.compose.foundation.layout.navigationBarsPadding
import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.core.resources.R
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.theme.AppColors
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.QuotaGreen
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsPasswordField
import ai.antigem.ui.designsystem.DsSlider
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon

/**
 * Settings → Terminal: self-contained vertical slice backed directly by [AuthPreferences].
 * Subscribes to terminal & SSH preferences only while this page is composed and persists
 * updates through the shared DataStore single source of truth.
 */
@Composable
internal fun TerminalSettingsScreen(
    authPrefs: AuthPreferences,
    onOpenLocalTerminal: () -> Unit
) {
    val remoteMode = AuthPreferences.currentRemoteMode
    val coroutineScope = rememberCoroutineScope()

    val useSshTerminal by authPrefs.useSshTerminal.collectAsState(initial = false)
    val persistedSshHost by authPrefs.termuxSshHost.collectAsState(initial = null)
    val persistedSshPort by authPrefs.termuxSshPort.collectAsState(initial = null)
    val persistedSshUser by authPrefs.termuxSshUser.collectAsState(initial = null)
    val persistedSshPass by authPrefs.termuxSshPass.collectAsState(initial = null)
    val persistedFontSize by authPrefs.terminalFontSize.collectAsState(initial = null)
    val persistedCursorStyle by authPrefs.terminalCursorStyle.collectAsState(initial = null)
    val persistedBufferSize by authPrefs.terminalBufferSize.collectAsState(initial = null)
    val persistedTheme by authPrefs.terminalTheme.collectAsState(initial = null)

    val sshHost = persistedSshHost ?: "127.0.0.1"
    val sshPort = persistedSshPort ?: 8022
    val sshUser = persistedSshUser ?: "root"
    val sshPass = persistedSshPass ?: "root"

    var hostState by remember { mutableStateOf(sshHost) }
    var portState by remember { mutableStateOf(sshPort.toString()) }
    var userState by remember { mutableStateOf(sshUser) }
    var passState by remember { mutableStateOf(sshPass) }
    var isSshFormDirty by remember { mutableStateOf(false) }
    var isTestingSsh by remember { mutableStateOf(false) }
    var sshTestStatus by remember { mutableStateOf<String?>(null) }
    var sshTestTone by remember { mutableStateOf(DsStatusTone.NEUTRAL) }
    var sshSaveFeedback by remember { mutableStateOf<String?>(null) }

    var fontSizeState by remember { mutableIntStateOf(persistedFontSize ?: 14) }
    var isDraggingFontSlider by remember { mutableStateOf(false) }
    var cursorStyleState by remember { mutableStateOf(persistedCursorStyle ?: "BAR") }
    var bufferSizeState by remember { mutableIntStateOf(persistedBufferSize ?: 5000) }
    var themeState by remember { mutableStateOf(persistedTheme ?: "DEFAULT") }

    // Hydrate editable SSH fields from DataStore on initial load and external updates,
    // without clobbering unsaved edits currently being typed by the user.
    LaunchedEffect(persistedSshHost, persistedSshPort, persistedSshUser, persistedSshPass) {
        if (!isSshFormDirty) {
            persistedSshHost?.let { hostState = it }
            persistedSshPort?.let { portState = it.toString() }
            persistedSshUser?.let { userState = it }
            persistedSshPass?.let { passState = it }
        }
    }
    LaunchedEffect(persistedFontSize) {
        val value = persistedFontSize
        if (value != null && !isDraggingFontSlider) fontSizeState = value
    }
    LaunchedEffect(persistedCursorStyle) {
        persistedCursorStyle?.let { cursorStyleState = it }
    }
    LaunchedEffect(persistedBufferSize) {
        persistedBufferSize?.let { bufferSizeState = it }
    }
    LaunchedEffect(persistedTheme) {
        persistedTheme?.let { themeState = it }
    }

    fun saveTerminalPreferences(fontSize: Int, cursorStyle: String, bufferSize: Int, theme: String) {
        settingsWriteScope.launch {
            authPrefs.saveTerminalPreferences(fontSize, cursorStyle, bufferSize, theme)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .bouncyVerticalScroll(rememberScrollState()).navigationBarsPadding()
            .padding(SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)
    ) {
        val runtimeLabel = currentSettingsRuntimeLabel()
        GroupedSettingsSurface(2, MaterialTheme.colorScheme.surface) { index ->
            if (index == 0) {
                SettingsDetailRow(
                    title = stringResource(R.string.settings_terminal_runtime),
                    value = runtimeLabel,
                    icon = DsRoundedIcons.Runtime,
                    showChevron = false
                )
            } else if (remoteMode) {
                SettingsDetailRow(
                    title = stringResource(R.string.agclio_terminal_connection_mode),
                    value = "SSH",
                    description = stringResource(R.string.agclio_terminal_remote_inherited),
                    showChevron = false
                )
            } else {
                Column(
                    Modifier.padding(SettingsDesign.PageGutter),
                    verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)
                ) {
                    Text(stringResource(R.string.agclio_terminal_connection_mode),
                        style = AntiGemDesign.typography.rowTitle)
                    SettingsSegments(listOf(
                        false to stringResource(R.string.agclio_terminal_local),
                        true to "SSH"
                    ), useSshTerminal) { enabled ->
                        if (enabled != useSshTerminal) settingsWriteScope.launch {
                            authPrefs.setUseSshTerminal(enabled)
                            if (enabled) authPrefs.setTerminalToolEnabled(true)
                        }
                    }
                }
            }
        }

        if (!remoteMode && !useSshTerminal) TerminalShellSettings()

        if (useSshTerminal && !remoteMode) {
            SettingsContentCard {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                    DsTextField(
                        value = hostState,
                        onValueChange = {
                            hostState = it
                            isSshFormDirty = true
                            sshTestStatus = null
                            sshSaveFeedback = null
                        },
                        label = stringResource(R.string.settings_dialog_ssh_host),
                        modifier = Modifier.weight(2f),
                        singleLine = true,
                        placeholder = "例如 192.168.1.10 或 example.com"
                    )
                    DsTextField(
                        value = portState,
                        onValueChange = {
                            portState = it
                            isSshFormDirty = true
                            sshTestStatus = null
                            sshSaveFeedback = null
                        },
                        label = stringResource(R.string.cloud_preview_port),
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        placeholder = "22"
                    )
                }

                Spacer(modifier = Modifier.height(AntiGemDesign.spacing.sm))

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                    DsTextField(
                        value = userState,
                        onValueChange = {
                            userState = it
                            isSshFormDirty = true
                            sshTestStatus = null
                            sshSaveFeedback = null
                        },
                        label = stringResource(R.string.servers_settings_screen_user),
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        placeholder = "例如 root 或 ubuntu"
                    )
                    DsPasswordField(
                        value = passState,
                        onValueChange = {
                            passState = it
                            isSshFormDirty = true
                            sshTestStatus = null
                            sshSaveFeedback = null
                        },
                        label = stringResource(R.string.settings_dialog_password),
                        showDescription = stringResource(R.string.settings_dialog_password),
                        hideDescription = stringResource(R.string.settings_dialog_password),
                        modifier = Modifier.weight(1f)
                    )
                }

                if (sshTestStatus != null) {
                    Spacer(modifier = Modifier.height(6.dp))
                    DsHintBanner(
                        text = sshTestStatus ?: "",
                        tone = sshTestTone
                    )
                }

                Spacer(modifier = Modifier.height(AntiGemDesign.spacing.md))

                DsButton(
                    text = stringResource(R.string.settings_dialog_test_ssh_connection),
                    onClick = {
                        isTestingSsh = true
                        sshTestTone = DsStatusTone.NEUTRAL
                        sshTestStatus = "正在测试到 $hostState 的 SSH 连接…"
                        coroutineScope.launch {
                            val res = ai.antigem.data.ssh.SshSessionManager.testConnection(
                                host = hostState.trim(),
                                port = portState.toIntOrNull() ?: sshPort,
                                user = userState.trim(),
                                pass = passState
                            )
                            isTestingSsh = false
                            sshTestTone = if (res.isSuccess) DsStatusTone.SUCCESS else DsStatusTone.DANGER
                            sshTestStatus = if (res.isSuccess) "SSH 连接成功"
                            else "失败：${res.exceptionOrNull()?.localizedMessage ?: "连接被拒绝"}"
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    kind = DsButtonKind.SECONDARY,
                    enabled = !isTestingSsh,
                    loading = isTestingSsh
                )

                if (sshSaveFeedback != null) {
                    Spacer(modifier = Modifier.height(AntiGemDesign.spacing.sm))
                    DsHintBanner(text = sshSaveFeedback ?: "", tone = DsStatusTone.SUCCESS)
                }

                Spacer(modifier = Modifier.height(AntiGemDesign.spacing.md))

                DsButton(
                    text = stringResource(R.string.settings_dialog_save_ssh_settings),
                    onClick = {
                        val p = portState.toIntOrNull() ?: sshPort
                        val h = hostState.trim()
                        val u = userState.trim()
                        val pass = passState
                        isSshFormDirty = false
                        settingsWriteScope.launch {
                            authPrefs.saveSshSettings(h, p, u, pass)
                        }
                        sshSaveFeedback = "SSH settings saved successfully!"
                    },
                    modifier = Modifier.fillMaxWidth(),
                    kind = DsButtonKind.PRIMARY
                )
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
            SettingsSectionTitle(stringResource(R.string.settings_dialog_terminal_customization))
            SettingsContentCard {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(ai.antigem.theme.AntiGemDesign.radii.md),
                    color = ai.antigem.theme.AppColors.terminalBg,
                    contentColor = ai.antigem.theme.AppColors.terminalFg
                ) {
                    val cursor = when (cursorStyleState) {
                        "BLOCK" -> "█"
                        "UNDERLINE" -> "_"
                        else -> "▏"
                    }
                    Text(
                        "❯ pwd\n~/projects\n❯ $cursor",
                        modifier = Modifier.padding(SettingsDesign.PageGutter),
                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                        fontSize = fontSizeState.sp,
                        lineHeight = (fontSizeState + 6).sp
                    )
                }
                Spacer(Modifier.height(AntiGemDesign.spacing.lg))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(stringResource(R.string.settings_dialog_font_size), Modifier.weight(1f), style = AntiGemDesign.typography.rowTitle)
                    Text("${fontSizeState} sp", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                DsSlider(
                    value = fontSizeState.toFloat().coerceIn(10f, 24f),
                    onValueChange = {
                        isDraggingFontSlider = true
                        fontSizeState = kotlin.math.round(it).toInt()
                    },
                    onValueChangeFinished = {
                        saveTerminalPreferences(fontSizeState, cursorStyleState, bufferSizeState, themeState)
                        isDraggingFontSlider = false
                    },
                    valueRange = 10f..24f
                )
                DsHairlineDivider()
                Spacer(Modifier.height(AntiGemDesign.spacing.md))
                Text(stringResource(R.string.settings_dialog_cursor_style), style = AntiGemDesign.typography.rowTitle)
                SettingsSegments(
                    listOf("BLOCK" to stringResource(R.string.settings_terminal_cursor_block), "UNDERLINE" to stringResource(R.string.settings_terminal_cursor_underline), "BAR" to stringResource(R.string.settings_terminal_cursor_bar)),
                    cursorStyleState
                ) { style ->
                    cursorStyleState = style
                    saveTerminalPreferences(fontSizeState, style, bufferSizeState, themeState)
                }
            }
        }

        SettingsContentCard {
            Text(stringResource(R.string.settings_dialog_scrollback_buffer), style = AntiGemDesign.typography.rowTitle)
            SettingsSegments(
                listOf(1000 to "1k", 5000 to "5k", 10000 to "10k", 20000 to "20k", 50000 to "50k", 100000 to "∞"),
                bufferSizeState.coerceAtMost(100000)
            ) { size ->
                bufferSizeState = size
                saveTerminalPreferences(fontSizeState, cursorStyleState, size, themeState)
            }
        }

        TerminalLauncherSettings(authPrefs, MaterialTheme.colorScheme.surface)
    }
}


/** Only new local interactive terminals use this setting. */
@Composable
private fun TerminalShellSettings() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val runtime by remember(context) { ai.antigem.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsState(initial = ai.antigem.data.local.RuntimeEnvironments.current(context))
    val shells = ai.antigem.data.local.TerminalShells
    val installs by shells.installs.collectAsState()
    val install = installs[runtime.id]
    val busy = install?.running == true
    var snapshot by remember(runtime.id) { mutableStateOf<ai.antigem.data.local.TerminalShells.Snapshot?>(null) }
    var error by remember(runtime.id) { mutableStateOf<String?>(null) }
    var saving by remember(runtime.id) { mutableStateOf(false) }
    var refresh by remember(runtime.id) { mutableIntStateOf(0) }

    if (!shells.supported(runtime)) return
    LaunchedEffect(runtime.id, busy, refresh) {
        try {
            snapshot = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                shells.snapshot(context, runtime)
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.message
        }
    }

    SettingsSection(
        title = stringResource(R.string.settings_terminal_default_shell),
        footer = "仅用于当前环境的新建交互式终端",
        action = {
            DsButton(
                text = stringResource(R.string.agent_sheet_ui_refresh),
                kind = DsButtonKind.TEXT,
                minHeight = 36.dp,
                enabled = !busy && !saving,
                onClick = { refresh++ }
            )
        }
    ) {
        SettingsGroupCard {
        val current = snapshot
        if (current != null) {
            ai.antigem.data.local.TerminalShells.Choice.entries.forEachIndexed { idx, choice ->
                val auto = choice == ai.antigem.data.local.TerminalShells.Choice.AUTO
                val available = auto || choice in current.installed
                val selected = current.selected == choice
                if (idx > 0) DsHairlineDivider()
                SettingsDetailRow(
                    title = if (auto) stringResource(R.string.settings_terminal_shell_auto) else choice.title,
                    description = if (auto) "使用环境原有默认值" else if (available) "已安装" else "未安装",
                    showChevron = false,
                    onClick = if (available && !selected && !busy && !saving) ({
                        val target = runtime
                        saving = true
                        error = null
                        scope.launch {
                            try {
                                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                    shells.select(context, target, choice)
                                }
                                refresh++
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                error = failure.message
                            } finally { saving = false }
                        }
                    }) else null,
                    trailing = when {
                        selected -> ({ Icon(DsRoundedIcons.Check, null, tint = MaterialTheme.colorScheme.onSurface) })
                        !available && current.canInstall &&
                            choice != ai.antigem.data.local.TerminalShells.Choice.SH -> ({
                            DsButton(text = "安装", kind = DsButtonKind.TEXT, enabled = !busy && !saving,
                                onClick = {
                                    error = if (shells.install(context, runtime, choice)) null
                                        else "当前环境已有软件包任务，请稍后重试。"
                                })
                        })
                        else -> ({ Spacer(Modifier.size(24.dp)) })
                    }
                )
            }
        }
        }
        if (busy) SettingsSectionFooter(install?.message?.ifBlank { "正在安装 Shell…" } ?: "正在安装 Shell…")
        val failure = error ?: install?.takeIf { it.failed }?.message
        failure?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
    }
}
