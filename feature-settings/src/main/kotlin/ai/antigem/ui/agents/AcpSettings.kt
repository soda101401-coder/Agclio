package ai.antigem.ui.agents

import android.app.Application
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.OpenInNew
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.agent.acp.AcpChatBackend
import ai.antigem.data.agent.acp.AcpPreferences
import ai.antigem.data.agent.acp.AcpProvider
import ai.antigem.data.local.LocalEnvironmentManager
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.components.BrandLogoTone
import ai.antigem.ui.components.label
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsPrimaryPillButton
import ai.antigem.ui.designsystem.dsHighContrastFill
import ai.antigem.ui.designsystem.dsOnHighContrastFill
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

private data class BuiltInAcpDownloadInfo(
    val binary: String,
    val url: String,
    val label: String,
)

private fun builtInAcpDownloadInfo(agent: AgentKind): BuiltInAcpDownloadInfo? = when (agent) {
    AgentKind.CODEX -> BuiltInAcpDownloadInfo(
        binary = "codex-acp",
        url = "https://github.com/zed-industries/codex-acp",
        label = "下载 codex-acp",
    )
    AgentKind.OPENCODE -> BuiltInAcpDownloadInfo(
        binary = "opencode",
        url = "https://opencode.ai/docs/cli/",
        label = "安装 OpenCode CLI",
    )
    AgentKind.AGY -> BuiltInAcpDownloadInfo(
        binary = "agy",
        url = "https://antigravity.google",
        label = "获取 Antigravity CLI",
    )
    else -> null
}

