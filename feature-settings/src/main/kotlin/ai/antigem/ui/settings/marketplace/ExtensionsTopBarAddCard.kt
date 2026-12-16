package ai.antigem.ui.settings.marketplace

import ai.antigem.core.resources.R
import ai.antigem.data.agent.claude.ClaudeConfigManager
import ai.antigem.data.agent.claude.ClaudePluginAction
import ai.antigem.data.agent.codex.CodexChatBackend
import ai.antigem.data.agent.extensions.SharedMcpDefinition
import ai.antigem.data.agent.extensions.SharedMcpManager
import ai.antigem.data.agent.extensions.marketplace.McpPlazaCatalog
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.DsTopBarCapsuleSurface
import ai.antigem.ui.designsystem.dsFloatingControlBorder
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsHighContrastFill
import ai.antigem.ui.designsystem.dsMaterialCardColor
import ai.antigem.ui.designsystem.dsOnHighContrastFill
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import ai.antigem.ui.designsystem.dsCollapsibleGap

/**
 * 扩展页顶栏右上角 40dp 玻璃胶囊「+」按钮：点击后旋转 45° 并切换高对比态，触发展开顶部外部添加大卡片。
 */
@Composable
internal fun ExtensionsTopBarAddButton(
    open: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier
) {
    val rotation by animateFloatAsState(
        targetValue = if (open) 45f else 0f,
        animationSpec = spring(
            dampingRatio = 0.68f,
            stiffness = Spring.StiffnessMediumLow
        ),
        label = "extensions_top_add_rotation"
    )
    val fill by animateColorAsState(
        targetValue = if (open) dsHighContrastFill() else dsMaterialCardColor(dsGroupedCardColor()),
        animationSpec = tween(200),
        label = "extensions_top_add_fill"
    )
    val tint by animateColorAsState(
        targetValue = if (open) dsOnHighContrastFill() else MaterialTheme.colorScheme.onSurface,
        animationSpec = tween(200),
        label = "extensions_top_add_tint"
    )
    val border = if (open) BorderStroke(0.dp, Color.Transparent) else dsFloatingControlBorder()

    DsTopBarCapsuleSurface(
        color = fill,
        border = border,
        backdropBase = if (open) null else dsGroupedCardColor(),
        modifier = modifier.size(40.dp)
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(CircleShape)
                .clickable(role = Role.Button, onClick = onToggle),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = DsRoundedIcons.Add,
                contentDescription = stringResource(R.string.ext_plaza_add_external_title),
                tint = tint,
                modifier = Modifier
                    .size(20.dp)
                    .graphicsLayer { rotationZ = rotation }
            )
        }
    }
}

/**
 * 顶部弹簧展开大卡片：支持手动导入外部远程 MCP、GitHub Skill 仓库或插件市场源。
 */
