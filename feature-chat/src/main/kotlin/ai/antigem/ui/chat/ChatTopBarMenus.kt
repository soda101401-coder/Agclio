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
import ai.antigem.theme.AppColors
import ai.antigem.theme.AppMotion
import ai.antigem.ui.components.ChatTelemetryContent
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsNestedPopupContent
import ai.antigem.ui.designsystem.DsPopupBackHeader
import ai.antigem.ui.designsystem.DsRollingText
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.dsMaterialBackdrop
import android.content.Context
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.statusBarsPadding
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import kotlin.math.pow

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

/**
 * Downward drag gesture on the center top-bar capsule/title to reveal the compact glass Context HUD.
 * Uses vertical drag detection so it coexists cleanly with horizontal capsule swipe gestures.
 */
internal class TopBarContextHudState(
    val progress: androidx.compose.animation.core.Animatable<Float, androidx.compose.animation.core.AnimationVector1D> =
        androidx.compose.animation.core.Animatable(0f),
) {
    var agentLabel by mutableStateOf("")
    var modelId by mutableStateOf<String?>(null)
    var projectName by mutableStateOf("")
    var contextState by mutableStateOf(ContextWindowState.EMPTY)
    var canCompact by mutableStateOf(false)
    var onCompact: () -> Unit = {}
    var onOpenModelPicker: () -> Unit = {}
    var onOpenTelemetry: () -> Unit = {}
}

/**
 * 1:1 finger-tracking downward drag on the center top-bar capsule/title that continuously morphs
 * it into the frosted-glass Context HUD card (matching the interactive HTML preview).
 * Coexists cleanly with horizontal swipe gestures on the capsule.
 */
internal fun Modifier.topBarPullDownContextHud(
    enabled: Boolean,
    hudState: TopBarContextHudState?,
    onDragStarted: () -> Unit = {},
): Modifier = composed {
    if (!enabled || hudState == null) return@composed this
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val reducedMotion = AgclioDesign.reducedMotion
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val dragRangePx = with(density) { 170.dp.toPx() }
    val latestOnStart by rememberUpdatedState(onDragStarted)
    pointerInput(enabled, hudState, dragRangePx, reducedMotion) {
        var startP = 0f
        var accumulatedY = 0f
        var armed = false
        detectVerticalDragGestures(
            onDragStart = {
                startP = hudState.progress.value
                accumulatedY = 0f
                armed = startP > 0.38f
                scope.launch { hudState.progress.stop() }
                latestOnStart()
            },
            onDragCancel = {
                val target = if (hudState.progress.value > 0.38f) 1f else 0f
                scope.launch {
                    hudState.progress.animateTo(target, AppMotion.Springs.snappy(reducedMotion))
                }
            },
            onDragEnd = {
                val target = if (hudState.progress.value > 0.38f) 1f else 0f
                scope.launch {
                    hudState.progress.animateTo(target, AppMotion.Springs.snappy(reducedMotion))
                }
            },
            onVerticalDrag = { change, dragAmount ->
                if (dragAmount > 0f || hudState.progress.value > 0f) {
                    change.consume()
                    accumulatedY += dragAmount
                    val nextP = (startP + accumulatedY / dragRangePx).coerceIn(0f, 1.12f)
                    scope.launch { hudState.progress.snapTo(nextP) }
                    val nowArmed = nextP >= 0.38f
                    if (nowArmed && !armed) {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    }
                    armed = nowArmed
                }
            },
        )
    }
}

/**
 * Full-screen overlay hosted inside ChatScreenScaffold's DsMaterialHost so the morphing capsule
 * continuously interpolates width, height, radius, real Haze glass blur, and body content 1:1
 * with the user's finger.
 */
