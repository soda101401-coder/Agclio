package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSettingsSubPage
import ai.antigem.ui.designsystem.DsSlider
import ai.antigem.ui.designsystem.DsStatusTone
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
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
    var expandedAppearanceRow by remember { mutableStateOf<String?>(null) }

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

    fun toggleAppearanceRow(id: String) {
        expandedAppearanceRow = if (expandedAppearanceRow == id) null else id
    }

    DsSettingsSubPage {
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSectionHeader(title = "会话与连接")
            DsSettingsGroup(1) {
                if (remoteMode) {
                    SettingsDetailRow(
                        title = stringResource(R.string.agclio_terminal_connection_mode),
                        value = "SSH",
                        description = stringResource(R.string.agclio_terminal_remote_inherited),
                        showChevron = false
                    )
                } else {
                    Column(
                        Modifier.padding(AgclioDesign.spacing.cardPadding),
                        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                    ) {
                        Text(stringResource(R.string.agclio_terminal_connection_mode),
                            style = AgclioDesign.typography.rowTitle)
                        SettingsSegments(listOf(
                            false to stringResource(R.string.agclio_terminal_local),
                            true to "SSH"
                        ), useSshTerminal) { enabled ->
                            if (enabled != useSshTerminal) settingsWriteScope.launch {
                                authPrefs.setUseSshTerminal(enabled)
                            }
                        }
                    }
                }
            }
        }

        DsExpandableContent(expanded = useSshTerminal && !remoteMode) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
            ) {
                DsGroupedCard {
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
        }

        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSectionHeader(title = "外观与缓冲")
            DsGroupedCard(contentPadding = PaddingValues(AgclioDesign.spacing.cardPadding)) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(ai.antigem.theme.AgclioDesign.radii.md))
                        .background(ai.antigem.theme.AppColors.terminalBg)
                ) {
                    val cursor = when (cursorStyleState) {
                        "BLOCK" -> "\u2588"
                        "UNDERLINE" -> "_"
                        else -> "\u258F"
                    }
                    Text(
                        "\u276F pwd\n~/projects\n\u276F $cursor",
                        modifier = Modifier.padding(AgclioDesign.spacing.cardPadding),
                        color = ai.antigem.theme.AppColors.terminalFg,
                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                        fontSize = fontSizeState.sp,
                        lineHeight = (fontSizeState + 6).sp
                    )
                }
            }
            val cursorOptions = listOf(
                "BLOCK" to stringResource(R.string.settings_terminal_cursor_block),
                "UNDERLINE" to stringResource(R.string.settings_terminal_cursor_underline),
                "BAR" to stringResource(R.string.settings_terminal_cursor_bar)
            )
            val cursorLabel = cursorOptions.firstOrNull { it.first == cursorStyleState }?.second ?: cursorOptions.last().second
            val bufferOptions = listOf(1000 to "1k", 5000 to "5k", 10000 to "10k", 20000 to "20k", 50000 to "50k", 100000 to "100k")
            val clampedBuffer = bufferSizeState.coerceAtMost(100000)
            val bufferLabel = bufferOptions.firstOrNull { it.first == clampedBuffer }?.second ?: "$clampedBuffer"

            DsSettingsGroup(3) { index ->
                when (index) {
                    0 -> {
                        val expanded = expandedAppearanceRow == "fontSize"
                        Column(modifier = Modifier.fillMaxWidth()) {
                            DsSettingsRow(
                                title = stringResource(R.string.settings_dialog_font_size),
                                trailingText = "${fontSizeState} sp",
                                expanded = expanded,
                                onClick = { toggleAppearanceRow("fontSize") }
                            )
                            DsExpandableContent(expanded = expanded) {
                                DsHairlineDivider(modifier = Modifier.padding(horizontal = AgclioDesign.spacing.lg))
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(
                                            start = AgclioDesign.spacing.lg,
                                            end = AgclioDesign.spacing.lg,
                                            top = AgclioDesign.spacing.sm,
                                            bottom = AgclioDesign.spacing.md
                                        )
                                ) {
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
                                        valueRange = 10f..24f,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                            }
                        }
                    }
                    1 -> {
                        val expanded = expandedAppearanceRow == "cursorStyle"
                        Column(modifier = Modifier.fillMaxWidth()) {
                            DsSettingsRow(
                                title = stringResource(R.string.settings_dialog_cursor_style),
                                trailingText = cursorLabel,
                                expanded = expanded,
                                onClick = { toggleAppearanceRow("cursorStyle") }
                            )
                            DsExpandableContent(expanded = expanded) {
                                DsHairlineDivider(modifier = Modifier.padding(horizontal = AgclioDesign.spacing.lg))
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(
                                            start = AgclioDesign.spacing.lg,
                                            end = AgclioDesign.spacing.lg,
                                            top = AgclioDesign.spacing.md,
                                            bottom = AgclioDesign.spacing.lg
                                        )
                                ) {
                                    SettingsSegments(cursorOptions, cursorStyleState) { style ->
                                        cursorStyleState = style
                                        saveTerminalPreferences(fontSizeState, style, bufferSizeState, themeState)
                                    }
                                }
                            }
                        }
                    }
                    else -> {
                        val expanded = expandedAppearanceRow == "bufferSize"
                        Column(modifier = Modifier.fillMaxWidth()) {
                            DsSettingsRow(
                                title = stringResource(R.string.settings_dialog_scrollback_buffer),
                                trailingText = bufferLabel,
                                expanded = expanded,
                                onClick = { toggleAppearanceRow("bufferSize") }
                            )
                            DsExpandableContent(expanded = expanded) {
                                DsHairlineDivider(modifier = Modifier.padding(horizontal = AgclioDesign.spacing.lg))
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(
                                            start = AgclioDesign.spacing.lg,
                                            end = AgclioDesign.spacing.lg,
                                            top = AgclioDesign.spacing.md,
                                            bottom = AgclioDesign.spacing.lg
                                        )
                                ) {
                                    SettingsSegments(bufferOptions, clampedBuffer) { size ->
                                        bufferSizeState = size
                                        saveTerminalPreferences(fontSizeState, cursorStyleState, size, themeState)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

    }
}
