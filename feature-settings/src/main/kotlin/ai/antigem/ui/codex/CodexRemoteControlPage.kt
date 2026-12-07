package ai.antigem.ui.codex

import ai.antigem.data.agent.codex.CodexChatBackend
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.*
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsDesign
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** This manages the currently selected Codex host, not an independent cloud relay. */
@Composable
internal fun CodexRemoteControlPage(backend: CodexChatBackend) {
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf<CodexChatBackend.NativeRemoteStatus?>(null) }
    var devices by remember { mutableStateOf<List<CodexChatBackend.NativeRemoteClient>?>(null) }
    var pairing by remember { mutableStateOf<CodexChatBackend.NativeRemotePairing?>(null) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var noticeTone by remember { mutableStateOf(DsStatusTone.DANGER) }
    var enableConfirmation by remember { mutableStateOf<Boolean?>(null) }
    var revokeConfirmation by remember { mutableStateOf<CodexChatBackend.NativeRemoteClient?>(null) }
    var now by remember { mutableStateOf(System.currentTimeMillis() / 1000) }

    suspend fun refresh() {
        backend.nativeRemoteStatus().onSuccess { next ->
            if (status?.environmentId != next.environmentId || next.status != "connected") {
                pairing = null
                devices = null
            }
            status = next
            val id = next.environmentId
            if (next.status == "connected" && !id.isNullOrBlank()) {
                backend.nativeRemoteClients(id).onSuccess { devices = it }.onFailure {
                    devices = null
                    notice = it.message ?: "无法读取设备列表"
                }
            }
        }.onFailure {
            status = null
            pairing = null
            devices = null
            notice = it.message ?: "当前版本或服务不支持官方远程控制"
        }
    }
    fun operation(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try { notice = null; noticeTone = DsStatusTone.DANGER; block() } finally { busy = false }
        }
    }
    LaunchedEffect(backend) { operation { refresh() } }
    LaunchedEffect(pairing) {
        val active = pairing ?: return@LaunchedEffect
        while (pairing === active) {
            now = System.currentTimeMillis() / 1000
            if (now >= active.expiresAt) { pairing = null; break }
            delay(1_000)
        }
    }
    LaunchedEffect(status?.status) {
        if (status?.status != "connecting") return@LaunchedEffect
        repeat(15) {
            delay(2_000)
            if (!busy && status?.status == "connecting") operation { refresh() }
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)) {
        SettingsContentCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("官方远程控制", style = AntiGemDesign.typography.rowTitle, modifier = Modifier.weight(1f))
                DsIconButton(icon = DsRoundedIcons.Refresh, label = "刷新", enabled = !busy, loading = busy,
                    onClick = { operation { refresh() } })
            }
            Text("允许通过 OpenAI 官方服务访问当前连接的 Codex 主机。与 Paseo 和云端任务相互独立。",
                style = AntiGemDesign.typography.rowSubtitle)
            status?.let {
                Text(when (it.status) {
                    "disabled" -> "已关闭"
                    "connecting" -> "连接中"
                    "connected" -> "已连接"
                    "errored" -> "连接错误"
                    else -> it.status
                }, style = AntiGemDesign.typography.rowTitle)
                if (it.serverName.isNotBlank()) Text(it.serverName, style = AntiGemDesign.typography.rowSubtitle)
                if (it.status in setOf("disabled", "connecting", "connected", "errored")) {
                    val enable = it.status == "disabled"
                    DsButton(text = if (enable) "启用" else "关闭远程控制", kind = DsButtonKind.SECONDARY,
                        enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = { enableConfirmation = enable })
                }
            }
            notice?.let { DsHintBanner(text = it, tone = noticeTone) }
        }
        if (status?.status == "connected" && !status?.environmentId.isNullOrBlank()) {
            SettingsContentCard {
                Text("配对新设备", style = AntiGemDesign.typography.rowTitle)
                Text("仅在受信任设备上输入配对码。配对码不会保存到应用配置。",
                    style = AntiGemDesign.typography.rowSubtitle)
                pairing?.let { active ->
                    if (active.expiresAt > now) {
                        SelectionContainer { Text(active.manualCode, style = MaterialTheme.typography.titleLarge) }
                        Text("剩余 ${(active.expiresAt - now).coerceAtLeast(0)} 秒", style = AntiGemDesign.typography.rowSubtitle)
                        DsButton(text = "检查配对结果", kind = DsButtonKind.SECONDARY, modifier = Modifier.fillMaxWidth(), enabled = !busy,
                            onClick = { operation {
                                backend.nativeRemotePairingClaimed(active).onSuccess { claimed ->
                                    if (claimed) {
                                        pairing = null
                                        refresh()
                                        if (notice == null) {
                                            noticeTone = DsStatusTone.SUCCESS
                                            notice = "配对成功"
                                        }
                                    } else {
                                        noticeTone = DsStatusTone.NEUTRAL
                                        notice = "尚未完成配对"
                                    }
                                }.onFailure { notice = "无法检查配对结果，请刷新后重试。" }
                            } })
                    }
                }
                DsButton(text = "生成短时配对码", kind = DsButtonKind.PRIMARY, enabled = !busy && pairing == null,
                    modifier = Modifier.fillMaxWidth(), onClick = { operation {
                        backend.nativeRemotePairing().onSuccess {
                            now = System.currentTimeMillis() / 1000
                            pairing = it
                        }.onFailure { notice = "无法生成配对码，请确认登录和连接状态。" }
                    } })
            }
            SettingsContentCard {
                Text("授权设备", style = AntiGemDesign.typography.rowTitle)
                if (busy && devices == null) DsLoadingRow(label = "正在读取设备…")
                if (!busy && devices?.isEmpty() == true) DsEmptyState(icon = DsRoundedIcons.Device, title = "暂无授权设备", kind = DsEmptyStateKind.INLINE)
                if (!busy && devices == null) DsHintBanner(text = "设备列表未加载")
                devices.orEmpty().forEach { device ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(device.name, style = AntiGemDesign.typography.rowTitle)
                            Text(listOfNotNull(device.device, device.platform).joinToString(" · "),
                                style = AntiGemDesign.typography.rowSubtitle)
                        }
                        DsButton(text = "撤销", kind = DsButtonKind.SECONDARY, enabled = !busy,
                            onClick = { revokeConfirmation = device })
                    }
                }
            }
        }
    }
    enableConfirmation?.let { enable ->
        DsConfirmDialog(title = if (enable) "启用官方远程控制" else "关闭官方远程控制",
            message = if (enable) "开启后可以通过官方服务配对并授权其他设备访问当前 Codex 主机。"
                else "关闭当前主机的远程控制连接，不会删除聊天记录。",
            confirmLabel = if (enable) "启用" else "关闭", dismissLabel = "取消",
            confirmEnabled = !busy, onDismiss = { enableConfirmation = null }, onConfirm = {
                enableConfirmation = null
                operation {
                    pairing = null
                    devices = null
                    backend.setNativeRemoteEnabled(enable).onSuccess { status = it; refresh() }
                        .onFailure { notice = it.message ?: "操作失败，请刷新确认状态" }
                }
            })
    }
    revokeConfirmation?.let { device ->
        val id = status?.environmentId
        DsConfirmDialog(title = "撤销设备授权", message = device.name,
            confirmLabel = "撤销", dismissLabel = "取消", destructive = true,
            confirmEnabled = !busy && !id.isNullOrBlank(), onDismiss = { revokeConfirmation = null },
            onConfirm = {
                revokeConfirmation = null
                if (id != null) operation {
                    backend.revokeNativeRemoteClient(id, device.id).onSuccess { refresh() }
                        .onFailure { notice = it.message ?: "撤销失败，请刷新确认状态" }
                }
            })
    }
}
