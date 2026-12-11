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
import ai.antigem.ui.designsystem.dsGroupedCardColor
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/**
 * Settings → Terminal: self-contained vertical slice backed directly by [AuthPreferences].
 * Subscribes to terminal & SSH preferences only while this page is composed and persists
 * updates through the shared DataStore single source of truth.
 */
@Composable
internal fun TerminalSettingsScreen(
    authPrefs: AuthPreferences,
    onOpenSshConfig: () -> Unit = {}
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

    var isTestingSsh by remember { mutableStateOf(false) }
    var sshTestStatus by remember { mutableStateOf<String?>(null) }
    var sshTestTone by remember { mutableStateOf(DsStatusTone.NEUTRAL) }

    var fontSizeState by remember { mutableIntStateOf(persistedFontSize ?: 14) }
    var isDraggingFontSlider by remember { mutableStateOf(false) }
    var cursorStyleState by remember { mutableStateOf(persistedCursorStyle ?: "BAR") }
    var bufferSizeState by remember { mutableIntStateOf(persistedBufferSize ?: 5000) }
    var themeState by remember { mutableStateOf(persistedTheme ?: "DEFAULT") }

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
        Column(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
            SettingsSectionTitle("会话与连接")
            GroupedSettingsSurface(1) {
                if (remoteMode) {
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
        }


        if (useSshTerminal && !remoteMode) {
            SettingsGroupCard {
                SettingsDetailRow(
                    title = "SSH 连接配置",
                    value = "$sshUser@$sshHost:$sshPort",
                    icon = DsRoundedIcons.Server,
                    onClick = onOpenSshConfig
                )
            }
            if (sshTestStatus != null) {
                DsHintBanner(
                    text = sshTestStatus ?: "",
                    tone = sshTestTone
                )
            }
            DsButton(
                text = stringResource(R.string.settings_dialog_test_ssh_connection),
                onClick = {
                    isTestingSsh = true
                    sshTestTone = DsStatusTone.NEUTRAL
                    sshTestStatus = "正在测试到 $sshHost:$sshPort 的 SSH 连接…"
                    coroutineScope.launch {
                        val res = ai.antigem.data.ssh.SshSessionFactory.testConnection(
                            host = sshHost.trim(),
                            port = sshPort,
                            user = sshUser.trim(),
                            pass = sshPass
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
        }

        Column(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
            SettingsSectionTitle("外观与缓冲")
            SettingsContentCard {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(ai.antigem.theme.AntiGemDesign.radii.md))
                        .background(ai.antigem.theme.AppColors.terminalBg)
                ) {
                    val cursor = when (cursorStyleState) {
                        "BLOCK" -> "\u2588"
                        "UNDERLINE" -> "_"
                        else -> "\u258F"
                    }
                    Text(
                        "\u276F pwd\n~/projects\n\u276F $cursor",
                        modifier = Modifier.padding(SettingsDesign.PageGutter),
                        color = ai.antigem.theme.AppColors.terminalFg,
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
                DsHairlineDivider()
                Spacer(Modifier.height(AntiGemDesign.spacing.md))
                Text(stringResource(R.string.settings_dialog_scrollback_buffer), style = AntiGemDesign.typography.rowTitle)
                SettingsSegments(
                    listOf(1000 to "1k", 5000 to "5k", 10000 to "10k", 20000 to "20k", 50000 to "50k", 100000 to "∞"),
                    bufferSizeState.coerceAtMost(100000)
                ) { size ->
                    bufferSizeState = size
                    saveTerminalPreferences(fontSizeState, cursorStyleState, size, themeState)
                }
            }
        }

        TerminalLauncherSettings(authPrefs, dsGroupedCardColor())
    }
}