@Composable
internal fun ExternalExtensionAddCard(
    visible: Boolean,
    skillsTarget: ai.antigem.data.skills.AgentSkillsClient.Target,
    mcpManager: SharedMcpManager,
    claude: ClaudeConfigManager?,
    codex: CodexChatBackend?,
    enabledAgents: Set<AgentKind>,
    onDismiss: () -> Unit,
    onMcpAdded: () -> Unit,
    onInspectSkillRepo: (title: String, repo: String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var selectedAgent by remember(visible, enabledAgents) { mutableStateOf<AgentKind?>(null) }
    var addType by remember { mutableIntStateOf(0) } // 0=MCP, 1=Skill, 2=Plugin Source
    var nameInput by remember { mutableStateOf("") }
    var targetInput by remember { mutableStateOf("") }
    var keyInput by remember { mutableStateOf("") }
    var submitting by remember { mutableStateOf(false) }

    val enterSpec = expandVertically(
        animationSpec = spring(dampingRatio = 0.80f, stiffness = Spring.StiffnessMediumLow),
        expandFrom = Alignment.Top
    ) + fadeIn(tween(220)) + scaleIn(
        initialScale = 0.96f,
        transformOrigin = TransformOrigin(1f, 0f),
        animationSpec = spring(dampingRatio = 0.80f, stiffness = Spring.StiffnessMediumLow)
    )
    val exitSpec = shrinkVertically(
        animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMedium),
        shrinkTowards = Alignment.Top
    ) + fadeOut(tween(160)) + scaleOut(
        targetScale = 0.96f,
        transformOrigin = TransformOrigin(1f, 0f),
        animationSpec = tween(180)
    )

    AnimatedVisibility(
        visible = visible,
        modifier = Modifier.dsCollapsibleGap(),
        enter = enterSpec,
        exit = exitSpec,
        label = "external_extension_add_card"
    ) {
        DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(AgclioDesign.spacing.lg),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = stringResource(R.string.ext_plaza_add_external_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    DsStatusPill(
                        label = stringResource(R.string.ext_plaza_tab_title),
                        tone = DsStatusTone.NEUTRAL
                    )
                }

                Text(
                    text = stringResource(R.string.ext_plaza_add_external_desc),
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                DsSlidingSelector(
                    options = listOf(
                        DsSegmentOption(0, stringResource(R.string.ext_plaza_add_type_mcp)),
                        DsSegmentOption(1, stringResource(R.string.ext_plaza_add_type_skill)),
                        DsSegmentOption(2, stringResource(R.string.ext_plaza_add_type_plugin))
                    ),
                    selected = addType,
                    onSelect = {
                        addType = it
                        targetInput = ""
                        nameInput = ""
                        keyInput = ""
                    },
                    equalWidth = true,
                    style = DsSlidingSelectorStyle.Surface,
                    enabled = !submitting
                )

                when (addType) {
                    0 -> {
                        DsTextField(
                            value = nameInput,
                            onValueChange = { nameInput = it },
                            label = "名称",
                            placeholder = "my-remote-mcp",
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !submitting
                        )
                        DsTextField(
                            value = targetInput,
                            onValueChange = { targetInput = it },
                            label = "远程 MCP 地址（Streamable HTTP / SSE）",
                            placeholder = "https://example.com/mcp",
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !submitting
                        )
                        DsTextField(
                            value = keyInput,
                            onValueChange = { keyInput = it },
                            label = stringResource(R.string.ext_plaza_api_key_label),
                            placeholder = stringResource(R.string.ext_plaza_api_key_optional_hint),
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !submitting
                        )
                    }
                    1 -> {
                        DsTextField(
                            value = targetInput,
                            onValueChange = { targetInput = it },
                            label = "GitHub 仓库（owner/repo）",
                            placeholder = "vercel-labs/agent-skills",
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !submitting
                        )
                        DsTextField(
                            value = nameInput,
                            onValueChange = { nameInput = it },
                            label = "显示名称（可选）",
                            placeholder = "留空则自动使用仓库名",
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !submitting
                        )
                    }
                    else -> {
                        Row(horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                            enabledAgents.filter {
                                (it == AgentKind.CLAUDE && claude != null) || (it == AgentKind.CODEX && codex != null)
                            }.forEach { agent ->
                                ai.antigem.ui.designsystem.DsPresetChip(plazaAgentLabel(agent), selectedAgent == agent, {
                                    if (!submitting) selectedAgent = agent
                                })
                            }
                        }
                        DsTextField(
                            value = targetInput,
                            onValueChange = { targetInput = it },
                            label = "插件市场仓库（GitHub owner/repo）",
                            placeholder = "wshobson/agents",
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !submitting
                        )
                    }
                }

                val targetTrimmed = targetInput.trim()
                val canSubmit = !submitting && when (addType) {
                    0 -> targetTrimmed.startsWith("https://") || targetTrimmed.startsWith("http://")
                    2 -> targetTrimmed.isNotEmpty() && selectedAgent != null
                    else -> targetTrimmed.isNotEmpty()
                }

                DsActionPair(
                    secondaryLabel = stringResource(R.string.ext_plaza_cancel),
                    primaryLabel = stringResource(R.string.ext_plaza_add_to_library),
                    onSecondary = onDismiss,
                    secondaryEnabled = !submitting,
                    primaryEnabled = canSubmit,
                    primaryLoading = submitting,
                    onPrimary = submit@{
                        if (!canSubmit) return@submit
                        when (addType) {
                            0 -> {
                                submitting = true
                                scope.launch {
                                    try {
                                        val slug = McpPlazaCatalog.sanitizeSlug(
                                            nameInput.trim().ifBlank {
                                                targetTrimmed.removePrefix("https://").removePrefix("http://")
                                                    .substringBefore('/').ifBlank { "custom-mcp" }
                                            }
                                        )
                                        val token = keyInput.trim()
                                        val headers = if (token.isNotEmpty()) {
                                            mapOf("Authorization" to if (token.startsWith("Bearer ", ignoreCase = true)) token else "Bearer $token")
                                        } else emptyMap()
                                        val def = SharedMcpDefinition(
                                            name = slug,
                                            url = targetTrimmed,
                                            headers = headers
                                        )
                                        mcpManager.add(def)
                                        plazaToast(context.getString(R.string.ext_plaza_mcp_added_toast, slug), ok = true)
                                        nameInput = ""
                                        targetInput = ""
                                        keyInput = ""
                                        onDismiss()
                                        onMcpAdded()
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (e: Exception) {
                                        plazaToast(context.getString(R.string.ext_plaza_action_failed), ok = false)
                                    } finally {
                                        submitting = false
                                    }
                                }
                            }
                            1 -> {
                                val display = nameInput.trim().ifBlank { targetTrimmed }
                                onDismiss()
                                onInspectSkillRepo(display, targetTrimmed)
                            }
                            else -> {
                                submitting = true
                                scope.launch {
                                    try {
                                        addPlazaSource(context, skillsTarget, checkNotNull(selectedAgent),
                                            targetTrimmed, claude, codex)
                                        plazaToast(
                                            context.getString(R.string.ext_plaza_plugins_source_added_toast, targetTrimmed),
                                            ok = true
                                        )
                                        targetInput = ""
                                        onDismiss()
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (e: Exception) {
                                        plazaToast(context.getString(R.string.ext_plaza_action_failed), ok = false)
                                    } finally {
                                        submitting = false
                                    }
                                }
                            }
                        }
                    }
                )
            }
        }
    }
}

internal fun plazaToast(message: String, ok: Boolean = true) {
    AppToastHelper.showToast(message, if (ok) ChatToastType.SUCCESS else ChatToastType.ERROR)
}

internal fun plazaAgentLabel(agent: AgentKind): String = when (agent) {
    AgentKind.AGY -> "Antigravity"
    AgentKind.CLAUDE -> "Claude Code"
    AgentKind.CODEX -> "Codex"
    AgentKind.OPENCODE -> "OpenCode"
    AgentKind.DSH -> "DeepSeek DSH"
}

internal fun openExternalUrl(context: Context, url: String) {
    val trimmed = url.trim()
    val uri = Uri.parse(trimmed)
    if (uri.scheme !in setOf("https", "http") || uri.host.isNullOrBlank() || uri.userInfo != null) {
        plazaToast(context.getString(R.string.ext_plaza_action_failed), ok = false)
        return
    }
    runCatching {
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }.onFailure {
        plazaToast(context.getString(R.string.ext_plaza_action_failed), ok = false)
    }
}

internal fun formatCompactCount(count: Long): String = when {
    count >= 1_000_000L -> String.format("%.1fM", count / 1_000_000.0)
    count >= 1_000L -> String.format("%.1fk", count / 1_000.0)
    else -> count.toString()
}
