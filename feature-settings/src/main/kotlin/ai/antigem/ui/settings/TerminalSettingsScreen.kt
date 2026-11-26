package ai.antigem.ui.settings

import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.theme.QuotaGreen
import ai.antigem.ui.components.bouncyVerticalScroll
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.draw.clip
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
    cardBg: Color,
    cardBorder: BorderStroke,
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
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Mode Selector Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(containerColor = cardBg),
            border = cardBorder
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Terminal,
                        contentDescription = null,
                        tint = if (useSshTerminal) QuotaGreen else AppColors.primary,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = if (remoteMode) stringResource(R.string.settings_dialog_terminal_on_the_remote_server)
                                else stringResource(R.string.settings_dialog_use_terminal_via_ssh),
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Surface(
                                shape = RoundedCornerShape(4.dp),
                                color = if (useSshTerminal) QuotaGreen.copy(alpha = 0.15f)
                                else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f)
                            ) {
                                Text(
                                    text = if (useSshTerminal || remoteMode) stringResource(R.string.settings_dialog_ssh_mode)
                                    else stringResource(R.string.settings_dialog_local_mode),
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = if (useSshTerminal) QuotaGreen else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                                )
                            }
                        }
                        Text(
                            text = if (remoteMode) stringResource(R.string.settings_dialog_runs_on_your_remote_server_over_ssh)
                            else if (useSshTerminal) stringResource(R.string.settings_dialog_direct_ssh_to_termux_sshd_without_local)
                            else stringResource(R.string.settings_dialog_built_in_chroot_rootfs_environment),
                            fontSize = 11.5.sp,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                        )
                    }
                    if (!remoteMode) Switch(
                        checked = useSshTerminal,
                        onCheckedChange = { enabled ->
                            settingsWriteScope.launch {
                                authPrefs.setUseSshTerminal(enabled)
                                if (enabled) {
                                    authPrefs.setTerminalToolEnabled(true)
                                }
                            }
                        },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.White,
                            checkedTrackColor = QuotaGreen
                        )
                    )
                }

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
                    Spacer(modifier = Modifier.height(14.dp))
                    HorizontalDivider(thickness = 0.6.dp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f))
                    Spacer(modifier = Modifier.height(14.dp))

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
                } else if (!remoteMode) {
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = "终端标签页会在智能体运行的这台手机上打开 shell：AntiGem 的内置环境或 Ubuntu chroot，在「智能体运行在哪里」中选择（以及安装或删除）。",
                        fontSize = 11.5.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                    )
                    TextButton(onClick = onOpenRuntime) {
                        Text(stringResource(R.string.settings_section_servers_title), color = AppColors.primary)
                    }
                }
            }
        }

        // Terminal Appearance Customization Card
        Text(
            text = stringResource(R.string.settings_dialog_terminal_customization),
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface
        )

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(containerColor = cardBg),
            border = cardBorder
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                // Font Size
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(stringResource(R.string.settings_dialog_font_size), fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
                    Text(stringResource(R.string.settings_dialog_pt, fontSizeState.toString()), fontSize = 12.sp, fontWeight = FontWeight.Bold, color = AppColors.primary)
                }
                Slider(
                    value = fontSizeState.toFloat(),
                    onValueChange = {
                        isDraggingFontSlider = true
                        fontSizeState = it.toInt()
                        saveTerminalPreferences(fontSizeState, cursorStyleState, bufferSizeState, themeState)
                    },
                    onValueChangeFinished = {
                        isDraggingFontSlider = false
                        saveTerminalPreferences(fontSizeState, cursorStyleState, bufferSizeState, themeState)
                    },
                    valueRange = 10f..24f,
                    steps = 14,
                    colors = SliderDefaults.colors(thumbColor = AppColors.primary, activeTrackColor = AppColors.primary)
                )

                // Cursor Style
                Text(stringResource(R.string.settings_dialog_cursor_style), fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    val cursorOptions = listOf("BLOCK" to "方块 █", "UNDERLINE" to "下划线  ", "BAR" to "竖线 |")
                    cursorOptions.forEach { (style, label) ->
                        val isSel = cursorStyleState == style
                        Surface(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    cursorStyleState = style
                                    saveTerminalPreferences(fontSizeState, style, bufferSizeState, themeState)
                                },
                            shape = RoundedCornerShape(8.dp),
                            color = if (isSel) AppColors.primary else MaterialTheme.colorScheme.surface,
                            border = BorderStroke(1.dp, if (isSel) AppColors.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f))
                        ) {
                            Box(modifier = Modifier.padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
                                Text(
                                    text = label,
                                    fontSize = 11.5.sp,
                                    fontWeight = if (isSel) FontWeight.Bold else FontWeight.Medium,
                                    color = if (isSel) Color.White else MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }
                }

                // Buffer Size
                Text(stringResource(R.string.settings_dialog_scrollback_buffer), fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val buffers = listOf(
                        1000 to "1k",
                        5000 to "5k",
                        10000 to "10k",
                        20000 to "20k",
                        50000 to "50k",
                        100000 to "Unlimited"
                    )
                    buffers.forEach { (buf, label) ->
                        val isSel = bufferSizeState == buf || (buf == 100000 && bufferSizeState >= 100000)
                        Surface(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    bufferSizeState = buf
                                    saveTerminalPreferences(fontSizeState, cursorStyleState, buf, themeState)
                                },
                            shape = RoundedCornerShape(8.dp),
                            color = if (isSel) AppColors.primary else MaterialTheme.colorScheme.surface,
                            border = BorderStroke(1.dp, if (isSel) AppColors.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f))
                        ) {
                            Box(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
                                Text(
                                    text = label,
                                    fontSize = 11.5.sp,
                                    fontWeight = if (isSel) FontWeight.Bold else FontWeight.Medium,
                                    color = if (isSel) Color.White else MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
