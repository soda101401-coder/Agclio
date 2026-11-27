@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.chat

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.data.agent.paseo.PaseoConnectionMode
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import ai.antigem.ui.components.ChatToast
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.components.AppToastHelper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.util.Log
import android.view.WindowManager
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.compose.animation.*
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.ui.semantics.Role
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.ui.components.ChatTelemetryContent
import ai.antigem.ui.designsystem.DsAnchoredPopup
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.activity.compose.BackHandler
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material3.*
import androidx.compose.runtime.*
import ai.antigem.data.preferences.AuthPreferences
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.zIndex
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.runtime.collectAsState
import ai.antigem.data.daemon.FileNode
import ai.antigem.data.daemon.IdeApiClient
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ToolType
import ai.antigem.theme.*
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import ai.antigem.ui.components.ActiveContextSummaryCard
import ai.antigem.ui.components.AttachmentSelectorBottomSheet
import ai.antigem.ui.components.ChatInputBar
import ai.antigem.ui.components.ChatTelemetryDialog
import ai.antigem.ui.components.LiveSummarizingCard
import ai.antigem.ui.components.MessageBubble
import ai.antigem.ui.components.RawPayloadDialog
import ai.antigem.ui.components.TerminalInspectorDialog
import ai.antigem.ui.components.LocalTerminalDialog
import ai.antigem.ui.components.LocalTerminalContent
import ai.antigem.ui.settings.LocalToolsInstallDialog
import ai.antigem.data.local.LocalEnvironmentManager
import ai.antigem.ui.drawer.ChatHistoryDrawer
import ai.antigem.ui.models.ModelSelectorBottomSheet
import ai.antigem.ui.models.ThinkingSelectorBottomSheet
import ai.antigem.ui.settings.SettingsDialog
import ai.antigem.ui.components.MarkdownBlock
import ai.antigem.ui.components.MarkdownBlockView
import ai.antigem.ui.components.parseMarkdownBlocks
import ai.antigem.ui.components.UserMessageBubble
import ai.antigem.ui.components.AssistantMessageFooter
import ai.antigem.ui.components.ThinkingAccordion
import ai.antigem.ui.components.ConnectionStatusBadge
import ai.antigem.ui.components.FileLinkHandler
import ai.antigem.ui.components.LocalFileLinkHandler
import ai.antigem.ui.components.FileDetailsDialog
import ai.antigem.ui.components.MarkdownDocViewerModal
import ai.antigem.ui.components.SharedChatViewerModal
import ai.antigem.ui.components.SharedChatLoadingDialog
import ai.antigem.ui.components.ProjectPickerDialog
import ai.antigem.ui.components.ToolCallExpansionCache
import ai.antigem.ui.components.CodeBlockExpansionCache
import android.app.Activity
import ai.antigem.ui.drawer.ArtifactsDrawerContent
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.foundation.interaction.MutableInteractionSource
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import ai.antigem.domain.model.Conversation
import ai.antigem.ui.cloud.cloudProjectsSection
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle


