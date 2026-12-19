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
import androidx.compose.ui.platform.LocalContext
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
    val context = LocalContext.current
    val remoteMode = AuthPreferences.currentRemoteMode
    val coroutineScope = rememberCoroutineScope()

    val useSshTerminal by authPrefs.useSshTerminal.collectAsState(initial = false)
    val persistedSshHost by authPrefs.termuxSshHost.collectAsState(initial = null)
    val persistedSshPort by authPrefs.termuxSshPort.collectAsState(initial = null)
    val persistedSshUser by authPrefs.termuxSshUser.collectAsState(initial = null)
    val persistedSshPass by authPrefs.termuxSshPass.collectAsState(initial = null)
    val terminalDisplay = authPrefs.terminalDisplay
    val appearance by terminalDisplay.current.collectAsState()

    val sshHost = persistedSshHost ?: "127.0.0.1"
    val sshPort = persistedSshPort ?: 8022
    val sshUser = persistedSshUser ?: "root"
    val sshPass = persistedSshPass ?: "root"

    var isTestingSsh by remember { mutableStateOf(false) }
    var sshTestStatus by remember { mutableStateOf<String?>(null) }
    var sshTestTone by remember { mutableStateOf(DsStatusTone.NEUTRAL) }

    var fontSizeState by remember { mutableIntStateOf(appearance.fontSize) }
    var isDraggingFontSlider by remember { mutableStateOf(false) }
    val cursorStyleState = appearance.cursorStyle
    val bufferSizeState = appearance.bufferSize
    var expandedAppearanceRow by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(appearance.fontSize) {
        if (!isDraggingFontSlider) fontSizeState = appearance.fontSize
    }

    fun toggleAppearanceRow(id: String) {
        expandedAppearanceRow = if (expandedAppearanceRow == id) null else id
    }

    DsSettingsSubPage {
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSectionHeader(title = stringResource(R.string.agclio_terminal_session_section))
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
                        title = stringResource(R.string.agclio_terminal_ssh_configuration),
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
                        val target = "${sshHost.trim()}:$sshPort"
                        sshTestStatus = context.getString(R.string.ssh_test_connecting, target)
                        coroutineScope.launch {
                            val res = ai.antigem.data.ssh.SshSessionFactory.testConnection(
                                host = sshHost.trim(),
                                port = sshPort,
                                user = sshUser.trim(),
                                pass = sshPass
                            )
                            isTestingSsh = false
                            sshTestTone = if (res.isSuccess) DsStatusTone.SUCCESS else DsStatusTone.DANGER
                            val detail = res.exceptionOrNull()?.localizedMessage?.takeIf { it.isNotBlank() }
                            sshTestStatus = when {
                                res.isSuccess -> context.getString(R.string.ssh_test_success, target)
                                detail != null -> context.getString(R.string.agclio_terminal_ssh_failure_detail, detail)
                                else -> context.getString(R.string.ssh_test_failure)
                            }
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
            DsSectionHeader(title = stringResource(R.string.agclio_terminal_appearance_section))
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
                                            terminalDisplay.setFontSize(fontSizeState)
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
                                    SettingsSegments(cursorOptions, cursorStyleState, terminalDisplay::setCursorStyle)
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
                                    SettingsSegments(bufferOptions, clampedBuffer, terminalDisplay::setBufferSize)
                                }
                            }
                        }
                    }
                }
            }
        }

    }
}