@Composable
internal fun AcpSettings(enabled: Set<AgentKind>) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val preferences = remember(context) { AcpPreferences.get(context) }
    val backend = remember(context) { AcpChatBackend.get(context.applicationContext as Application) }
    val providers by preferences.providers.collectAsState()
    val sessions by backend.sessions.collectAsState()
    val scope = rememberCoroutineScope()
    var editing by remember { mutableStateOf<AcpProvider?>(null) }
    var deleting by remember { mutableStateOf<AcpProvider?>(null) }
    var discovered by remember { mutableStateOf<List<AcpProvider>>(emptyList()) }
    var status by remember { mutableStateOf<String?>(null) }
    var checking by remember { mutableStateOf(false) }

    fun check(action: suspend () -> String) {
        checking = true
        status = null
        scope.launch {
            try {
                status = action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                status = failure.message ?: "ACP 检测失败"
            } finally {
                checking = false
            }
        }
    }

    val enabledList = AgentKind.entries.filter { it in enabled }
    if (enabledList.isEmpty() && providers.isEmpty()) return

    Spacer(Modifier.height(16.dp))
    DsGroupedCard {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "传输模式（ACP）",
                        style = AntiGemDesign.typography.rowTitle,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "选择新会话使用原生通道或 ACP 协议执行",
                        style = AntiGemDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.width(8.dp))
                DsPrimaryPillButton(
                    text = "添加 ACP",
                    onClick = { editing = AcpProvider(AcpPreferences.newId(), "", emptyList()) },
                )
            }

            if (enabledList.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                DsHairlineDivider()

                val homeDir = remember(context) { LocalEnvironmentManager.getHomeDir(context) }
                enabledList.forEachIndexed { index, agent ->
                    val builtIn = AcpPreferences.builtIn(agent)
                    val builtInInstalled = remember(builtIn) {
                        val bin = builtIn?.command?.firstOrNull() ?: return@remember false
                        runCatching {
                            LocalEnvironmentManager.resolveStdioExecutable(context, bin, homeDir, emptyMap())
                        }.isSuccess
                    }
                    var selected by remember(preferences, agent) { mutableStateOf(preferences.selection(agent)) }
                    val options = buildList {
                        add("" to "原生")
                        if (builtIn != null) add("acp" to "ACP")
                        providers.firstOrNull { it.id == "custom" && it.enabled }?.let { add(it.id to it.name) }
                    }

                    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            AgentBrandLogo(
                                agent = agent,
                                size = 20.dp,
                                tone = BrandLogoTone.BrandColor,
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(
                                text = agent.label(),
                                style = AntiGemDesign.typography.rowTitle,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(Modifier.width(8.dp))
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(AntiGemDesign.radii.pill))
                                    .background(dsSoftSelectedFill())
                                    .horizontalScroll(rememberScrollState())
                                    .padding(3.dp),
                                horizontalArrangement = Arrangement.spacedBy(2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                options.forEach { (id, label) ->
                                    val isSelected = selected == id || (id.isEmpty() && options.none { it.first == selected })
                                    Text(
                                        text = label,
                                        fontSize = 12.sp,
                                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                        color = if (isSelected) dsOnHighContrastFill()
                                        else MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(AntiGemDesign.radii.pill))
                                            .background(if (isSelected) dsHighContrastFill() else Color.Transparent)
                                            .clickable {
                                                preferences.select(agent, id)
                                                selected = id
                                            }
                                            .padding(horizontal = 11.dp, vertical = 5.dp),
                                    )
                                }
                            }
                        }

                        if (selected == "acp" && builtIn != null && !builtInInstalled) {
                            val guide = builtInAcpDownloadInfo(agent)
                            if (guide != null) {
                                Spacer(Modifier.height(8.dp))
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(AppColors.warning.copy(alpha = 0.1f))
                                        .clickable { runCatching { uriHandler.openUri(guide.url) } }
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.WarningAmber,
                                        contentDescription = null,
                                        tint = AppColors.warning,
                                        modifier = Modifier.size(15.dp),
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        text = "未找到 ${guide.binary} 服务，需单独安装",
                                        fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.weight(1f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        text = guide.label,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                    Spacer(Modifier.width(2.dp))
                                    Icon(
                                        imageVector = Icons.Outlined.OpenInNew,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(12.dp),
                                    )
                                }
                            }
                        }
                    }

                    if (index < enabledList.lastIndex) {
                        DsHairlineDivider()
                    }
                }
            }

            if (providers.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                DsHairlineDivider()
                Spacer(Modifier.height(10.dp))
                Text(
                    text = "已注册 ACP Provider",
                    style = AntiGemDesign.typography.sectionTitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(4.dp))
                providers.forEach { provider ->
                    val running = sessions.values.count {
                        it.transcript.provider.id == provider.id && (it.busy || it.connected)
                    }
                    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                        Text(
                            text = if (running == 0) provider.name else "${provider.name} · $running 个运行会话",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            TextButton(onClick = { editing = provider }) { Text("编辑", fontSize = 12.5.sp) }
                            TextButton(onClick = { preferences.save(provider.copy(enabled = !provider.enabled)) }) {
                                Text(if (provider.enabled) "停用" else "启用", fontSize = 12.5.sp)
                            }
                            TextButton(enabled = !checking, onClick = {
                                check {
                                    val result = backend.probe(provider)
                                    val auth = result.authState ?: if (result.offersLogin) "提供登录方式，当前账号未知" else "未报告登录状态"
                                    listOfNotNull(provider.name, result.version, "ACP v${result.protocol}", auth).joinToString(" · ")
                                }
                            }) { Text("验证连接", fontSize = 12.5.sp) }
                            if (running > 0) {
                                TextButton(onClick = { backend.disconnectProvider(provider.id) }) { Text("断开会话", fontSize = 12.5.sp) }
                            }
                            TextButton(onClick = { deleting = provider }) { Text("移除", fontSize = 12.5.sp, color = AppColors.danger) }
                        }
                    }
                }
            }

            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    onClick = {
                        if (!checking) {
                            check {
                                val result = backend.discover()
                                discovered = result.providers
                                val source = if (result.registryAvailable) "" else "（官方目录暂不可用）"
                                "找到 ${discovered.size} 个本地启动项$source"
                            }
                        }
                    },
                    shape = RoundedCornerShape(AntiGemDesign.radii.pill),
                    color = dsSoftSelectedFill(),
                ) {
                    Text(
                        text = if (checking) "检测中…" else "发现已安装 Agent",
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    )
                }
                Surface(
                    onClick = { runCatching { uriHandler.openUri("https://agentclientprotocol.com") } },
                    shape = RoundedCornerShape(AntiGemDesign.radii.pill),
                    color = Color.Transparent,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "ACP 官方目录",
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(Modifier.width(3.dp))
                        Icon(
                            imageVector = Icons.Outlined.OpenInNew,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(13.dp),
                        )
                    }
                }
            }

            status?.let { msg ->
                Spacer(Modifier.height(8.dp))
                Text(
                    text = msg,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            discovered.filterNot { found -> providers.any { it.command == found.command } }.forEach { candidate ->
                TextButton(onClick = { editing = candidate.copy(id = AcpPreferences.newId()) }) {
                    Text("添加 ${candidate.name} · ${candidate.command.first()}", fontSize = 12.5.sp)
                }
            }
        }
    }

    deleting?.let { provider ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            tonalElevation = 0.dp,
            shape = RoundedCornerShape(AntiGemDesign.radii.popover),
            title = { Text("移除 ${provider.name}？") },
            text = { Text("历史会话保留注册时的 Provider 配置。") },
            confirmButton = {
                TextButton(onClick = { preferences.remove(provider.id); deleting = null }) { Text("移除", color = AppColors.danger) }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("取消") } },
        )
    }

    editing?.let { custom ->
        var name by remember { mutableStateOf(custom.name) }
        var executable by remember { mutableStateOf(custom.command.firstOrNull().orEmpty()) }
        var arguments by remember { mutableStateOf(custom.command.drop(1).joinToString("\n")) }
        var directory by remember { mutableStateOf(custom.directory) }
        var environment by remember { mutableStateOf(custom.environment.entries.joinToString("\n") { "${it.key}=${it.value}" }) }
        var mcp by remember { mutableStateOf(custom.mcpServers.takeIf { it.isNotEmpty() }?.toString().orEmpty()) }
        val servers = if (mcp.isBlank()) JsonArray(emptyList()) else runCatching { Json.parseToJsonElement(mcp) as? JsonArray }.getOrNull()
        val lines = environment.lineSequence().filter(String::isNotBlank).toList()
        val valid = servers != null && servers.all { it is JsonObject } && name.isNotBlank() && executable.isNotBlank() &&
            (directory.isBlank() || directory.startsWith("/")) &&
            lines.all { it.substringBefore('=').matches(Regex("[A-Za-z_][A-Za-z0-9_]*")) && '=' in it }
        AlertDialog(
            onDismissRequest = { editing = null },
            tonalElevation = 0.dp,
            shape = RoundedCornerShape(AntiGemDesign.radii.popover),
            title = { Text("自定义 ACP Provider", fontSize = 17.sp, fontWeight = FontWeight.SemiBold) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp), label = { Text("名称") }, singleLine = true)
                    OutlinedTextField(executable, { executable = it }, Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp), label = { Text("可执行程序") }, singleLine = true)
                    OutlinedTextField(arguments, { arguments = it }, Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp), label = { Text("启动参数，每行一个") })
                    OutlinedTextField(directory, { directory = it }, Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp), label = { Text("工作目录（可选）") }, singleLine = true)
                    OutlinedTextField(environment, { environment = it }, Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp), label = { Text("环境变量，每行 NAME=value") })
                    OutlinedTextField(mcp, { mcp = it }, Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp), label = { Text("MCP servers（ACP JSON 数组，可选）") })
                }
            },
            confirmButton = {
                DsPrimaryPillButton(
                    text = "保存",
                    enabled = valid,
                    onClick = {
                        val command = listOf(executable.trim()) + arguments.lines().filter(String::isNotBlank)
                        val overrides = lines.associate { it.substringBefore('=') to it.substringAfter('=') }
                        preferences.save(
                            custom.copy(
                                name = name.trim(),
                                command = command,
                                directory = directory.trim(),
                                environment = overrides,
                                usesAgyAccount = custom.usesAgyAccount && command == custom.command && overrides == custom.environment,
                                mcpServers = servers ?: JsonArray(emptyList()),
                            )
                        )
                        editing = null
                    }
                )
            },
            dismissButton = { TextButton(onClick = { editing = null }) { Text("取消") } },
        )
    }
}