/**
 * Chat top bar: drawer/back button, two-line conversation title + project/workspace/status subtitle,
 * screen-awake indicator, and configurable header shortcut icons.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ChatTopBar(
    viewModel: ChatViewModel,
    isInFloatingWindow: Boolean,
    drawerState: DrawerState,
    listState: LazyListState,
    currentConv: Conversation?,
    conversations: List<Conversation>,
    messages: List<ChatMessage>,
    feedItems: List<ChatFeedItem>,
    isPaseoChat: Boolean,
    paseoDraft: Boolean,
    boundPaseoWorkspace: ai.antigem.data.agent.paseo.PaseoWorkspace?,
    defaultPaseoWorkspace: ai.antigem.data.agent.paseo.PaseoWorkspace?,
    conversationDirectory: String,
    usesAppProject: Boolean,
    cloudProjects: List<ai.antigem.data.agent.agy.AgyCloud.CloudProject>,
    chatHeaderItems: List<String>,
    agentEntries: List<ai.antigem.ui.agents.AgentStatusEntry>,
    systemConnectionState: ai.antigem.data.remote.SystemConnectionState,
    isDevModeEnabled: Boolean,
    isLocalToolsInstalled: Boolean,
    isLocalToolsEnabled: Boolean,
    useSshTerminal: Boolean,
    isAnyGenerationOrTaskActive: Boolean,
    screenAwakeReasons: List<String>,
    screenAwakeInfoOpen: Boolean,
    onSetScreenAwakeInfoOpen: (Boolean) -> Unit,
    isAtBottom: Boolean,
    conversationBackStack: List<String>,
    onClearConversationBackStack: () -> Unit,
    onNavigateBackConversation: () -> Unit,
    onOpenFullScreen: () -> Unit,
    onMinimizeWindow: () -> Unit,
    onNavigateToIde: () -> Unit,
    onNavigateToTerminal: () -> Unit,
    onNavigateToNotes: (() -> Unit)?,
    onNavigateToFiles: (() -> Unit)?,
    onOpenProjectPicker: () -> Unit,
    onOpenPaseoWorkspaceDialog: () -> Unit,
    onOpenChatTelemetry: () -> Unit,
    showTopContext: Boolean = false,
    longPressOpensModel: Boolean = false,
    onOpenModelPicker: () -> Unit = {},
    contextState: ContextWindowState = ContextWindowState.EMPTY,
    sessionUsage: SessionUsageSummary = SessionUsageSummary.EMPTY,
    onOpenLocalServerOutput: () -> Unit,
    onOpenLocalToolsInstall: () -> Unit,
    modelLabel: String = "",
    reasoningLabel: String = "",
    onOpenDisplayPolicy: () -> Unit = {},
    onOpenNativeCliTui: () -> Unit = {},
    enabledAgents: Set<ai.antigem.domain.model.AgentKind> = emptySet(),
    newChatAgent: ai.antigem.domain.model.AgentKind = ai.antigem.domain.model.AgentKind.AGY,
    isFreshNewChat: Boolean = false,
    onPickAgent: (ai.antigem.domain.model.AgentKind) -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val navigateBackConversation = onNavigateBackConversation
    var recentVisited by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    LaunchedEffect(currentConv?.id) {
        currentConv?.id?.takeIf { it.isNotBlank() && !it.startsWith("paseo-draft:") }?.let { id ->
            recentVisited = ArrayList((listOf(id) + recentVisited.filterNot { it == id }).take(20))
        }
    }
        // The chat's title on the left, the agents' status dot with the project on the right. A thin line shows
        // under the bar only once messages scroll beneath it.
        val scrolledUnder by remember(listState) { derivedStateOf { listState.canScrollBackward } }
        val topBarLineAlpha by androidx.compose.animation.core.animateFloatAsState(
            targetValue = if (scrolledUnder && messages.isNotEmpty()) 1f else 0f,
            animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, AntiGemDesign.reducedMotion),
            label = "top_bar_line"
        )
        val topBarLineColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
        val isDark = isAppInDarkTheme()
        val circleBtnBg = MaterialTheme.colorScheme.surfaceVariant
        val circleBtnBorder = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant)
        TopAppBar(
            // Clean two-line OpenCode-style header: title on top, subtle project · status line below
            expandedHeight = 60.dp,
            modifier = Modifier.drawWithContent {
                drawContent()
                if (topBarLineAlpha > 0f) {
                    drawLine(
                        color = topBarLineColor.copy(alpha = topBarLineColor.alpha * topBarLineAlpha),
                        start = androidx.compose.ui.geometry.Offset(0f, size.height - 0.5f),
                        end = androidx.compose.ui.geometry.Offset(size.width, size.height - 0.5f),
                        strokeWidth = 1f
                    )
                }
            },
            title = {
                val defaultChatTitle = stringResource(R.string.main_ui_antigravity_chat)
                val newChatTitle = stringResource(R.string.main_ui_new_chat_title)
                val conversationTitle = stringResource(R.string.main_ui_conversation_title)
                val displayedChatTitle = remember(currentConv?.title, conversations, currentConv?.id, defaultChatTitle, newChatTitle, conversationTitle) {
                    val fromList = conversations.firstOrNull { it.id == currentConv?.id }
                    val listTitle = fromList?.title?.takeIf {
                        it.isNotBlank() && it != "New Chat" && it != "Conversation"
                    }
                    val activeTitle = currentConv?.title?.takeIf {
                        it.isNotBlank() && it != "New Chat" && it != "Conversation"
                    }
                    listTitle ?: activeTitle ?: when (val title = currentConv?.title?.takeIf { it.isNotBlank() }) {
                        "New Chat" -> newChatTitle
                        "Conversation" -> conversationTitle
                        else -> title ?: defaultChatTitle
                    }
                }

                val isChatStarted = messages.isNotEmpty()
                val cloudLabel = stringResource(R.string.main_ui_cloud)
                val workspaceLabel = stringResource(R.string.main_ui_workspace)
                val outsideLabel = stringResource(R.string.main_ui_outside)
                val selectProjectLabel = stringResource(R.string.project_sidebar_select_project)
                val displayedProjectName = if (isPaseoChat) {
                    when {
                        !paseoDraft -> boundPaseoWorkspace?.displayName
                            ?: File(conversationDirectory.trimEnd('/')).name.ifBlank { workspaceLabel }
                        usesAppProject && conversationDirectory.isNotBlank() ->
                            File(conversationDirectory.trimEnd('/')).name.ifBlank { workspaceLabel }
                        else -> defaultPaseoWorkspace?.displayName
                            ?: if (usesAppProject) selectProjectLabel else "未设置工作区"
                    }
                } else remember(currentConv?.workspaceUri, isChatStarted, currentConv?.cloudProjectId, cloudProjects, cloudLabel, workspaceLabel, outsideLabel, selectProjectLabel) {
                    val convUri = currentConv?.workspaceUri
                    if (currentConv?.isCloud == true) {
                        // an Antigravity cloud chat: its cloud project
                        "☁ " + (ai.antigem.data.agent.agy.AgyCloud.projectName(currentConv?.cloudProjectId) ?: cloudLabel)
                    } else if (!convUri.isNullOrBlank()) {
                        val clean = convUri.removePrefix("file://").trimEnd('/')
                        File(clean).name.ifBlank { workspaceLabel }
                    } else {
                        if (isChatStarted) outsideLabel else selectProjectLabel
                    }
                }
                val showStatusDot = isLocalToolsInstalled || AuthPreferences.currentRemoteMode ||
                    ai.antigem.data.local.LocalEnvironmentManager.isInstalled(context) ||
                    systemConnectionState.status != ai.antigem.data.remote.SystemStatus.OFFLINE
                var statusMenuOpen by remember { mutableStateOf(false) }

                LaunchedEffect(context) { ai.antigem.data.preferences.ChatNavStylePrefs.ensureInit(context) }
                val navStyle by ai.antigem.data.preferences.ChatNavStylePrefs.style.collectAsState()
                val activeAgent = if (isPaseoChat) ai.antigem.data.agent.paseo.paseoAgentKind(currentConv?.paseoProvider) ?: newChatAgent else currentConv?.agent ?: newChatAgent
                val orderedAgents = remember(enabledAgents) {
                    listOf(
                        ai.antigem.domain.model.AgentKind.AGY,
                        ai.antigem.domain.model.AgentKind.OPENCODE,
                        ai.antigem.domain.model.AgentKind.CODEX,
                        ai.antigem.domain.model.AgentKind.CLAUDE,
                    ).filter { it in enabledAgents }
                }
                val activeAgentLabel = if (isPaseoChat && ai.antigem.data.agent.paseo.paseoAgentKind(currentConv?.paseoProvider) == null) {
                    "Paseo"
                } else when (activeAgent) {
                    ai.antigem.domain.model.AgentKind.AGY -> "AGY"
                    ai.antigem.domain.model.AgentKind.OPENCODE -> "OpenCode"
                    ai.antigem.domain.model.AgentKind.CODEX -> "Codex"
                    ai.antigem.domain.model.AgentKind.CLAUDE -> "Claude"
                }
                var showAgentDropdown by remember { mutableStateOf(false) }
                var showWorkspaceDropdown by remember { mutableStateOf(false) }
                var capsuleExpanded by remember { mutableStateOf(false) }
                var contextPanelOpen by remember(currentConv?.id, activeAgent, showTopContext, longPressOpensModel) { mutableStateOf(false) }

                val recentWorkspaces = remember(conversations, currentConv?.workspaceUri) {
                    val paths = linkedSetOf<String>()
                    currentConv?.workspaceUri?.removePrefix("file://")?.trimEnd('/')?.takeIf { it.isNotBlank() }?.let { paths.add(it) }
                    conversations.forEach { c ->
                        c.workspaceUri?.removePrefix("file://")?.trimEnd('/')?.takeIf { it.isNotBlank() }?.let { paths.add(it) }
                    }
                    paths.take(6).map { p -> p to (File(p).name.ifBlank { p }) }
                }
                val currentWorkspacePath = currentConv?.workspaceUri?.removePrefix("file://")?.trimEnd('/').orEmpty()

                val handlePickAgent: (ai.antigem.domain.model.AgentKind) -> Unit = { agent ->
                    if (agent != activeAgent || isPaseoChat) {
                        if (isChatStarted) {
                            val currentId = currentConv?.id
                            if (!currentId.isNullOrBlank() && feedItems.isNotEmpty()) {
                                ConversationScrollCache.save(currentId, listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset, isAtBottom)
                            }
                            onClearConversationBackStack()
                            if (!isPaseoChat) viewModel.startNewChat()
                        }
                        onPickAgent(agent)
                    }
                }

                // Floating Agent dropdown popover (Scheme 1)
                if (showAgentDropdown && orderedAgents.isNotEmpty()) {
                    TopBarAgentDropdownPopover(
                        agents = orderedAgents,
                        selectedAgent = activeAgent,
                        onSelect = { agent ->
                            showAgentDropdown = false
                            handlePickAgent(agent)
                        },
                        onDismiss = { showAgentDropdown = false }
                    )
                }

                // Floating Workspace dropdown popover (Scheme 1)
                if (showWorkspaceDropdown) {
                    TopBarWorkspaceDropdownPopover(
                        workspaces = recentWorkspaces,
                        selectedPath = currentWorkspacePath,
                        onSelectPath = { path ->
                            if (viewModel.selectChatWorkspace(ProjectItem(name = File(path).name.ifBlank { path }, path = path))) {
                                showWorkspaceDropdown = false
                            }
                        },
                        onOpenFullPicker = {
                            showWorkspaceDropdown = false
                            if (isPaseoChat && !paseoDraft) onOpenPaseoWorkspaceDialog() else onOpenProjectPicker()
                        },
                        onDismiss = { showWorkspaceDropdown = false }
                    )
                }

                if (navStyle == ai.antigem.data.preferences.ChatNavStyle.COLLAPSIBLE_CAPSULE_BOTTOM_WORKSPACE) {
                    // 方案二：顶部原地折叠胶囊导航 + 底部工作区
                    val reducedMotion = AntiGemDesign.reducedMotion
                    val agentOptions = remember(orderedAgents) {
                        orderedAgents.map { agent ->
                            val label = when (agent) {
                                ai.antigem.domain.model.AgentKind.AGY -> "AGY"
                                ai.antigem.domain.model.AgentKind.OPENCODE -> "OpenCode"
                                ai.antigem.domain.model.AgentKind.CODEX -> "Codex"
                                ai.antigem.domain.model.AgentKind.CLAUDE -> "Claude"
                            }
                            DsSegmentOption(value = agent, label = label, contentDescription = if (agent == ai.antigem.domain.model.AgentKind.CLAUDE) "Claude Code" else if (agent == ai.antigem.domain.model.AgentKind.AGY) "Antigravity" else label)
                        }
                    }
                    val capsuleTextStyle = MaterialTheme.typography.labelMedium.copy(
                        fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold
                    )
                    val capsuleMeasurer = rememberTextMeasurer()
                    val capsuleDensity = LocalDensity.current
                    BoxWithConstraints(
                        modifier = Modifier.fillMaxWidth(),
                        contentAlignment = Alignment.Center
                    ) {
                        // Measure each enabled label, rather than allocating four fixed-size cells.
                        // Shrink padding first; only very narrow floating windows use brand marks.
                        val inset = 4.dp
                        val itemGap = 2.dp
                        val count = agentOptions.size
                        val available = with(capsuleDensity) {
                            (constraints.maxWidth - 2 * inset.roundToPx() -
                                itemGap.roundToPx() * (count - 1).coerceAtLeast(0)).coerceAtLeast(0)
                        }
                        val measured = agentOptions.map { option ->
                            capsuleMeasurer.measure(AnnotatedString(option.label), style = capsuleTextStyle,
                                maxLines = 1, softWrap = false).size.width
                        }
                        val compactPadding = with(capsuleDensity) { 4.dp.roundToPx() * 2 }
                        val preferredPadding = with(capsuleDensity) { 11.dp.roundToPx() * 2 }
                        val showLabels = measured.sum() + compactPadding * count <= available
                        val minWidths = if (showLabels) measured.map { it + compactPadding }
                            else List(count) { with(capsuleDensity) { 24.dp.roundToPx() } }
                        val preferredWidths = if (showLabels) measured.map { it + preferredPadding }
                            else List(count) { with(capsuleDensity) { 36.dp.roundToPx() } }
                        val widths = allocateAgentCapsuleWidths(available, minWidths, preferredWidths)
                        val widthsByAgent = agentOptions.mapIndexed { index, option -> option.value to widths[index] }.toMap()
                        Box(contentAlignment = Alignment.Center) {
                        Surface(
                            shape = CircleShape,
                            color = circleBtnBg,
                            border = circleBtnBorder,
                            shadowElevation = 0.dp
                        ) {
                            AnimatedContent(
                                targetState = capsuleExpanded && orderedAgents.size > 1,
                                transitionSpec = {
                                    val contentTransition = AppMotion.Transitions.capsuleContent(reducedMotion)
                                    contentTransition using SizeTransform(clip = false) { _, _ ->
                                        if (reducedMotion) androidx.compose.animation.core.snap()
                                        else AppMotion.Springs.snappy()
                                    }
                                },
                                label = "nav_capsule_expand"
                            ) { expanded ->
                                if (expanded) {
                                    DsSlidingSelector(
                                        options = agentOptions,
                                        selected = activeAgent,
                                        onSelect = { agent -> handlePickAgent(agent) },
                                        onSelectionSettled = { capsuleExpanded = false },
                                        equalWidth = false,
                                        shape = CircleShape,
                                        indicatorCornerRadius = AntiGemDesign.radii.pill,
                                        style = DsSlidingSelectorStyle.HighContrast,
                                        containerColor = Color.Transparent,
                                        unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                                        itemSpacing = 2.dp,
                                        itemContentPadding = PaddingValues(vertical = 6.dp),
                                        minItemHeight = 32.dp,
                                        textStyle = capsuleTextStyle
                                    ) { option, _, contentColor ->
                                        Box(
                                            Modifier.width(with(capsuleDensity) { widthsByAgent.getValue(option.value).toDp() }),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            if (showLabels) {
                                                Text(option.label, style = capsuleTextStyle, color = contentColor,
                                                    maxLines = 1, softWrap = false)
                                            } else {
                                                ai.antigem.ui.components.AgentBrandLogo(agent = option.value, size = 18.dp,
                                                    tone = ai.antigem.ui.components.BrandLogoTone.BrandColor)
                                            }
                                        }
                                    }
                                } else {
                                    val interaction = remember { MutableInteractionSource() }
                                    Row(
                                        modifier = Modifier
                                            .pressScaleFeedback(interaction)
                                            .then(if (showTopContext) Modifier.capsuleContextProgress(contextState) else Modifier)
                                            .clip(CircleShape)
                                            .combinedClickable(
                                                interactionSource = interaction,
                                                indication = ripple(),
                                                role = Role.Button,
                                                onLongClickLabel = stringResource(if (longPressOpensModel) R.string.agclio_capsule_action_model else R.string.agclio_context_long_press),
                                                onLongClick = {
                                                    if (longPressOpensModel) {
                                                        contextPanelOpen = false
                                                        onOpenModelPicker()
                                                    } else {
                                                        contextPanelOpen = true
                                                    }
                                                },
                                                onDoubleClick = if (showTopContext && longPressOpensModel) ({ contextPanelOpen = true }) else null,
                                                onClick = {
                                                    if (orderedAgents.size > 1) {
                                                        capsuleExpanded = true
                                                    } else if (showStatusDot) {
                                                        statusMenuOpen = true
                                                    }
                                                }
                                            )
                                            .padding(horizontal = 14.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(7.dp)
                                    ) {
                                        if (!isPaseoChat || ai.antigem.data.agent.paseo.paseoAgentKind(currentConv?.paseoProvider) != null) {
                                            ai.antigem.ui.components.AgentBrandLogo(
                                                agent = activeAgent,
                                                size = 16.dp,
                                                tone = ai.antigem.ui.components.BrandLogoTone.AdaptiveMonochrome
                                            )
                                        }
                                        Text(
                                            text = activeAgentLabel,
                                            fontSize = 15.5.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1
                                        )
                                        if (orderedAgents.size > 1) {
                                            Icon(
                                                imageVector = DsRoundedIcons.Code,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.size(14.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        if (!longPressOpensModel || showTopContext) {
                            DsAnchoredPopup(
                                expanded = contextPanelOpen,
                                onDismissRequest = { contextPanelOpen = false },
                                maxMenuWidth = 350.dp,
                                belowAnchor = true
                            ) {
                                ChatTelemetryContent(
                                    conversation = currentConv,
                                    messages = messages,
                                    onDismiss = { contextPanelOpen = false },
                                    contextState = contextState,
                                    sessionUsage = sessionUsage,
                                    activeTurnUsage = remember(messages) {
                                        messages.lastOrNull { it.role == MessageRole.ASSISTANT && it.turnUsage != null }?.turnUsage
                                    }
                                )
                            }
                        }
                        }
                    }
                } else {
                    // 方案一：单行悬浮导航（居中 CLI 名称下拉 + 工作区下拉）
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .clickable {
                                    if (orderedAgents.isNotEmpty()) {
                                        showAgentDropdown = true
                                    } else if (showStatusDot) {
                                        statusMenuOpen = true
                                    }
                                }
                                .padding(horizontal = 8.dp, vertical = 1.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = activeAgentLabel,
                                fontSize = 18.sp,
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
                                            showWorkspaceDropdown = true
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
                                    modifier = Modifier.size(13.dp)
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    text = displayedProjectName,
                                    fontSize = 12.5.sp,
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
                            ai.antigem.ui.agents.AgentStatusMenu(
                                entries = agentEntries,
                                expanded = statusMenuOpen,
                                onDismiss = { statusMenuOpen = false },
                                onOpenServerLogs = { onOpenLocalServerOutput() },
                                onRestartServer = { ai.antigem.data.local.LocalServerManager.restartServer(context) }
                            )
                        }
                    }
                }
            },
            navigationIcon = {
                var recentOpen by remember { mutableStateOf(false) }
                Box {
                DsCircleIconButton(
                    icon = if (conversationBackStack.isNotEmpty()) DsRoundedIcons.Back else DsRoundedIcons.Menu,
                    contentDescription = if (conversationBackStack.isNotEmpty()) {
                        stringResource(R.string.agent_approval_panel_back)
                    } else {
                        stringResource(R.string.chat_screen_open_drawer)
                    },
                    onClick = {
                        if (conversationBackStack.isNotEmpty()) navigateBackConversation()
                        else scope.launch { drawerState.open() }
                    },
                    size = 40.dp,
                    iconSize = 19.dp,
                    modifier = Modifier.padding(start = 12.dp, end = 6.dp),
                    onLongClick = { recentOpen = true },
                    longClickLabel = stringResource(R.string.agclio_gesture_recent)
                )
                RecentConversationPopup(recentOpen, { recentOpen = false }, conversations, currentConv?.id, recentVisited) { id ->
                    recentOpen = false
                    if (id != currentConv?.id) {
                        currentConv?.id?.takeIf { it.isNotBlank() && feedItems.isNotEmpty() }?.let { old ->
                            ConversationScrollCache.save(old, listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset, isAtBottom)
                        }
                        onClearConversationBackStack()
                        viewModel.selectConversation(id)
                    }
                }
                }
            },
            actions = {
                Row(
                    modifier = Modifier.padding(end = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    DsCircleIconButton(
                        icon = ComposeNewChatIcon,
                        contentDescription = stringResource(R.string.chat_screen_new_chat),
                        onClick = {
                            val currentId = currentConv?.id
                            if (!currentId.isNullOrBlank() && feedItems.isNotEmpty()) {
                                ConversationScrollCache.save(currentId, listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset, isAtBottom)
                            }
                            onClearConversationBackStack()
                            viewModel.startNewChat()
                        },
                        size = 40.dp,
                        iconSize = 19.dp,
                        contentColor = MaterialTheme.colorScheme.onSurface
                    )
                    // Floating window controls
                    if (isInFloatingWindow) {
                        DsCircleIconButton(
                            icon = DsRoundedIcons.Remove,
                            contentDescription = stringResource(R.string.chat_screen_minimize_to_bubble),
                            onClick = onMinimizeWindow,
                            size = 40.dp,
                            iconSize = 19.dp,
                            contentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f)
                        )
                        DsCircleIconButton(
                            icon = DsRoundedIcons.External,
                            contentDescription = stringResource(R.string.chat_screen_open_full_screen),
                            onClick = onOpenFullScreen,
                            size = 40.dp,
                            iconSize = 19.dp,
                            contentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f)
                        )
                    }
                    if (isDevModeEnabled) {
                        DsCircleIconButton(
                            icon = Icons.Outlined.Analytics,
                            contentDescription = stringResource(R.string.chat_screen_chat_telemetry_tokens),
                            onClick = { onOpenChatTelemetry() },
                            size = 40.dp,
                            iconSize = 19.dp,
                            contentColor = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = MaterialTheme.colorScheme.background
            )
        )
}

/** Fit all enabled agents into the measured header. Keep natural widths when space permits. */
internal fun allocateAgentCapsuleWidths(available: Int, minimum: List<Int>, preferred: List<Int>): List<Int> {
    if (minimum.isEmpty()) return emptyList()
    require(minimum.size == preferred.size)
    val budget = available.coerceAtLeast(0)
    if (preferred.sum() <= budget) return preferred
    if (minimum.sum() > budget) {
        return List(minimum.size) { index -> budget / minimum.size + if (index < budget % minimum.size) 1 else 0 }
    }
    val extra = budget - minimum.sum()
    val room = preferred.zip(minimum) { p, m -> p - m }
    val totalRoom = room.sum()
    if (totalRoom <= 0) return minimum
    val allocated = minimum.mapIndexed { index, width -> width + (extra.toLong() * room[index] / totalRoom).toInt() }.toMutableList()
    var remaining = budget - allocated.sum()
    for (index in allocated.indices) {
        if (remaining == 0) break
        if (allocated[index] < preferred[index]) {
            allocated[index]++
            remaining--
        }
    }
    return allocated
}