@Composable
internal fun TopBarMorphingContextHudOverlay(
    state: TopBarContextHudState,
    modifier: Modifier = Modifier,
) {
    val p = state.progress.value
    if (p <= 0.004f) return
    val t = p.coerceIn(0f, 1f)
    val over = (p - 1f).coerceAtLeast(0f)
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val reducedMotion = AgclioDesign.reducedMotion
    val density = LocalDensity.current
    val isDark = ai.antigem.theme.isAppInDarkTheme()
    val dismissHud: () -> Unit = {
        scope.launch {
            state.progress.animateTo(0f, AppMotion.Springs.snappy(reducedMotion))
        }
    }
    androidx.activity.compose.BackHandler(enabled = t > 0.35f) { dismissHud() }

    androidx.compose.foundation.layout.BoxWithConstraints(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
    ) {
        val maxCardW = (maxWidth - 32.dp).coerceIn(248.dp, 384.dp)
        val widthFactor = t.toDouble().pow(0.85).toFloat()
        val cardW = androidx.compose.ui.unit.lerp(148.dp, maxCardW, widthFactor)
        val cardH = androidx.compose.ui.unit.lerp(42.dp, 226.dp, t) + (over * 20f).dp
        val corner = androidx.compose.ui.unit.lerp(21.dp, 26.dp, t)
        val shape = RoundedCornerShape(corner)
        val cardBase = ai.antigem.ui.designsystem.dsElevatedFloatingSurfaceColor()
        val hasGlass = ai.antigem.ui.designsystem.dsMaterialHasBackdrop()
        val bodyAlpha = ((t - 0.32f) / 0.52f).coerceIn(0f, 1f)
        val bodyShiftPx = with(density) { (-8).dp.toPx() } * (1f - bodyAlpha)
        val dragRangePx = with(density) { 170.dp.toPx() }

        // Dim scrim behind the morphing HUD card
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(androidx.compose.ui.graphics.Color.Black.copy(alpha = t * 0.42f))
                .then(
                    if (t > 0.35f) {
                        Modifier.clickable(
                            interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                            indication = null,
                            onClick = dismissHud,
                        )
                    } else Modifier
                )
        )

        // Morphing frosted-glass Capsule <-> Context HUD Card
        val cardFill = ai.antigem.ui.designsystem.dsMaterialCardColor(cardBase)
        val borderColor = MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.14f else 0.09f)
        Box(
            modifier = Modifier
                .statusBarsPadding()
                .padding(top = 9.dp)
                .width(cardW)
                .height(cardH)
                .shadow(elevation = if (isDark) 10.dp else 12.dp, shape = shape, clip = false)
                .clip(shape)
                .then(
                    if (hasGlass) Modifier.dsMaterialBackdrop(shape, cardBase)
                    else Modifier.background(cardFill, shape)
                )
                .border(AgclioDesign.borders.hairline, borderColor, shape)
                .pointerInput(state, dragRangePx, reducedMotion) {
                    var startP = 1f
                    var accumulatedY = 0f
                    detectVerticalDragGestures(
                        onDragStart = {
                            startP = state.progress.value
                            accumulatedY = 0f
                            scope.launch { state.progress.stop() }
                        },
                        onDragCancel = {
                            val target = if (state.progress.value > 0.45f) 1f else 0f
                            scope.launch {
                                state.progress.animateTo(target, AppMotion.Springs.snappy(reducedMotion))
                            }
                        },
                        onDragEnd = {
                            val target = if (state.progress.value > 0.45f) 1f else 0f
                            scope.launch {
                                state.progress.animateTo(target, AppMotion.Springs.snappy(reducedMotion))
                            }
                        },
                        onVerticalDrag = { change, dragAmount ->
                            change.consume()
                            accumulatedY += dragAmount
                            val nextP = (startP + accumulatedY / dragRangePx).coerceIn(0f, 1.12f)
                            scope.launch { state.progress.snapTo(nextP) }
                        },
                    )
                },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 14.dp),
            ) {
                // Anchored 42dp capsule header row
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(42.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DsRollingText(
                        text = state.agentLabel,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    if (!state.modelId.isNullOrBlank() && t > 0.35f) {
                        Text(
                            text = state.modelId.orEmpty(),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.graphicsLayer { alpha = bodyAlpha },
                        )
                    }
                    if (t > 0.55f) {
                        Text(
                            text = stringResource(R.string.agent_tool_call_card_collapse),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .graphicsLayer { alpha = bodyAlpha }
                                .clip(RoundedCornerShape(999.dp))
                                .clickable(onClick = dismissHud)
                                .padding(horizontal = 6.dp, vertical = 3.dp),
                        )
                    }
                }

                // Smoothly revealed Context HUD body
                if (bodyAlpha > 0.01f) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .graphicsLayer {
                                alpha = bodyAlpha
                                translationY = bodyShiftPx
                            }
                            .padding(bottom = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = DsRoundedIcons.Folder,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(14.dp),
                            )
                            DsRollingText(
                                text = state.projectName,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        val ctx = state.contextState
                        val fraction = ctx.usageFraction
                        val used = ctx.currentTokens.value
                        val max = ctx.maxContextTokens.value
                        val barColor = when {
                            ctx.isCompacting -> AppColors.warning
                            fraction != null && fraction >= 0.90f -> AppColors.danger
                            fraction != null && fraction >= 0.75f -> AppColors.warning
                            else -> MaterialTheme.colorScheme.primary
                        }
                        val summaryText = when {
                            ctx.isCompacting -> stringResource(R.string.agclio_context_compacting)
                            used != null && max != null && fraction != null ->
                                "${formatHudTokens(used)} / ${formatHudTokens(max)} (${(fraction * 100f).toInt()}%)"
                            used != null -> formatHudTokens(used)
                            else -> null
                        }
                        if (summaryText != null) {
                            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                DsRollingText(
                                    text = summaryText,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (ctx.isCompacting) AppColors.warning else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (fraction != null) {
                                    val animatedFraction by animateFloatAsState(
                                        targetValue = fraction.coerceIn(0f, 1f),
                                        animationSpec = AppMotion.Springs.snappy(reducedMotion),
                                        label = "context_hud_bar_fraction",
                                    )
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(5.dp)
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth(animatedFraction.coerceIn(0f, 1f))
                                                .height(5.dp)
                                                .clip(RoundedCornerShape(999.dp))
                                                .background(barColor)
                                        )
                                    }
                                }
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (state.canCompact) {
                                HudQuickChip(
                                    label = stringResource(if (ctx.isCompacting) R.string.agclio_context_compacting else R.string.slash_compact_label),
                                    enabled = !ctx.isCompacting,
                                    accent = true,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        dismissHud()
                                        state.onCompact()
                                    },
                                )
                            }
                            HudQuickChip(
                                label = stringResource(R.string.agclio_capsule_action_model),
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    dismissHud()
                                    state.onOpenModelPicker()
                                },
                            )
                            HudQuickChip(
                                label = stringResource(R.string.agclio_context_long_press),
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    dismissHud()
                                    state.onOpenTelemetry()
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HudQuickChip(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    accent: Boolean = false,
) {
    val bg = if (accent) {
        MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
    } else {
        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)
    }
    val fg = if (accent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
    Box(
        modifier = modifier
            .height(34.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(bg)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Medium,
            color = if (enabled) fg else fg.copy(alpha = 0.45f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun formatHudTokens(tokens: Int): String = when {
    tokens >= 1_000_000 -> String.format("%.1fM", tokens / 1_000_000f)
    tokens >= 1_000 -> String.format("%.1fk", tokens / 1_000f)
    else -> tokens.toString()
}
