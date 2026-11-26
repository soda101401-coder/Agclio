package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.theme.AppColors
import ai.antigem.theme.QuotaGreen
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.designsystem.DsPrimaryPillButton
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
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

/**
 * Settings → Terminal: self-contained vertical slice backed directly by [AuthPreferences].
 * Subscribes to terminal & SSH preferences only while this page is composed and persists
 * updates through the shared DataStore single source of truth.
 */
@Composable
internal fun TerminalSettingsScreen(
    authPrefs: AuthPreferences,
    onOpenLocalTerminal: () -> Unit,
    /** Where agents run (the phone's runtime: install, switch, delete). */
    onOpenRuntime: () -> Unit = {}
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
    var sshSaveFeedback by remember { mutableStateOf<String?>(null) }

    var fontSizeState by remember { mutableIntStateOf(persistedFontSize ?: 14) }
    var isDraggingFontSlider by remember { mutableStateOf(false) }
    var cursorStyleState by remember { mutableStateOf(persistedCursorStyle ?: "BAR") }
    var bufferSizeState by remember { mutableIntStateOf(persistedBufferSize ?: 20000) }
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
            .bouncyVerticalScroll(rememberScrollState())
            .padding(SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SettingsSectionTitle(stringResource(R.string.settings_section_servers_title))
            GroupedSettingsSurface(2, MaterialTheme.colorScheme.surface) { index ->
                when (index) {
                    0 -> SettingsDetailRow(
                        title = stringResource(R.string.settings_section_servers_title),
                        value = stringResource(
                            if (remoteMode || useSshTerminal) R.string.settings_dialog_ssh_mode
                            else R.string.settings_dialog_local_mode
                        ),
                        icon = Icons.Outlined.Terminal,
                        onClick = onOpenRuntime
                    )
                    else -> SettingsDetailRow(
                        title = stringResource(
                            if (remoteMode) R.string.settings_dialog_terminal_on_the_remote_server
                            else R.string.settings_dialog_use_terminal_via_ssh
                        ),
                        description = stringResource(
                            if (remoteMode) R.string.settings_dialog_runs_on_your_remote_server_over_ssh
                            else R.string.settings_dialog_direct_ssh_to_termux_sshd_without_local
                        ),
                        trailing = if (remoteMode) null else {
                            {
                                SettingsSwitch(useSshTerminal, { enabled ->
                                    settingsWriteScope.launch {
                                        authPrefs.setUseSshTerminal(enabled)
                                        if (enabled) authPrefs.setTerminalToolEnabled(true)
                                    }
                                })
                            }
                        }
                    )
                }
            }
        }

        if (remoteMode || useSshTerminal) {
            SettingsContentCard {
                if (remoteMode) {
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = "远程服务器模式已开启：终端和 shell 使用“设置 › 服务器”中的 SSH 登录。" +
                            (if (sshHost.isNotBlank()) " ($sshUser@$sshHost:$sshPort)" else "") + "这里没有需要设置的项目。",
                        fontSize = 11.5.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                    )
                }

                if (useSshTerminal && !remoteMode) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = hostState,
                            onValueChange = {
                                hostState = it
                                isSshFormDirty = true
                                sshTestStatus = null
                                sshSaveFeedback = null
                            },
                            label = { Text(stringResource(R.string.settings_dialog_ssh_host)) },
                            modifier = Modifier.weight(2f),
                            singleLine = true,
                            shape = RoundedCornerShape(8.dp)
                        )
                        OutlinedTextField(
                            value = portState,
                            onValueChange = {
                                portState = it
                                isSshFormDirty = true
                                sshTestStatus = null
                                sshSaveFeedback = null
                            },
                            label = { Text(stringResource(R.string.cloud_preview_port)) },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            shape = RoundedCornerShape(8.dp)
                        )
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = userState,
                            onValueChange = {
                                userState = it
                                isSshFormDirty = true
                                sshTestStatus = null
                                sshSaveFeedback = null
                            },
                            label = { Text(stringResource(R.string.servers_settings_screen_user)) },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            shape = RoundedCornerShape(8.dp)
                        )
                        OutlinedTextField(
                            value = passState,
                            onValueChange = {
                                passState = it
                                isSshFormDirty = true
                                sshTestStatus = null
                                sshSaveFeedback = null
                            },
                            label = { Text(stringResource(R.string.settings_dialog_password)) },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            shape = RoundedCornerShape(8.dp)
                        )
                    }

                    if (sshTestStatus != null) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = sshTestStatus ?: "",
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = if (sshTestStatus?.startsWith("✓") == true) QuotaGreen else Color.Red
                        )
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    OutlinedButton(
                        onClick = {
                            isTestingSsh = true
                            sshTestStatus = "正在测试到 $hostState 的 SSH 连接…"
                            coroutineScope.launch {
                                val res = ai.antigem.data.ssh.SshSessionManager.testConnection(
                                    host = hostState.trim(),
                                    port = portState.toIntOrNull() ?: sshPort,
                                    user = userState.trim(),
                                    pass = passState
                                )
                                isTestingSsh = false
                                sshTestStatus = if (res.isSuccess) "✓ SSH 连接成功！"
                                else "✗ 失败：${res.exceptionOrNull()?.localizedMessage ?: "连接被拒绝"}"
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(8.dp),
                        enabled = !isTestingSsh
                    ) {
                        if (isTestingSsh) {
                            CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                            Spacer(modifier = Modifier.width(8.dp))
                        }
                        Text(stringResource(R.string.settings_dialog_test_ssh_connection), fontSize = 12.sp)
                    }

                    if (sshSaveFeedback != null) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(8.dp),
                            color = QuotaGreen.copy(alpha = 0.12f)
                        ) {
                            Text(
                                text = sshSaveFeedback ?: "",
                                fontSize = 12.sp,
                                color = QuotaGreen,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(10.dp)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    Button(
                        onClick = {
                            val p = portState.toIntOrNull() ?: sshPort
                            val h = hostState.trim()
                            val u = userState.trim()
                            val pass = passState
                            isSshFormDirty = false
                            settingsWriteScope.launch {
                                authPrefs.saveSshSettings(h, p, u, pass)
                            }
                            sshSaveFeedback = "✓ SSH settings saved successfully!"
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(8.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = AppColors.primary)
                    ) {
                        Icon(imageVector = Icons.Default.Save, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.settings_dialog_save_ssh_settings), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    }
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SettingsSectionTitle(stringResource(R.string.settings_dialog_terminal_customization))
            SettingsContentCard {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = Color(0xFF181818),
                    contentColor = Color(0xFFFDFDFD)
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
                Spacer(Modifier.height(16.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(stringResource(R.string.settings_dialog_font_size), Modifier.weight(1f))
                    Text("${fontSizeState} sp", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Slider(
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
                HorizontalDivider()
                Spacer(Modifier.height(12.dp))
                Text(stringResource(R.string.settings_dialog_cursor_style))
                SettingsSegments(
                    listOf("BLOCK" to "方块 █", "UNDERLINE" to "下划线 _", "BAR" to "竖线 |"),
                    cursorStyleState
                ) { style ->
                    cursorStyleState = style
                    saveTerminalPreferences(fontSizeState, style, bufferSizeState, themeState)
                }
            }
        }

        SettingsContentCard {
            Text(stringResource(R.string.settings_dialog_scrollback_buffer))
            SettingsSegments(
                listOf(1000 to "1k", 5000 to "5k", 10000 to "10k", 20000 to "20k", 50000 to "50k", 100000 to "∞"),
                bufferSizeState.coerceAtMost(100000)
            ) { size ->
                bufferSizeState = size
                saveTerminalPreferences(fontSizeState, cursorStyleState, size, themeState)
            }
        }
    }
}
