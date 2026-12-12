@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.ui.components.ChatTelemetryContent
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsNestedPopupContent
import ai.antigem.ui.designsystem.DsPopupBackHeader
import ai.antigem.ui.designsystem.DsRollingText
import ai.antigem.ui.designsystem.DsRoundedIcons
import android.content.Context
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ChatTopBarFloatingTitle(
    context: Context,
    viewModel: ChatViewModel,
    currentConv: Conversation?,
    isPaseoChat: Boolean,
    paseoDraft: Boolean,
    displayedProjectName: String,
    orderedAgents: List<ai.antigem.domain.model.AgentKind>,
    activeAgent: ai.antigem.domain.model.AgentKind,
    activeAgentLabel: String,
    enabledCustomAcp: List<ai.antigem.data.agent.acp.AcpProvider>,
    activeCustomAcp: ai.antigem.data.agent.acp.AcpProvider?,
    recentWorkspaces: List<Pair<String, String>>,
    currentWorkspacePath: String,
    agentEntries: List<ai.antigem.ui.agents.AgentStatusEntry>,
    showAgentDropdown: Boolean,
    onShowAgentDropdownChange: (Boolean) -> Unit,
    showWorkspaceDropdown: Boolean,
    onShowWorkspaceDropdownChange: (Boolean) -> Unit,
    showStatusDot: Boolean,
    statusMenuOpen: Boolean,
    onStatusMenuOpenChange: (Boolean) -> Unit,
    longPressOpensModel: Boolean,
    onPickAgent: (ai.antigem.domain.model.AgentKind) -> Unit,
    onPickCustomAcp: (ai.antigem.data.agent.acp.AcpProvider) -> Unit,
    onOpenAcpSettings: (() -> Unit)?,
    onOpenProjectPicker: () -> Unit,
    onOpenPaseoWorkspaceDialog: () -> Unit,
    onOpenChatTelemetry: () -> Unit,
    onDismissSessionStats: () -> Unit,
    onOpenModelPicker: () -> Unit,
    onOpenLocalServerOutput: () -> Unit,
    contextHudState: TopBarContextHudState? = null,
    onPullDownContextHudStart: () -> Unit = {},
) {
    // 方案一：单行悬浮导航（居中 CLI 名称下拉 + 工作区下拉）
    Box(
        modifier = Modifier.topBarPullDownContextHud(
            enabled = !showAgentDropdown && !showWorkspaceDropdown && contextHudState != null,
            hudState = contextHudState,
            onDragStarted = onPullDownContextHudStart,
        )
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Box {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .combinedClickable(
                            role = Role.Button,
                            onLongClickLabel = stringResource(if (longPressOpensModel) R.string.agclio_capsule_action_model else R.string.agclio_context_long_press),
                            onLongClick = {
                                if (longPressOpensModel) {
                                    onDismissSessionStats()
                                    onOpenModelPicker()
                                } else onOpenChatTelemetry()
                            },
                            onDoubleClick = if (longPressOpensModel) onOpenChatTelemetry else null,
                            onClick = {
                                if (orderedAgents.isNotEmpty()) {
                                    onShowAgentDropdownChange(true)
                                } else if (showStatusDot) {
                                    onStatusMenuOpenChange(true)
                                }
                            }
                        )
                        .padding(horizontal = 8.dp, vertical = 1.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (activeCustomAcp != null) {
                        ai.antigem.ui.components.AcpAgentIcon(
                            registryId = activeCustomAcp.registryId,
                            name = activeCustomAcp.name,
                            iconUrl = activeCustomAcp.iconUrl,
                            containerSize = ai.antigem.ui.components.BrandLogoSizes.Title,
                            iconSize = 15.dp
                        )
                        Spacer(Modifier.width(6.dp))
                    } else if (!isPaseoChat || ai.antigem.data.agent.paseo.paseoAgentKind(currentConv?.paseoProvider) != null) {
                        ai.antigem.ui.components.AgentBrandLogo(
                            agent = activeAgent,
                            size = ai.antigem.ui.components.BrandLogoSizes.Title,
                            tone = ai.antigem.ui.components.BrandLogoTone.BrandColor
                        )
                        Spacer(Modifier.width(6.dp))
                    } else {
                        ai.antigem.ui.components.BrandLogo(
                            spec = ai.antigem.ui.components.BrandMarks.PASEO,
                            size = ai.antigem.ui.components.BrandLogoSizes.Title,
                            tone = ai.antigem.ui.components.BrandLogoTone.BrandColor
                        )
                        Spacer(Modifier.width(6.dp))
                    }
                    DsRollingText(
                        text = activeAgentLabel,
                        style = MaterialTheme.typography.titleMedium.copy(fontSize = 18.sp),
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (orderedAgents.isNotEmpty()) {
                        Spacer(Modifier.width(2.dp))
                        Icon(
                            imageVector = DsRoundedIcons.Down,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(17.dp)
                        )
                    }
                }
                ai.antigem.ui.agents.AgentStatusMenu(
                    entries = agentEntries,
                    expanded = statusMenuOpen,
                    onDismiss = { onStatusMenuOpenChange(false) },
                    onOpenServerLogs = { onOpenLocalServerOutput() },
                    onRestartServer = { ai.antigem.data.local.LocalServerManager.restartServer(context) }
                )
            }
            Box {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .clickable {
                            if (isPaseoChat && !paseoDraft) {
                                onOpenPaseoWorkspaceDialog()
                            } else if (currentConv?.acpProvider != null) {
                                onOpenProjectPicker()
                            } else if (recentWorkspaces.isNotEmpty()) {
                                onShowWorkspaceDropdownChange(true)
                            } else {
                                onOpenProjectPicker()
                            }
                        }
                        .padding(horizontal = 8.dp, vertical = 1.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = DsRoundedIcons.Folder,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    DsRollingText(
                        text = displayedProjectName,
                        style = MaterialTheme.typography.labelLarge.copy(fontSize = 14.sp),
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Icon(
                        imageVector = DsRoundedIcons.Down,
                        contentDescription = stringResource(R.string.chat_screen_choose_project),
                        modifier = Modifier.size(14.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                TopBarWorkspaceDropdownPopover(
                    expanded = showWorkspaceDropdown,
                    workspaces = recentWorkspaces,
                    selectedPath = currentWorkspacePath,
                    onSelectPath = { path ->
                        viewModel.selectChatWorkspace(ProjectItem(name = File(path).name.ifBlank { path }, path = path))
                    },
                    onOpenFullPicker = {
                        if (isPaseoChat && !paseoDraft) onOpenPaseoWorkspaceDialog() else onOpenProjectPicker()
                    },
                    onDismiss = { onShowWorkspaceDropdownChange(false) }
                )
            }
        }
        // Anchor the Agent menu below the whole title area so it does not cover the workspace trigger.
        TopBarAgentDropdownPopover(
            expanded = showAgentDropdown,
            agents = orderedAgents,
            selectedAgent = activeAgent,
            onSelect = onPickAgent,
            customAcpProviders = enabledCustomAcp,
            selectedCustomAcpId = activeCustomAcp?.id,
            onSelectCustomAcp = onPickCustomAcp,
            onOpenAcpSettings = onOpenAcpSettings,
            onDismiss = { onShowAgentDropdownChange(false) }
        )
    }
}

@Composable
internal fun ChatTopBarSessionStatsSheet(
    viewModel: ChatViewModel,
    currentConv: Conversation?,
    messages: List<ChatMessage>,
    isPaseoChat: Boolean,
    contextState: ContextWindowState,
    sessionUsage: SessionUsageSummary,
    reportedUsage: ai.antigem.domain.model.ReportedTokenUsage?,
    focusTelemetryMessage: ChatMessage?,
    onViewRawPayload: ((String) -> Unit)?,
    onOpenNativeReview: (() -> Unit)?,
    onOpenNativeTerminals: (() -> Unit)?,
    onDismissSessionStats: () -> Unit,
) {
    val nativeHeaderActions: (@Composable () -> Unit)? = if (onOpenNativeReview != null || onOpenNativeTerminals != null) {
        {
            ai.antigem.ui.designsystem.DsGroupedCard {
                Column(Modifier.fillMaxWidth()) {
                    onOpenNativeReview?.let { open ->
                        ai.antigem.ui.designsystem.DsSettingsRow(
                            title = "原生会话变更",
                            icon = DsRoundedIcons.Diff,
                            showChevron = true,
                            onClick = {
                                onDismissSessionStats()
                                open()
                            }
                        )
                    }
                    if (onOpenNativeReview != null && onOpenNativeTerminals != null) {
                        ai.antigem.ui.designsystem.DsInsetDivider()
                    }
                    onOpenNativeTerminals?.let { open ->
                        ai.antigem.ui.designsystem.DsSettingsRow(
                            title = "原生终端",
                            icon = DsRoundedIcons.Terminal,
                            showChevron = true,
                            onClick = {
                                onDismissSessionStats()
                                open()
                            }
                        )
                    }
                }
            }
        }
    } else null

    ai.antigem.ui.designsystem.DsBottomSheet(
        onDismiss = onDismissSessionStats,
        skipPartiallyExpanded = true,
        imePadding = false
    ) {
        val scrollState = rememberScrollState()
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(scrollState, enabled = scrollState.maxValue > 0)
        ) {
            ChatTelemetryContent(
                conversation = currentConv,
                messages = messages,
                onDismiss = onDismissSessionStats,
                contextState = contextState,
                sessionUsage = sessionUsage,
                reportedUsage = reportedUsage,
                headerActions = nativeHeaderActions,
                focusMessage = focusTelemetryMessage,
                onViewRawPayload = onViewRawPayload,
                nativeContextActions = when {
                    currentConv?.agent == ai.antigem.domain.model.AgentKind.OPENCODE &&
                        !isPaseoChat && currentConv.acpProvider == null &&
                        !currentConv.readOnly && !currentConv.isCloud && !currentConv.sessionId.isNullOrBlank() -> {
                        { ai.antigem.ui.opencode.OpenCodeNativeContextActions(viewModel.openCodeBackend, currentConv.id) }
                    }
                    // 空对话不提供压缩：此时没有 sessionId，执行命令会先创建一个空会话，
                    // 宿主随即以「会话没有消息」拒绝，留下一个被选中的空会话。
                    currentConv != null && messages.isNotEmpty() &&
                        !currentConv.readOnly && !isPaseoChat &&
                        (currentConv.agent == ai.antigem.domain.model.AgentKind.CODEX ||
                            currentConv.agent == ai.antigem.domain.model.AgentKind.CLAUDE ||
                            currentConv.agent == ai.antigem.domain.model.AgentKind.DSH) -> {
                        {
                            Spacer(Modifier.height(6.dp))
                            ai.antigem.ui.designsystem.DsButton(
                                text = if (contextState.isCompacting) stringResource(R.string.agclio_context_compacting) else stringResource(R.string.agclio_context_compact_action),
                                kind = ai.antigem.ui.designsystem.DsButtonKind.SECONDARY,
                                enabled = !contextState.isCompacting,
                                size = ai.antigem.ui.designsystem.DsButtonSize.COMPACT,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    onDismissSessionStats()
                                    viewModel.sendMessage("/compact")
                                }
                            )
                        }
                    }
                    else -> null
                },
                activeTurnUsage = remember(messages) {
                    messages.lastOrNull { it.role == MessageRole.ASSISTANT && it.turnUsage != null }?.turnUsage
                }
            )
        }
    }
}

/** Top-bar choices reuse the anchored material and keep their actions pending until exit completes. */
@Composable
private fun TopBarDropdownPopup(
    expanded: Boolean,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.(Boolean, (() -> Unit) -> Unit) -> Unit
) {
    var pendingAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val closeWithAction: (() -> Unit) -> Unit = { action ->
        if (expanded && pendingAction == null) {
            pendingAction = action
            onDismiss()
        }
    }
    DsAnchoredPopup(
        expanded = expanded,
        onDismissRequest = onDismiss,
        maxMenuWidth = 320.dp,
        fitContent = true,
        belowAnchor = true,
        onClosed = {
            val action = pendingAction
            pendingAction = null
            action?.invoke()
        }
    ) {
        Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
            content(expanded && pendingAction == null, closeWithAction)
        }
    }
}

@Composable
internal fun TopBarAgentDropdownPopover(
    expanded: Boolean,
    agents: List<ai.antigem.domain.model.AgentKind>,
    selectedAgent: ai.antigem.domain.model.AgentKind,
    onSelect: (ai.antigem.domain.model.AgentKind) -> Unit,
    customAcpProviders: List<ai.antigem.data.agent.acp.AcpProvider> = emptyList(),
    selectedCustomAcpId: String? = null,
    onSelectCustomAcp: (ai.antigem.data.agent.acp.AcpProvider) -> Unit = {},
    onOpenAcpSettings: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    var acpSubmenuOpen by remember(expanded) { mutableStateOf(false) }
    val useNestedAcpPage = customAcpProviders.size > 4
    TopBarDropdownPopup(expanded, onDismiss) { interactive, closeWithAction ->
        DsNestedPopupContent(
            targetState = useNestedAcpPage && acpSubmenuOpen,
            isForward = { from, to -> !from && to },
        ) { showingAcpSubmenu ->
            if (showingAcpSubmenu) {
                DsPopupBackHeader(
                    title = "ACP 智能体 (${customAcpProviders.size})",
                    onBack = { acpSubmenuOpen = false },
                )
                customAcpProviders.forEach { provider ->
                    val isSelected = provider.id == selectedCustomAcpId
                    DsActionItem(
                        text = { Text(provider.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        onClick = { closeWithAction { onSelectCustomAcp(provider) } },
                        enabled = interactive,
                        selected = isSelected,
                        leadingIconSize = ai.antigem.ui.components.BrandLogoSizes.Menu,
                        leadingIcon = {
                            ai.antigem.ui.components.AcpAgentIcon(
                                registryId = provider.registryId,
                                name = provider.name,
                                iconUrl = provider.iconUrl,
                                containerSize = ai.antigem.ui.components.BrandLogoSizes.Menu,
                                iconSize = 13.dp,
                            )
                        }
                    )
                }
                if (onOpenAcpSettings != null) {
                    ai.antigem.ui.designsystem.DsHairlineDivider(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                    DsActionItem(
                        text = { Text("管理 ACP") },
                        enabled = interactive,
                        onClick = { closeWithAction(onOpenAcpSettings) },
                        leadingIcon = {
                            Icon(DsRoundedIcons.Settings, null, modifier = Modifier.size(DsRoundedIcons.popoverSize))
                        }
                    )
                }
            } else {
                agents.forEach { agent ->
                    val isSelected = selectedCustomAcpId == null && agent == selectedAgent
                    val label = ai.antigem.domain.model.AgentNames.chat(agent)
                    DsActionItem(
                        text = { Text(label) },
                        onClick = { closeWithAction { onSelect(agent) } },
                        enabled = interactive, selected = isSelected,
                        leadingIconSize = ai.antigem.ui.components.BrandLogoSizes.Menu,
                        leadingIcon = {
                            ai.antigem.ui.components.AgentBrandLogo(agent = agent,
                                size = ai.antigem.ui.components.BrandLogoSizes.Menu,
                                tone = ai.antigem.ui.components.BrandLogoTone.BrandColor)
                        }
                    )
                }
                if (customAcpProviders.isNotEmpty()) {
                    ai.antigem.ui.designsystem.DsHairlineDivider(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                    if (useNestedAcpPage) {
                        DsActionItem(
                            text = {
                                Text(
                                    "ACP 智能体 (${customAcpProviders.size})",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            onClick = { acpSubmenuOpen = true },
                            enabled = interactive,
                            leadingIcon = {
                                Icon(DsRoundedIcons.Hub, null, modifier = Modifier.size(DsRoundedIcons.popoverSize))
                            },
                            trailingIcon = {
                                Icon(
                                    imageVector = DsRoundedIcons.Right,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                            },
                        )
                        val activeProvider = customAcpProviders.firstOrNull { it.id == selectedCustomAcpId }
                        if (activeProvider != null) {
                            DsActionItem(
                                text = { Text(activeProvider.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                onClick = { closeWithAction { onSelectCustomAcp(activeProvider) } },
                                enabled = interactive,
                                selected = true,
                                leadingIconSize = ai.antigem.ui.components.BrandLogoSizes.Menu,
                                leadingIcon = {
                                    ai.antigem.ui.components.AcpAgentIcon(
                                        registryId = activeProvider.registryId,
                                        name = activeProvider.name,
                                        iconUrl = activeProvider.iconUrl,
                                        containerSize = ai.antigem.ui.components.BrandLogoSizes.Menu,
                                        iconSize = 13.dp,
                                    )
                                }
                            )
                        }
                    } else {
                        customAcpProviders.forEach { provider ->
                            val isSelected = provider.id == selectedCustomAcpId
                            DsActionItem(
                                text = { Text(provider.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                onClick = { closeWithAction { onSelectCustomAcp(provider) } },
                                enabled = interactive,
                                selected = isSelected,
                                leadingIconSize = ai.antigem.ui.components.BrandLogoSizes.Menu,
                                leadingIcon = {
                                    ai.antigem.ui.components.AcpAgentIcon(
                                        registryId = provider.registryId,
                                        name = provider.name,
                                        iconUrl = provider.iconUrl,
                                        containerSize = ai.antigem.ui.components.BrandLogoSizes.Menu,
                                        iconSize = 13.dp,
                                    )
                                }
                            )
                        }
                    }
                    if (onOpenAcpSettings != null) {
                        ai.antigem.ui.designsystem.DsHairlineDivider(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                        DsActionItem(
                            text = { Text("管理 ACP") },
                            enabled = interactive,
                            onClick = { closeWithAction(onOpenAcpSettings) },
                            leadingIcon = {
                                Icon(DsRoundedIcons.Settings, null, modifier = Modifier.size(DsRoundedIcons.popoverSize))
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TopBarWorkspaceDropdownPopover(
    expanded: Boolean,
    workspaces: List<Pair<String, String>>,
    selectedPath: String,
    onSelectPath: (String) -> Unit,
    onOpenFullPicker: () -> Unit,
    onDismiss: () -> Unit,
) {
    TopBarDropdownPopup(expanded, onDismiss) { interactive, closeWithAction ->
        workspaces.forEach { (path, name) ->
            val isSelected = path == selectedPath
            DsActionItem(
                text = { Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                onClick = { closeWithAction { onSelectPath(path) } },
                enabled = interactive, selected = isSelected,
                leadingIcon = { Icon(DsRoundedIcons.Folder, null, modifier = Modifier.size(DsRoundedIcons.popoverSize)) }
            )
        }
        ai.antigem.ui.designsystem.DsHairlineDivider(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
        )
        DsActionItem(
            text = { Text("项目目录") }, enabled = interactive,
            onClick = { closeWithAction(onOpenFullPicker) },
            leadingIcon = { Icon(DsRoundedIcons.FolderOpen, null, modifier = Modifier.size(DsRoundedIcons.popoverSize)) }
        )
    }
}