/**
 * Crisp Grok/ChatGPT-style square-with-pencil compose icon for the single top-right New Chat button.
 */
private val ComposeNewChatIcon: androidx.compose.ui.graphics.vector.ImageVector by lazy {
    androidx.compose.ui.graphics.vector.ImageVector.Builder(
        name = "ComposeNewChat",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f
    ).apply {
        val stroke = androidx.compose.ui.graphics.SolidColor(Color.Black)
        // Rounded square frame with open top-right corner
        addPath(
            pathData = androidx.compose.ui.graphics.vector.PathParser().parsePathString(
                "M11 4H6C4.895 4 4 4.895 4 6V18C4 19.105 4.895 20 6 20H18C19.105 20 20 19.105 20 18V13"
            ).toNodes(),
            stroke = stroke,
            strokeLineWidth = 1.9f,
            strokeLineCap = androidx.compose.ui.graphics.StrokeCap.Round,
            strokeLineJoin = androidx.compose.ui.graphics.StrokeJoin.Round
        )
        // Pencil entering from top-right
        addPath(
            pathData = androidx.compose.ui.graphics.vector.PathParser().parsePathString(
                "M18.5 3.5C19.328 2.672 20.672 2.672 21.5 3.5C22.328 4.328 22.328 5.672 21.5 6.5L12.5 15.5L9 16.5L10 13L18.5 3.5Z"
            ).toNodes(),
            stroke = stroke,
            strokeLineWidth = 1.9f,
            strokeLineCap = androidx.compose.ui.graphics.StrokeCap.Round,
            strokeLineJoin = androidx.compose.ui.graphics.StrokeJoin.Round
        )
    }.build()
}

