@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.chat

import ai.antigem.ui.designsystem.DsSlidingSelectorSize
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsWorkspaceTopBar
import ai.antigem.ui.designsystem.DsTopBarCapsuleSurface
import ai.antigem.ui.designsystem.dsElevatedFloatingSurfaceColor
import ai.antigem.ui.designsystem.dsMaterialCardColor

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.animation.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import android.content.Context
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import kotlinx.coroutines.delay
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import kotlin.math.abs
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.ui.components.ChatTelemetryContent
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsActionItem
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import ai.antigem.data.preferences.AuthPreferences
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.runtime.collectAsState
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import ai.antigem.theme.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import java.io.File
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import ai.antigem.domain.model.Conversation
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.dsMaterialHasBackdrop
import androidx.compose.foundation.LocalIndication
import androidx.compose.ui.graphics.Brush


/**
 * Chat top bar: drawer, Agent navigation, workspace selection, context usage and new chat.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ChatTopBar(
    viewModel: ChatViewModel,
    drawerState: DrawerState,
    currentConv: Conversation?,
    conversations: List<Conversation>,
    messages: List<ChatMessage>,
    isPaseoChat: Boolean,
    paseoDraft: Boolean,
    boundPaseoWorkspace: ai.antigem.data.agent.paseo.PaseoWorkspace?,
    defaultPaseoWorkspace: ai.antigem.data.agent.paseo.PaseoWorkspace?,
    conversationDirectory: String,
    usesAppProject: Boolean,
    cloudProjects: List<ai.antigem.data.agent.agy.AgyCloud.CloudProject>,
    agentEntries: List<ai.antigem.ui.agents.AgentStatusEntry>,
    systemConnectionState: ai.antigem.data.remote.SystemConnectionState,
    isLocalToolsInstalled: Boolean,
    onSaveCurrentScroll: () -> Unit,
    conversationBackStack: List<String>,
    onClearConversationBackStack: () -> Unit,
    onNavigateBackConversation: () -> Unit,
    onOpenProjectPicker: () -> Unit,
    onOpenPaseoWorkspaceDialog: () -> Unit,
    onOpenChatTelemetry: () -> Unit,
    sessionStatsOpen: Boolean,
    onDismissSessionStats: () -> Unit,
    focusTelemetryMessage: ChatMessage? = null,
    onViewRawPayload: ((String) -> Unit)? = null,
    showTopContext: Boolean = false,
    longPressOpensModel: Boolean = false,
    onOpenModelPicker: () -> Unit = {},
    contextState: ContextWindowState = ContextWindowState.EMPTY,
    sessionUsage: SessionUsageSummary = SessionUsageSummary.EMPTY,
    reportedUsage: ai.antigem.domain.model.ReportedTokenUsage? = null,
    onOpenNativeReview: (() -> Unit)? = null,
    onOpenNativeTerminals: (() -> Unit)? = null,
    onOpenLocalServerOutput: () -> Unit,
    enabledAgents: Set<ai.antigem.domain.model.AgentKind> = emptySet(),
    newChatAgent: ai.antigem.domain.model.AgentKind = ai.antigem.domain.model.AgentKind.AGY,
    onPickAgent: (ai.antigem.domain.model.AgentKind) -> Unit = {},
    onOpenAcpSettings: (() -> Unit)? = null,
    onCapsuleDragOffsetChange: (Float) -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var recentVisited by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    LaunchedEffect(currentConv?.id) {
        currentConv?.id?.takeIf { it.isNotBlank() && !it.startsWith("paseo-draft:") }?.let { id ->
            recentVisited = ArrayList((listOf(id) + recentVisited.filterNot { it == id }).take(20))
        }
    }
        val isDark = isAppInDarkTheme()
        val topControlBase = dsElevatedFloatingSurfaceColor()
        val topControlGlass = dsMaterialHasBackdrop()
        val topControlFill = if (topControlGlass) Color.Transparent else dsMaterialCardColor(topControlBase)
        val topControlBorder = BorderStroke(AntiGemDesign.borders.hairline, MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.12f else 0.08f))
        val topControlShadow = if (isDark) 6.dp else 8.dp
        DsWorkspaceTopBar(
            expandedHeight = 60.dp,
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
                        ai.antigem.data.agent.agy.AgyCloud.projectName(currentConv?.cloudProjectId) ?: cloudLabel
                    } else if (!convUri.isNullOrBlank()) {
                        val clean = convUri.removePrefix("file://").trimEnd('/')
                        File(clean).name.ifBlank { workspaceLabel }
                    } else {
                        if (isChatStarted) outsideLabel else selectProjectLabel
                    }
                }
                val showStatusDot = isLocalToolsInstalled || AuthPreferences.currentRemoteMode ||
                    systemConnectionState.status != ai.antigem.data.remote.SystemStatus.OFFLINE
                var statusMenuOpen by remember { mutableStateOf(false) }

                remember(context) { ai.antigem.data.preferences.ChatNavStylePrefs.ensureInit(context) }
                val navStyle by ai.antigem.data.preferences.ChatNavStylePrefs.style.collectAsState()
                val allAcpProviders by viewModel.acpProviders.collectAsState()
                val dshAcpProvider = remember(allAcpProviders) {
                    allAcpProviders.firstOrNull {
                        it.enabled && !it.usesAgyAccount && nativeAgentForCustomAcp(it) == ai.antigem.domain.model.AgentKind.DSH
                    }
                }
                val promotedAcpAgent = remember(currentConv?.acpProvider, allAcpProviders) {
                    val id = currentConv?.acpProvider?.takeIf { it.isNotBlank() } ?: return@remember null
                    allAcpProviders.firstOrNull { it.id == id }?.let(::nativeAgentForCustomAcp)
                }
                val activeAgent = when {
                    promotedAcpAgent != null -> promotedAcpAgent
                    isPaseoChat -> ai.antigem.data.agent.paseo.paseoAgentKind(currentConv?.paseoProvider) ?: newChatAgent
                    else -> currentConv?.agent ?: newChatAgent
                }
                val orderedAgents = remember(enabledAgents, dshAcpProvider) {
                    listOf(
                        ai.antigem.domain.model.AgentKind.AGY,
                        ai.antigem.domain.model.AgentKind.OPENCODE,
                        ai.antigem.domain.model.AgentKind.CODEX,
                        ai.antigem.domain.model.AgentKind.CLAUDE,
                        ai.antigem.domain.model.AgentKind.DSH,
                    ).filter {
                        it in enabledAgents || (it == ai.antigem.domain.model.AgentKind.DSH && dshAcpProvider != null)
                    }
                }
                val enabledCustomAcp = remember(allAcpProviders) {
                    allAcpProviders.filter { it.enabled && !it.usesAgyAccount && nativeAgentForCustomAcp(it) == null }
                }
                val activeCustomAcp = remember(currentConv?.acpProvider, enabledCustomAcp) {
                    val id = currentConv?.acpProvider?.takeIf { it.isNotBlank() } ?: return@remember null
                    enabledCustomAcp.firstOrNull { it.id == id }
                }
                val activeKey = activeAgent.name
                val activeAgentLabel = when {
                    activeCustomAcp != null -> activeCustomAcp.name
                    isPaseoChat && ai.antigem.data.agent.paseo.paseoAgentKind(currentConv?.paseoProvider) == null -> "Paseo"
                    else -> when (activeAgent) {
                        ai.antigem.domain.model.AgentKind.AGY -> "AGY"
                        ai.antigem.domain.model.AgentKind.OPENCODE -> "OpenCode"
                        ai.antigem.domain.model.AgentKind.CODEX -> "Codex"
                        ai.antigem.domain.model.AgentKind.CLAUDE -> "Claude"
                        ai.antigem.domain.model.AgentKind.DSH -> "DSH"
                    }
                }
                var showAgentDropdown by remember { mutableStateOf(false) }
                var showWorkspaceDropdown by remember { mutableStateOf(false) }
                var capsuleExpanded by remember { mutableStateOf(false) }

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
                    if (agent == ai.antigem.domain.model.AgentKind.DSH && agent !in enabledAgents && dshAcpProvider != null) {
                        if (dshAcpProvider.id != currentConv?.acpProvider) {
                            if (isChatStarted) {
                                onSaveCurrentScroll()
                                onClearConversationBackStack()
                            }
                            viewModel.startNewAcpChat(dshAcpProvider)
                        }
                    } else if (agent != activeAgent || isPaseoChat || activeCustomAcp != null || promotedAcpAgent != null) {
                        if (isChatStarted || activeCustomAcp != null || promotedAcpAgent != null) {
                            onSaveCurrentScroll()
                            onClearConversationBackStack()
                        }
                        // One owner transition via the ViewModel, even for an empty DSH session.
                        onPickAgent(agent)
                    }
                }
                val handlePickCustomAcp: (ai.antigem.data.agent.acp.AcpProvider) -> Unit = { provider ->
                    if (provider.id != activeCustomAcp?.id) {
                        if (isChatStarted) {
                            onSaveCurrentScroll()
                            onClearConversationBackStack()
                        }
                        viewModel.startNewAcpChat(provider)
                    }
                }

                // A stable shared anchor for every session-statistics entry and navigation style.
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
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
                                ai.antigem.domain.model.AgentKind.DSH -> "DSH"
                            }
                            DsSegmentOption(value = agent.name, label = label, contentDescription = when (agent) {
                                ai.antigem.domain.model.AgentKind.CLAUDE -> "Claude Code"
                                ai.antigem.domain.model.AgentKind.AGY -> "Antigravity"
                                ai.antigem.domain.model.AgentKind.DSH -> "DSH"
                                else -> label
                            })
                        }
                    }
                    val capsuleTextStyle = MaterialTheme.typography.labelMedium.copy(
                        fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold
                    )
                    val capsuleMeasurer = rememberTextMeasurer()
                    val capsuleDensity = LocalDensity.current
                    val canExpandCapsule = agentOptions.size > 1
                    val latestTelemetry by rememberUpdatedState(onOpenChatTelemetry)
                    BoxWithConstraints(
                        modifier = Modifier.fillMaxWidth().then(
                            if (longPressOpensModel && canExpandCapsule) Modifier.pointerInput(Unit) {
                                // Observe the stable parent across AnimatedContent replacement. The first
                                // tap expands immediately; only a matching second tap opens telemetry.
                                var previousUpTime = -1L
                                var previousUpPosition = Offset.Zero
                                awaitEachGesture {
                                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                    val elapsed = down.uptimeMillis - previousUpTime
                                    val secondTap = capsuleExpanded && previousUpTime >= 0L &&
                                        elapsed in viewConfiguration.doubleTapMinTimeMillis..viewConfiguration.doubleTapTimeoutMillis &&
                                        (down.position - previousUpPosition).getDistance() <= viewConfiguration.touchSlop
                                    previousUpTime = -1L
                                    val wasCollapsed = !capsuleExpanded
                                    if (secondTap) down.consume()
                                    val up = waitForUpOrCancellation(pass = PointerEventPass.Initial)
                                    if (up != null) {
                                        if (secondTap) {
                                            up.consume()
                                            if ((up.position - down.position).getDistance() <= viewConfiguration.touchSlop) {
                                                capsuleExpanded = false
                                                latestTelemetry()
                                            }
                                        } else if (wasCollapsed) {
                                            previousUpTime = up.uptimeMillis
                                            previousUpPosition = up.position
                                        }
                                    }
                                }
                            } else Modifier
                        ),
                        contentAlignment = Alignment.Center
                    ) {
                        // Measure each enabled label, rather than allocating four fixed-size cells.
                        // Shrink padding first; only very narrow floating windows use brand marks.
                        val inset = DsSlidingSelectorSize.Compact.inset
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
                        if (enabledCustomAcp.isNotEmpty()) {
                            TopBarAgentDropdownPopover(
                                expanded = showAgentDropdown,
                                agents = orderedAgents,
                                selectedAgent = activeAgent,
                                onSelect = handlePickAgent,
                                customAcpProviders = enabledCustomAcp,
                                selectedCustomAcpId = activeCustomAcp?.id,
                                onSelectCustomAcp = handlePickCustomAcp,
                                onOpenAcpSettings = onOpenAcpSettings,
                                onDismiss = { showAgentDropdown = false }
                            )
                        }
                        DsTopBarCapsuleSurface(
                            color = topControlFill,
                            border = topControlBorder,
                            shadowElevation = topControlShadow,
                            backdropBase = topControlBase
                        ) {
                            AnimatedContent(
                                targetState = capsuleExpanded && canExpandCapsule,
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
                                        selected = activeKey,
                                        onSelect = { key -> handlePickAgent(ai.antigem.domain.model.AgentKind.valueOf(key)) },
                                        onSelectionSettled = { capsuleExpanded = false },
                                        equalWidth = false,
                                        shape = CircleShape,
                                        indicatorCornerRadius = AntiGemDesign.radii.pill,
                                        style = DsSlidingSelectorStyle.HighContrast,
                                        containerColor = Color.Transparent,
                                        border = null,
                                        unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                        size = DsSlidingSelectorSize.Compact,
                                        itemSpacing = 2.dp,
                                        itemContentPadding = PaddingValues(vertical = DsSlidingSelectorSize.Compact.verticalPadding),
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
                                                ai.antigem.ui.components.AgentBrandLogo(agent = ai.antigem.domain.model.AgentKind.valueOf(option.value), size = ai.antigem.ui.components.BrandLogoSizes.Title,
                                                    tone = ai.antigem.ui.components.BrandLogoTone.BrandColor, tint = contentColor)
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
                                                indication = LocalIndication.current,
                                                role = Role.Button,
                                                onLongClickLabel = stringResource(if (longPressOpensModel) R.string.agclio_capsule_action_model else R.string.agclio_context_long_press),
                                                onLongClick = {
                                                    if (longPressOpensModel) {
                                                        onDismissSessionStats()
                                                        onOpenModelPicker()
                                                    } else {
                                                        onOpenChatTelemetry()
                                                    }
                                                },
                                                onDoubleClick = if (longPressOpensModel && !canExpandCapsule) onOpenChatTelemetry else null,
                                                onClick = {
                                                    if (enabledCustomAcp.isNotEmpty()) {
                                                        showAgentDropdown = true
                                                    } else if (canExpandCapsule) {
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
                                        if (activeCustomAcp != null) {
                                            ai.antigem.ui.components.AcpAgentIcon(
                                                registryId = activeCustomAcp.registryId,
                                                name = activeCustomAcp.name,
                                                iconUrl = activeCustomAcp.iconUrl,
                                                containerSize = ai.antigem.ui.components.BrandLogoSizes.Capsule,
                                                iconSize = 13.dp
                                            )
                                        } else if (!isPaseoChat || ai.antigem.data.agent.paseo.paseoAgentKind(currentConv?.paseoProvider) != null) {
                                            ai.antigem.ui.components.AgentBrandLogo(
                                                agent = activeAgent,
                                                size = ai.antigem.ui.components.BrandLogoSizes.Capsule,
                                                tone = ai.antigem.ui.components.BrandLogoTone.BrandColor
                                            )
                                        } else {
                                            ai.antigem.ui.components.BrandLogo(
                                                spec = ai.antigem.ui.components.BrandMarks.PASEO,
                                                size = ai.antigem.ui.components.BrandLogoSizes.Capsule,
                                                tone = ai.antigem.ui.components.BrandLogoTone.BrandColor
                                            )
                                        }
                                        Text(
                                            text = activeAgentLabel,
                                            fontSize = 15.5.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1
                                        )
                                    }
                                }
                            }
                        }
                        }
                    }
                } else if (navStyle == ai.antigem.data.preferences.ChatNavStyle.GESTURE_SWIPE_CAPSULE) {
                    // 方案三（C1）：纯净方向感知叠片胶囊 + 首次轻推引导 + 页面视差联动
                    val reducedMotion = AntiGemDesign.reducedMotion
                    val haptic = LocalHapticFeedback.current
                    val density = LocalDensity.current
                    val canSwipe = orderedAgents.size > 1
                    val activeIdx = remember(orderedAgents, activeAgent) {
                        orderedAgents.indexOf(activeAgent).coerceAtLeast(0)
                    }
                    val hasLeftPeek = canSwipe && activeIdx > 0
                    val hasRightPeek = canSwipe && activeIdx < orderedAgents.lastIndex
                    val switchThresholdPx = with(density) { 36.dp.toPx() }
                    val maxDragPx = with(density) { 78.dp.toPx() }
                    val peekOffsetPx = with(density) { 6.5.dp.toPx() }

                    var rawDragPx by remember { mutableFloatStateOf(0f) }
                    var isDragging by remember { mutableStateOf(false) }
                    var crossedThreshold by remember { mutableStateOf(false) }
                    var lastSwipeDir by remember { mutableIntStateOf(1) }

                    // 首次进入且存在多个可用 Agent 时，播放一次轻微横向回弹轻推以提示可左右滑动切换
                    val nudgeOffsetPx = remember { Animatable(0f) }
                    LaunchedEffect(canSwipe, reducedMotion, isDragging) {
                        if (!canSwipe || reducedMotion || isDragging) {
                            nudgeOffsetPx.snapTo(0f)
                            return@LaunchedEffect
                        }
                        val prefs = context.getSharedPreferences("agclio_ui_hints", Context.MODE_PRIVATE)
                        if (prefs.getBoolean("seen_topbar_swipe_nudge", false)) return@LaunchedEffect
                        delay(AppMotion.Durations.CAPSULE_SWIPE_HINT_DELAY)
                        if (isDragging) return@LaunchedEffect
                        prefs.edit().putBoolean("seen_topbar_swipe_nudge", true).apply()
                        val firstDir = if (hasRightPeek) -1f else 1f
                        val nudgePx = with(density) { 10.dp.toPx() }
                        AppMotion.nudgeTopBarCapsule(nudgeOffsetPx, firstDir * nudgePx)
                    }

                    DisposableEffect(Unit) {
                        onDispose { onCapsuleDragOffsetChange(0f) }
                    }

                    val capsuleSpecularBrush = remember(isDark, isDragging, crossedThreshold) {
                        if (isDark) {
                            val topAlpha = when {
                                crossedThreshold -> 0.34f
                                isDragging -> 0.26f
                                else -> 0.20f
                            }
                            Brush.verticalGradient(
                                0f to Color.White.copy(alpha = topAlpha),
                                0.55f to Color.White.copy(alpha = 0.09f),
                                1f to Color.White.copy(alpha = 0.04f)
                            )
                        } else {
                            val topAlpha = when {
                                crossedThreshold -> 0.22f
                                isDragging -> 0.17f
                                else -> 0.13f
                            }
                            Brush.verticalGradient(
                                0f to Color.Black.copy(alpha = topAlpha),
                                1f to Color.Black.copy(alpha = 0.05f)
                            )
                        }
                    }
                    val displayOffsetPx by animateFloatAsState(
                        targetValue = if (isDragging) rawDragPx else 0f,
                        animationSpec = if (isDragging || reducedMotion) {
                            androidx.compose.animation.core.snap()
                        } else {
                            AppMotion.Springs.snappy()
                        },
                        label = "swipe_capsule_offset"
                    )
                    val leftPeekProgress by animateFloatAsState(
                        targetValue = if (hasLeftPeek) 1f else 0f,
                        animationSpec = if (reducedMotion) androidx.compose.animation.core.snap() else AppMotion.Springs.snappy(),
                        label = "swipe_capsule_left_peek"
                    )
                    val rightPeekProgress by animateFloatAsState(
                        targetValue = if (hasRightPeek) 1f else 0f,
                        animationSpec = if (reducedMotion) androidx.compose.animation.core.snap() else AppMotion.Springs.snappy(),
                        label = "swipe_capsule_right_peek"
                    )

                    val peekFill = dsMaterialCardColor(topControlBase).copy(alpha = if (isDark) 0.52f else 0.62f)
                    val peekBorder = BorderStroke(
                        AntiGemDesign.borders.hairline,
                        MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDark) 0.36f else 0.30f)
                    )

                    val latestPickAgent by rememberUpdatedState(handlePickAgent)
                    val latestDragCallback by rememberUpdatedState(onCapsuleDragOffsetChange)
                    val interaction = remember { MutableInteractionSource() }

                    Box(contentAlignment = Alignment.Center) {
                        Box(contentAlignment = Alignment.Center) {
                            if (leftPeekProgress > 0.01f) {
                                DsTopBarCapsuleSurface(
                                    color = peekFill,
                                    border = peekBorder,
                                    modifier = Modifier
                                        .matchParentSize()
                                        .graphicsLayer {
                                            translationX = -peekOffsetPx * leftPeekProgress + displayOffsetPx * 0.16f + nudgeOffsetPx.value * 0.18f
                                            scaleY = 0.80f
                                            alpha = leftPeekProgress
                                        }
                                ) {}
                            }
                            if (rightPeekProgress > 0.01f) {
                                DsTopBarCapsuleSurface(
                                    color = peekFill,
                                    border = peekBorder,
                                    modifier = Modifier
                                        .matchParentSize()
                                        .graphicsLayer {
                                            translationX = peekOffsetPx * rightPeekProgress + displayOffsetPx * 0.16f + nudgeOffsetPx.value * 0.18f
                                            scaleY = 0.80f
                                            alpha = rightPeekProgress
                                        }
                                ) {}
                            }
                            DsTopBarCapsuleSurface(
                                color = topControlFill,
                                border = if (isDragging) BorderStroke(AntiGemDesign.borders.thin, capsuleSpecularBrush) else topControlBorder,
                                shadowElevation = topControlShadow,
                                backdropBase = topControlBase,
                                modifier = Modifier
                                    .graphicsLayer {
                                        translationX = displayOffsetPx * 0.42f + nudgeOffsetPx.value
                                        val s = if (isDragging) 1.035f else 1f
                                        scaleX = s
                                        scaleY = s
                                    }
                                    .then(
                                        if (canSwipe) {
                                            Modifier.pointerInput(orderedAgents, activeAgent) {
                                                detectHorizontalDragGestures(
                                                    onDragStart = {
                                                        isDragging = true
                                                        rawDragPx = 0f
                                                        crossedThreshold = false
                                                    },
                                                    onDragCancel = {
                                                        isDragging = false
                                                        rawDragPx = 0f
                                                        crossedThreshold = false
                                                        latestDragCallback(0f)
                                                    },
                                                    onDragEnd = {
                                                        val finalDrag = rawDragPx
                                                        val idx = orderedAgents.indexOf(activeAgent).coerceAtLeast(0)
                                                        if (finalDrag <= -switchThresholdPx) {
                                                            lastSwipeDir = 1
                                                            val next = orderedAgents[(idx + 1) % orderedAgents.size]
                                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                            latestPickAgent(next)
                                                        } else if (finalDrag >= switchThresholdPx) {
                                                            lastSwipeDir = -1
                                                            val prev = orderedAgents[(idx - 1 + orderedAgents.size) % orderedAgents.size]
                                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                            latestPickAgent(prev)
                                                        }
                                                        isDragging = false
                                                        rawDragPx = 0f
                                                        crossedThreshold = false
                                                        latestDragCallback(0f)
                                                    },
                                                    onHorizontalDrag = { change, dragAmount ->
                                                        change.consume()
                                                        val nextOffset = (rawDragPx + dragAmount * 0.68f)
                                                            .coerceIn(-maxDragPx, maxDragPx)
                                                        rawDragPx = nextOffset
                                                        latestDragCallback(nextOffset)
                                                        val nowCrossed = abs(nextOffset) >= switchThresholdPx
                                                        if (nowCrossed && !crossedThreshold) {
                                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                        }
                                                        crossedThreshold = nowCrossed
                                                    }
                                                )
                                            }
                                        } else {
                                            Modifier
                                        }
                                    )
                            ) {
                                Row(
                                    modifier = Modifier
                                        .height(40.dp)
                                        .pressScaleFeedback(interaction)
                                        .then(if (showTopContext) Modifier.capsuleContextProgress(contextState) else Modifier)
                                        .clip(CircleShape)
                                        .combinedClickable(
                                            interactionSource = interaction,
                                            indication = LocalIndication.current,
                                            role = Role.Button,
                                            onLongClickLabel = stringResource(if (longPressOpensModel) R.string.agclio_capsule_action_model else R.string.agclio_context_long_press),
                                            onLongClick = {
                                                if (longPressOpensModel) {
                                                    onDismissSessionStats()
                                                    onOpenModelPicker()
                                                } else {
                                                    onOpenChatTelemetry()
                                                }
                                            },
                                            onDoubleClick = if (longPressOpensModel) onOpenChatTelemetry else null,
                                            onClick = {
                                                if (orderedAgents.isNotEmpty()) {
                                                    showAgentDropdown = true
                                                } else if (showStatusDot) {
                                                    statusMenuOpen = true
                                                }
                                            }
                                        )
                                        .padding(horizontal = 16.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(7.dp)
                                ) {
                                    AnimatedContent(
                                        targetState = activeAgent to activeAgentLabel,
                                        transitionSpec = {
                                            if (reducedMotion) {
                                                fadeIn(tween(AppMotion.Durations.MICRO)) togetherWith fadeOut(tween(AppMotion.Durations.MICRO))
                                            } else {
                                                val dir = lastSwipeDir
                                                (slideInHorizontally(tween(AppMotion.Durations.NORMAL)) { w -> (w * 0.45f * dir).toInt() } +
                                                    fadeIn(tween(AppMotion.Durations.NORMAL))) togetherWith
                                                    (slideOutHorizontally(tween(AppMotion.Durations.FAST)) { w -> (-w * 0.45f * dir).toInt() } +
                                                        fadeOut(tween(AppMotion.Durations.FAST)))
                                            }
                                        },
                                        label = "swipe_capsule_agent_label"
                                    ) { (agent, label) ->
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(7.dp)
                                        ) {
                                            val customForLabel = activeCustomAcp?.takeIf { it.name == label }
                                            if (customForLabel != null) {
                                                ai.antigem.ui.components.AcpAgentIcon(
                                                    registryId = customForLabel.registryId,
                                                    name = customForLabel.name,
                                                    iconUrl = customForLabel.iconUrl,
                                                    containerSize = ai.antigem.ui.components.BrandLogoSizes.Capsule,
                                                    iconSize = 13.dp
                                                )
                                            } else if (!isPaseoChat || ai.antigem.data.agent.paseo.paseoAgentKind(currentConv?.paseoProvider) != null) {
                                                ai.antigem.ui.components.AgentBrandLogo(
                                                    agent = agent,
                                                    size = ai.antigem.ui.components.BrandLogoSizes.Capsule,
                                                    tone = ai.antigem.ui.components.BrandLogoTone.BrandColor
                                                )
                                            } else {
                                                ai.antigem.ui.components.BrandLogo(
                                                    spec = ai.antigem.ui.components.BrandMarks.PASEO,
                                                    size = ai.antigem.ui.components.BrandLogoSizes.Capsule,
                                                    tone = ai.antigem.ui.components.BrandLogoTone.BrandColor
                                                )
                                            }
                                            Text(
                                                text = label,
                                                fontSize = 15.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                color = MaterialTheme.colorScheme.onSurface,
                                                maxLines = 1
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        TopBarAgentDropdownPopover(
                            expanded = showAgentDropdown,
                            agents = orderedAgents,
                            selectedAgent = activeAgent,
                            onSelect = handlePickAgent,
                            customAcpProviders = enabledCustomAcp,
                            selectedCustomAcpId = activeCustomAcp?.id,
                            onSelectCustomAcp = handlePickCustomAcp,
                            onOpenAcpSettings = onOpenAcpSettings,
                            onDismiss = { showAgentDropdown = false }
                        )
                    }
                } else {
                    // 方案一：单行悬浮导航（居中 CLI 名称下拉 + 工作区下拉）
                    Box {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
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
                                                showAgentDropdown = true
                                            } else if (showStatusDot) {
                                                statusMenuOpen = true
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
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text(
                                        text = displayedProjectName,
                                        fontSize = 14.sp,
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
                                        if (!viewModel.selectChatWorkspace(ProjectItem(name = File(path).name.ifBlank { path }, path = path))) {
                                            showWorkspaceDropdown = true
                                        }
                                    },
                                    onOpenFullPicker = {
                                        if (isPaseoChat && !paseoDraft) onOpenPaseoWorkspaceDialog() else onOpenProjectPicker()
                                    },
                                    onDismiss = { showWorkspaceDropdown = false }
                                )
                                ai.antigem.ui.agents.AgentStatusMenu(
                                    entries = agentEntries,
                                    expanded = statusMenuOpen,
                                    onDismiss = { statusMenuOpen = false },
                                    onOpenServerLogs = { onOpenLocalServerOutput() },
                                    onRestartServer = { ai.antigem.data.local.LocalServerManager.restartServer(context) }
                                )
                            }
                        }
                        // Anchor the Agent menu below the whole title area so it does not cover the workspace trigger.
                        TopBarAgentDropdownPopover(
                            expanded = showAgentDropdown,
                            agents = orderedAgents,
                            selectedAgent = activeAgent,
                            onSelect = handlePickAgent,
                            customAcpProviders = enabledCustomAcp,
                            selectedCustomAcpId = activeCustomAcp?.id,
                            onSelectCustomAcp = handlePickCustomAcp,
                            onOpenAcpSettings = onOpenAcpSettings,
                            onDismiss = { showAgentDropdown = false }
                        )
                    }
                }
                    if (sessionStatsOpen) {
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

                        ai.antigem.ui.designsystem.DsContentDialog(onDismiss = onDismissSessionStats) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .verticalScroll(rememberScrollState())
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
                                                    text = if (contextState.isCompacting) "正在压缩上下文…" else "压缩上下文 (/compact)",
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
                }
            },
            navigationIcon = {
                RecentConversationPopup(
                    conversations = conversations,
                    currentId = currentConv?.id,
                    visitedIds = recentVisited,
                    onSelect = { id ->
                        if (id != currentConv?.id) {
                            onSaveCurrentScroll()
                            onClearConversationBackStack()
                            viewModel.selectConversation(id)
                        }
                    }
                ) { openRecent ->
                    DsCircleIconButton(
                        icon = if (conversationBackStack.isNotEmpty()) DsRoundedIcons.Back else DsRoundedIcons.Menu,
                        contentDescription = if (conversationBackStack.isNotEmpty()) {
                            stringResource(R.string.agent_approval_panel_back)
                        } else {
                            stringResource(R.string.chat_screen_open_drawer)
                        },
                        onClick = {
                            if (conversationBackStack.isNotEmpty()) onNavigateBackConversation()
                            else scope.launch { drawerState.open() }
                        },
                        modifier = Modifier.padding(start = 12.dp, end = 6.dp),
                        containerColor = topControlBase,
                        border = topControlBorder,
                        shadowElevation = topControlShadow,
                        separatedSurface = true,
                        onLongClick = openRecent,
                        longClickLabel = stringResource(R.string.agclio_gesture_recent)
                    )
                }
            },
            actions = {
                Row(
                    modifier = Modifier.padding(end = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    DsCircleIconButton(
                        icon = DsRoundedIcons.Add,
                        contentDescription = stringResource(R.string.chat_screen_new_chat),
                        onClick = {
                            onSaveCurrentScroll()
                            onClearConversationBackStack()
                            viewModel.startNewChat()
                        },
                        containerColor = topControlBase,
                        border = topControlBorder,
                        shadowElevation = topControlShadow,
                        separatedSurface = true,
                        contentColor = MaterialTheme.colorScheme.onSurface
                    )

                }
            },
            containerColor = Color.Transparent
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
private fun TopBarAgentDropdownPopover(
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
    var acpExpanded by remember(expanded, customAcpProviders.size) {
        mutableStateOf(customAcpProviders.size <= 4)
    }
    TopBarDropdownPopup(expanded, onDismiss) { interactive, closeWithAction ->
        agents.forEach { agent ->
            val isSelected = selectedCustomAcpId == null && agent == selectedAgent
            val label = when (agent) {
                ai.antigem.domain.model.AgentKind.AGY -> "AGY"
                ai.antigem.domain.model.AgentKind.OPENCODE -> "OpenCode"
                ai.antigem.domain.model.AgentKind.CODEX -> "Codex"
                ai.antigem.domain.model.AgentKind.CLAUDE -> "Claude"
                ai.antigem.domain.model.AgentKind.DSH -> "DSH"
            }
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
            if (customAcpProviders.size > 4) {
                DsActionItem(
                    text = {
                        Text(
                            "ACP 智能体 (${customAcpProviders.size})",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    onClick = { acpExpanded = !acpExpanded },
                    enabled = interactive,
                    leadingIcon = {
                        Icon(DsRoundedIcons.Hub, null, modifier = Modifier.size(DsRoundedIcons.popoverSize))
                    },
                    trailingIcon = {
                        Icon(
                            imageVector = if (acpExpanded) DsRoundedIcons.Up else DsRoundedIcons.Down,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                    },
                )
            }
            if (acpExpanded) {
                Column(
                    modifier = Modifier
                        .heightIn(max = 260.dp)
                        .verticalScroll(rememberScrollState())
                ) {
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
            } else {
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

private fun nativeAgentForCustomAcp(provider: ai.antigem.data.agent.acp.AcpProvider): ai.antigem.domain.model.AgentKind? {
    val registry = provider.registryId.orEmpty().trim().lowercase()
    val id = provider.id.trim().lowercase()
    val cmd = provider.command.firstOrNull()?.substringAfterLast('/')?.trim()?.lowercase().orEmpty()
    return when {
        registry == "deepseek-harness" || id == "dsh" || cmd == "dsh" ->
            ai.antigem.domain.model.AgentKind.DSH
        else -> null
    }
}

internal fun agentAmbientGlowColor(agent: ai.antigem.domain.model.AgentKind): Color = when (agent) {
    ai.antigem.domain.model.AgentKind.AGY -> Color(0xFF2DD4BF)
    ai.antigem.domain.model.AgentKind.CODEX -> Color(0xFF767EFF)
    ai.antigem.domain.model.AgentKind.CLAUDE -> Color(0xFFF5A623)
    ai.antigem.domain.model.AgentKind.OPENCODE -> Color(0xFFB86CFF)
    ai.antigem.domain.model.AgentKind.DSH -> Color(0xFF5C85FF)
}

/** Perceptual luminance compensation so cooler blue/violet glows feel as luminous as teal/amber in dark mode. */
internal fun agentAmbientGlowGain(agent: ai.antigem.domain.model.AgentKind): Float = when (agent) {
    ai.antigem.domain.model.AgentKind.DSH -> 1.22f
    ai.antigem.domain.model.AgentKind.CODEX -> 1.18f
    ai.antigem.domain.model.AgentKind.OPENCODE -> 1.15f
    ai.antigem.domain.model.AgentKind.CLAUDE -> 1.00f
    ai.antigem.domain.model.AgentKind.AGY -> 0.96f
}
