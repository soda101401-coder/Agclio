package ai.antigem.ui.dsh

import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsPageBody
import ai.antigem.ui.settings.SettingsSection
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp

@Composable
internal fun DshMcpPage(backend: DshChatBackend) {
    DshMcpPageContent(backend)
}

@Composable
internal fun DshPluginsPage(backend: DshChatBackend) {
    DshPluginsPageContent(backend)
}

@Composable
internal fun DshSkillsPage(backend: DshChatBackend) {
    val connected by backend.connected.collectAsState()
    val runtimeSkills by backend.runtimeSkills.collectAsState()

    LaunchedEffect(connected) {
        if (connected) backend.refreshSlashCommands()
    }

    SettingsPageBody {
        if (connected) {
            SettingsSection(
                title = "DSH 原生技能",
                footer = "由所连接的 DSH 引擎提供。"
            ) {
                SettingsContentCard {
                    if (runtimeSkills.isEmpty()) {
                        DsEmptyState(
                            icon = DsRoundedIcons.Skills,
                            title = "暂无可显示的技能",
                            kind = DsEmptyStateKind.INLINE
                        )
                    } else {
                        runtimeSkills.forEachIndexed { idx, skill ->
                            if (idx > 0) DsHairlineDivider()
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Text(
                                    "/${skill.name}",
                                    style = AgclioDesign.typography.rowTitle.copy(fontFamily = FontFamily.Monospace)
                                )
                                val desc = skill.description.ifBlank { skill.whenToUse.orEmpty() }
                                if (desc.isNotBlank()) {
                                    Text(
                                        desc,
                                        style = AgclioDesign.typography.rowSubtitle,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            }
        } else {
            SettingsContentCard {
                DsEmptyState(
                    icon = DsRoundedIcons.Skills,
                    title = "连接 DSH 引擎后可查看原生技能",
                    kind = DsEmptyStateKind.INLINE
                )
            }
        }
    }
}

@Composable
internal fun DshNotConnectedCard(
    backend: DshChatBackend,
    subtitle: String = "插件管理、插件市场和实时 MCP 管理器需要连接到本地或远程 DSH 引擎后才能使用。",
    fullWidthButton: Boolean = false
) {
    val runtimeStatus by backend.runtimeStatus.collectAsState()
    val isStarting = runtimeStatus.phase == ai.antigem.data.local.DshLocalRuntime.Phase.STARTING
    val isInstalling = runtimeStatus.phase == ai.antigem.data.local.DshLocalRuntime.Phase.INSTALLING
    val isBusy = isStarting || isInstalling
    SettingsContentCard {
        Text(
            text = when {
                isInstalling -> "正在安装本地 DSH 引擎"
                isStarting -> "正在启动本地 DSH 引擎"
                else -> "DSH 引擎尚未连接"
            },
            style = AgclioDesign.typography.rowTitle
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = when {
                isInstalling -> "正在本地运行环境中安装 @deepseek-ai/dsh，完成后将自动连接。"
                isStarting -> "本地 DSH 引擎正在后台预热加载，就绪后会自动连接并刷新此页面。"
                !runtimeStatus.error.isNullOrBlank() -> "$subtitle\n最近错误：${runtimeStatus.error}"
                else -> subtitle
            },
            style = AgclioDesign.typography.rowSubtitle,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(10.dp))
        DsButton(
            text = when {
                isInstalling -> "正在安装…"
                isStarting -> "正在启动…"
                else -> "连接本地 DSH 引擎"
            },
            leadingIcon = if (isBusy) null else DsRoundedIcons.Play,
            loading = isBusy,
            enabled = !isBusy,
            onClick = { backend.start(autoInstallIfMissing = false) },
            modifier = if (fullWidthButton) Modifier.fillMaxWidth() else Modifier
        )
    }
}