@Composable
private fun TopBarAgentDropdownPopover(
    agents: List<ai.antigem.domain.model.AgentKind>,
    selectedAgent: ai.antigem.domain.model.AgentKind,
    onSelect: (ai.antigem.domain.model.AgentKind) -> Unit,
    onDismiss: () -> Unit,
) {
    val reducedMotion = AntiGemDesign.reducedMotion
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { visible = true }

    androidx.compose.ui.window.Dialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = true
        )
    ) {
        ai.antigem.ui.designsystem.ApplyPlainPopoverWindow(
            gravity = android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL,
            xOffsetDp = 0.dp,
            yOffsetDp = 64.dp
        )
        AnimatedVisibility(
            visible = visible,
            enter = AppMotion.Transitions.popoverEnter(reducedMotion),
            exit = AppMotion.Transitions.popoverExit(reducedMotion)
        ) {
            ai.antigem.ui.designsystem.DsFloatingPopover(
                modifier = Modifier.widthIn(min = 120.dp, max = 320.dp).width(IntrinsicSize.Max),
                contentPadding = PaddingValues(8.dp),
                backdrop = true
            ) {
                    agents.forEach { agent ->
                        val isSelected = agent == selectedAgent
                        val label = when (agent) {
                            ai.antigem.domain.model.AgentKind.AGY -> "AGY"
                            ai.antigem.domain.model.AgentKind.OPENCODE -> "OpenCode"
                            ai.antigem.domain.model.AgentKind.CODEX -> "Codex"
                            ai.antigem.domain.model.AgentKind.CLAUDE -> "Claude"
                        }
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .clickable { onSelect(agent) },
                            shape = RoundedCornerShape(14.dp),
                            color = if (isSelected) ai.antigem.ui.designsystem.dsSoftSelectedFill() else Color.Transparent
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 13.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                ai.antigem.ui.components.AgentBrandLogo(
                                    agent = agent,
                                    size = 20.dp,
                                    tone = ai.antigem.ui.components.BrandLogoTone.AdaptiveMonochrome
                                )
                                Spacer(Modifier.width(12.dp))
                                Text(
                                    text = label,
                                    fontSize = 16.sp,
                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.weight(1f)
                                )
                                Spacer(Modifier.width(8.dp))
                                Box(Modifier.size(AntiGemDesign.iconSizes.md), contentAlignment = Alignment.Center) {
                                    if (isSelected) ai.antigem.ui.designsystem.DsSelectionCheck()
                                }
                            }
                        }
                    }
                }
            }
        }
    }

@Composable
private fun TopBarWorkspaceDropdownPopover(
    workspaces: List<Pair<String, String>>,
    selectedPath: String,
    onSelectPath: (String) -> Unit,
    onOpenFullPicker: () -> Unit,
    onDismiss: () -> Unit,
) {
    val reducedMotion = AntiGemDesign.reducedMotion
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { visible = true }

    androidx.compose.ui.window.Dialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = true
        )
    ) {
        ai.antigem.ui.designsystem.ApplyPlainPopoverWindow(
            gravity = android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL,
            yOffsetDp = 56.dp
        )
        AnimatedVisibility(
            visible = visible,
            enter = AppMotion.Transitions.popoverEnter(reducedMotion),
            exit = AppMotion.Transitions.popoverExit(reducedMotion)
        ) {
            ai.antigem.ui.designsystem.DsFloatingPopover(
                modifier = Modifier.padding(8.dp).widthIn(min = 120.dp, max = 320.dp).width(IntrinsicSize.Max),
                contentPadding = PaddingValues(8.dp),
                backdrop = true
            ) {
                    workspaces.forEach { (path, name) ->
                        val isSelected = path == selectedPath
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .clickable { onSelectPath(path) },
                            shape = RoundedCornerShape(14.dp),
                            color = if (isSelected) ai.antigem.ui.designsystem.dsSoftSelectedFill() else Color.Transparent
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 13.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = DsRoundedIcons.Folder,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.size(19.dp)
                                )
                                Spacer(Modifier.width(12.dp))
                                Text(
                                    text = name,
                                    fontSize = 15.5.sp,
                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Spacer(Modifier.width(8.dp))
                                Box(Modifier.size(AntiGemDesign.iconSizes.md), contentAlignment = Alignment.Center) {
                                    if (isSelected) ai.antigem.ui.designsystem.DsSelectionCheck()
                                }
                            }
                        }
                    }
                    ai.antigem.ui.designsystem.DsHairlineDivider(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .clickable(onClick = onOpenFullPicker),
                        shape = RoundedCornerShape(14.dp),
                        color = Color.Transparent
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = DsRoundedIcons.FolderOpen,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(12.dp))
                            Text(
                                text = "项目目录",
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
