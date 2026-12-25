package ai.antigem.ui.components

import ai.antigem.theme.DsPopupTriggerState
import ai.antigem.theme.isPopupTriggerVisuallyOpen
import ai.antigem.ui.designsystem.dsDockCollapseLowerLayer
import ai.antigem.ui.designsystem.dsFloatingControlElevation
import ai.antigem.ui.designsystem.dsMaterialCardColor
import ai.antigem.ui.designsystem.dsMaterialHasBackdrop
import ai.antigem.ui.designsystem.dsReadableFloatingBackground
import ai.antigem.theme.dsJellyPopupRebound
import ai.antigem.ui.designsystem.dsReportButtonAnchor
import androidx.compose.ui.unit.IntRect

import ai.antigem.ui.designsystem.DsProgressRing
import ai.antigem.ui.designsystem.DsProgress
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsLoadingRow

import ai.antigem.core.resources.R
import ai.antigem.domain.model.AgentRunPhase
import androidx.compose.ui.res.stringResource
import androidx.compose.animation.animateColorAsState
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.onClick
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.dsHighContrastFill
import ai.antigem.ui.designsystem.dsOnHighContrastFill
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.horizontalScroll
import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import ai.antigem.ui.designsystem.DsSquircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ImageNotSupported
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.zIndex
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import kotlinx.coroutines.launch
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.ModelQuota
import ai.antigem.theme.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** Measured composer surface width, provided to the chat's modal model picker. */
val LocalChatComposerWidth = compositionLocalOf<Dp?> { null }

// Keep the Markdown paragraph boundary in the draft while showing just one
// empty typing line after a quote. Ordinary text and intentional extra lines are unchanged.
internal fun compactQuoteSeparatorIndex(text: CharSequence): Int? {
    if (text.length < 4 || !text.endsWith("\n\n")) return null
    val quoteEnd = text.length - 2
    val quoteStart = text.lastIndexOf('\n', quoteEnd - 1) + 1
    if (quoteStart + 1 >= quoteEnd || text[quoteStart] != '>' || text[quoteStart + 1] != ' ') return null
    return quoteEnd
}

/**
 * Claude Android style unified input bar:
 * - Single rounded container enclosing the text field, attachments, [+] button, model selector, and send/stop button.
 */
@Composable
fun ChatInputBar(
    selectedModel: AiModel,
    quota: ModelQuota?,
    /** The typed text; the keyboard edits it directly, so typing never waits on the screen redrawing. */
    textFieldState: TextFieldState,
    onOpenModelSelector: () -> Unit,
    isStreaming: Boolean,
    isBackgroundActive: Boolean = false,
    onSendMessage: (String) -> Unit,
    onStopStreaming: () -> Unit,
    attachments: List<ChatAttachment> = emptyList(),
    isUploadingAttachment: Boolean = false,
    /** Files being copied to the agent's machine: attachment id → 0..1. */
    attachmentProgress: Map<String, Float> = emptyMap(),
    onRemoveAttachment: (String) -> Unit = {},
    onAttachClick: () -> Unit = {},
    isOnline: Boolean = true,
    isAuth: Boolean = true,
    /** Shown when sending is blocked because [isOnline] is false. */
    offlineMessage: String = stringResource(R.string.main_ui_server_is_offline_start_the_server_to),
    onAuthBlockedAction: (() -> Unit)? = null,
    onOfflineBlockedAction: (() -> Unit)? = null,
    focusRequester: FocusRequester = remember { FocusRequester() },
    /** Messages sent while the agent was working, waiting to be delivered (card above the box). */
    queuedMessages: List<ai.antigem.domain.model.QueuedMessage> = emptyList(),
    onSendQueuedNow: (String) -> Unit = {},
    onDeleteQueued: (String) -> Unit = {},
    showModelSelector: Boolean = true,
    modelAgent: ai.antigem.domain.model.AgentKind = ai.antigem.domain.model.AgentKind.AGY,
    isAttachmentMenuOpen: Boolean = false,
    isModelMenuOpen: Boolean = false,
    attachmentMenuTrigger: DsPopupTriggerState? = null,
    modelMenuTrigger: DsPopupTriggerState? = null,
    contextState: ai.antigem.domain.model.ContextWindowState? = null,
    onOpenContextDetails: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    showStopWhileSending: Boolean = false,
    onComposerWidthChanged: ((Int) -> Unit)? = null,
    composerActions: (@Composable () -> Unit)? = null,
    contextAtTop: Boolean = false,
    workspaceAction: (@Composable () -> Unit)? = null,
    workspaceStatusOverhang: Boolean = false,
    showAttachmentButton: Boolean = true,
    allowQueueWhileStreaming: Boolean = true,
    onAttachmentAnchorChanged: ((IntRect) -> Unit)? = null,
    onModelAnchorChanged: ((IntRect) -> Unit)? = null,
    onQuickModelDragStart: (() -> Unit)? = null,
    onQuickModelDragMove: ((Offset) -> Unit)? = null,
    onQuickModelDragEnd: ((Boolean) -> Unit)? = null,
    onComposerBoundsChanged: ((IntRect) -> Unit)? = null,
    workspaceCapsuleVisible: Boolean = true,
    workspaceStatus: (@Composable () -> Unit)? = null,
    scrollCollapseComposer: Boolean = false,
    collapsedStatusPhase: AgentRunPhase? = null,
    collapsedStatusMeta: String? = null,
    onExpandComposer: (() -> Unit)? = null,
    isDictating: Boolean = false,
    onToggleDictation: (() -> Unit)? = null,
    onStartVoiceMode: (() -> Unit)? = null,
    swipeQuote: ChatComposerSwipeQuote? = null,
    onUpdateSwipeQuote: ((ChatComposerSwipeQuote) -> Unit)? = null,
) {
    val context = LocalContext.current
    val isDark = isAppInDarkTheme()

    // derived, so the bar redraws only when the box turns empty / non-empty, not on every key press
    val hasText by remember(textFieldState) { derivedStateOf { textFieldState.text.isNotBlank() } }
    val canSend = hasText || attachments.isNotEmpty()
    val latestSwipeQuote by rememberUpdatedState(swipeQuote)
    val composerOutput = remember {
        // Keep the transformation identity stable so selecting a quote does not recreate the text field.
        OutputTransformation {
            if (latestSwipeQuote?.hideFrom(this) != true) {
                compactQuoteSeparatorIndex(asCharSequence())?.let { replace(it, it + 1, "") }
            }
        }
    }
    val activeSwipeQuote by remember(swipeQuote, textFieldState) {
        derivedStateOf { swipeQuote?.takeIf { it.matches(textFieldState.text) } }
    }
    // attachments still being prepared or copied must be ready first (they go with the message)
    val attachmentsBusy = isUploadingAttachment || attachmentProgress.isNotEmpty()
    val fileLinkHandler = LocalFileLinkHandler.current
    var previewImageUrl by remember { mutableStateOf<String?>(null) }

    if (previewImageUrl != null) {
        FullScreenImageDialog(
            imageUrl = previewImageUrl!!,
            title = stringResource(R.string.main_ui_attachment_preview),
            onDismiss = { previewImageUrl = null }
        )
    }

    val composerFill = MaterialTheme.colorScheme.surface
    val composerControlFill = MaterialTheme.colorScheme.surfaceVariant
    val composerCapsuleFill = if (dsMaterialHasBackdrop()) {
        dsMaterialCardColor(composerControlFill)
    } else composerControlFill
    val composerInk = MaterialTheme.colorScheme.onSurface

    Column(modifier = modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp)
            ) {
            QueuedMessagesCard(
                messages = queuedMessages,
                onSendNow = onSendQueuedNow,
                onDelete = onDeleteQueued,
                bottomSpacing = 4.dp
            )

            // Compute collapse state before laying out the upper workspace/status row so
            // both workspaceAction and workspaceStatus collapse cleanly with zero floating gap.
            val composerCollapsed = scrollCollapseComposer &&
                !hasText &&
                attachments.isEmpty() &&
                queuedMessages.isEmpty() &&
                !isAttachmentMenuOpen &&
                !isDictating &&
                isOnline &&
                isAuth
            val reducedMotion = AgclioDesign.reducedMotion
            val composerCollapseXState = animateFloatAsState(
                targetValue = if (composerCollapsed) 1f else 0f,
                animationSpec = AppMotion.Springs.dockCollapseX(
                    collapsed = composerCollapsed,
                    reducedMotion = reducedMotion,
                ),
                label = "chat_composer_scroll_collapse_x"
            )
            val composerCollapseYState = animateFloatAsState(
                targetValue = if (composerCollapsed) 1f else 0f,
                animationSpec = AppMotion.Springs.dockCollapseY(
                    collapsed = composerCollapsed,
                    reducedMotion = reducedMotion,
                ),
                label = "chat_composer_scroll_collapse_y"
            )
            val latestComposerCollapsed by rememberUpdatedState(composerCollapsed)
            val showExpandedExecutionStatus by remember {
                derivedStateOf {
                    !latestComposerCollapsed &&
                        composerCollapseYState.value <= ComposerCollapsedCapsuleThreshold
                }
            }

            // Only the optional companion paints its feet over the composer edge.
            val statusLayer = (if (workspaceStatusOverhang) Modifier.zIndex(1f) else Modifier)
                .composerUpperRowCollapse(progress = { composerCollapseYState.value })
            if (workspaceAction != null) {
                val reducedMotion = AgclioDesign.reducedMotion
                Row(
                    modifier = statusLayer
                        .fillMaxWidth()
                        .heightIn(min = 32.dp)
                        .padding(start = 4.dp, end = 4.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Box(
                        Modifier.weight(1f, fill = false)
                            .workspaceCapsuleMotion(workspaceCapsuleVisible && !composerCollapsed, reducedMotion),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        workspaceAction()
                    }
                    if (showExpandedExecutionStatus) workspaceStatus?.let { status ->
                        Spacer(Modifier.width(8.dp))
                        status()
                    }
                }
            } else if (workspaceStatus != null && showExpandedExecutionStatus) {
                Box(
                    statusLayer.fillMaxWidth().padding(start = 4.dp, end = 4.dp, bottom = 6.dp),
                    contentAlignment = Alignment.CenterEnd
                ) { workspaceStatus() }
            }

            activeSwipeQuote?.let {
                SwipeQuoteComposerPreview(
                    quote = it,
                    textFieldState = textFieldState,
                    focusRequester = focusRequester,
                    onUpdateQuote = onUpdateSwipeQuote,
                )
            }

            // Claude-style unified rounded input card (dynamic border glow active only while running)
            remember(context) {
                ai.antigem.data.preferences.ComposerGlowPrefs.init(context)
            }
            val glowConfig by ai.antigem.data.preferences.ComposerGlowPrefs.config.collectAsStateWithLifecycle()
            val showActiveGlow = (isStreaming || isBackgroundActive) && glowConfig.isEnabled
            val composerRadius = AgclioDesign.radii.composer
            val composerShape = remember(composerRadius) { DsSquircleShape(composerRadius) }
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.BottomCenter
            ) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .composerLowerHeightCollapse(
                        progress = { composerCollapseYState.value },
                        collapsedHeightDp = 48.dp
                    )
                    .dsDockCollapseLowerLayer(
                        progress = { composerCollapseYState.value },
                        slideDistanceDp = 96.dp
                    )
                    .dsReportButtonAnchor(onComposerBoundsChanged)
                    .then(if (onComposerWidthChanged != null) Modifier.onSizeChanged {
                        onComposerWidthChanged(it.width)
                    } else Modifier)
                    .dsFloatingControlElevation(shape = composerShape, isDark = isDark)
                    .then(if (contextState != null) Modifier.composerContextBorder(
                        contextState, composerRadius, contextAtTop, showActiveGlow
                    ) else Modifier)
                    .composerActiveBorderGlow(
                        active = showActiveGlow,
                        config = glowConfig,
                        cornerRadius = composerRadius,
                        isDark = isDark
                    )
                    .dsReadableFloatingBackground(composerShape, composerFill, isDark, rim = !showActiveGlow),
                shape = composerShape,
                color = Color.Transparent,
                contentColor = contentColorFor(composerFill),
                shadowElevation = 0.dp,
                tonalElevation = 0.dp,
                border = null
            ) {
                    Box(Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.fillMaxWidth()
                    ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(
                                start = 12.dp,
                                end = 12.dp,
                                top = 8.dp,
                                bottom = 8.dp
                            )
                    ) {
                        // 1. Text Field Area on Top (Foundation BasicTextField avoids M3's forced 56dp minHeight
                        //    while preserving TextFieldState, IME composition, cursor & natural multi-line growth)
                        val placeholderText = stringResource(
                            R.string.chat_input_bar_reply_to,
                            (selectedModel.displayName.split(" ").firstOrNull() ?: "Gemini").toString()
                        )
                        val inputLineHeight = 22.sp
                        val inputLineHeightDp = with(androidx.compose.ui.platform.LocalDensity.current) { inputLineHeight.toDp() }
                        @Suppress("DEPRECATION")
                        val baseInputTextStyle = LocalTextStyle.current.copy(
                            fontSize = 15.5.sp,
                            lineHeight = inputLineHeight,
                            lineHeightStyle = androidx.compose.ui.text.style.LineHeightStyle(
                                alignment = androidx.compose.ui.text.style.LineHeightStyle.Alignment.Center,
                                trim = androidx.compose.ui.text.style.LineHeightStyle.Trim.None
                            ),
                            platformStyle = androidx.compose.ui.text.PlatformTextStyle(includeFontPadding = false)
                        )
                        androidx.compose.foundation.text.BasicTextField(
                            state = textFieldState,
                            outputTransformation = composerOutput,
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(focusRequester)
                                .padding(horizontal = 6.dp, vertical = 8.dp),
                            textStyle = baseInputTextStyle.copy(
                                color = MaterialTheme.colorScheme.onSurface
                            ),
                            cursorBrush = androidx.compose.ui.graphics.SolidColor(composerInk),
                            lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 6),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Default),
                            decorator = { innerTextField ->
                                val showPlaceholder by remember(textFieldState, activeSwipeQuote) {
                                    derivedStateOf {
                                        textFieldState.text.isEmpty() || activeSwipeQuote?.hasNoVisibleText(textFieldState.text) == true
                                    }
                                }
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .defaultMinSize(minHeight = inputLineHeightDp),
                                    contentAlignment = Alignment.CenterStart
                                ) {
                                    if (showPlaceholder) {
                                        Text(
                                            text = placeholderText,
                                            style = baseInputTextStyle.copy(
                                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)
                                            ),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    innerTextField()
                                }
                            }
                        )

                    // 2. Attachments Preview (if any)
                    val attachmentScope = rememberCoroutineScope()
                    DsExpandableContent(expanded = attachments.isNotEmpty() || isUploadingAttachment) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 6.dp, vertical = 4.dp)
                                .horizontalScroll(rememberScrollState()),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (isUploadingAttachment) {
                                Surface(
                                    shape = RoundedCornerShape(AgclioDesign.radii.md),
                                    color = MaterialTheme.colorScheme.background,
                                    border = BorderStroke(AgclioDesign.borders.hairline, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
                                ) {
                                    DsLoadingRow(
                                        label = stringResource(R.string.chat_input_bar_preparing_attachment),
                                        modifier = Modifier.padding(horizontal = AgclioDesign.spacing.sm)
                                    )
                                }
                            }

                            for (att in attachments) {
                                key(att.id) {
                                    ChatInputBarAttachmentChip(
                                        att = att,
                                        copyProgress = attachmentProgress[att.id],
                                        onPreviewImage = { previewImageUrl = it },
                                        onOpenPath = { fileLinkHandler.openAttachmentPath(it) },
                                        onOpenLocal = { attachmentScope.launch { openChatLocalAttachment(context, att) } },
                                        onRemove = { onRemoveAttachment(att.id) },
                                    )
                                }
                            }
                        }
                    }

                    val modelPicker: @Composable () -> Unit = {
                        val haptic = LocalHapticFeedback.current
                        var pillCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
                        var isPressingModel by remember { mutableStateOf(false) }
                        val modelInteraction = remember { MutableInteractionSource() }
                        val modelSurfacePressed by modelInteraction.collectIsPressedAsState()
                        val currentOpenModel by rememberUpdatedState(onOpenModelSelector)
                        val currentDragStart by rememberUpdatedState(onQuickModelDragStart)
                        val currentDragMove by rememberUpdatedState(onQuickModelDragMove)
                        val currentDragEnd by rememberUpdatedState(onQuickModelDragEnd)
                        val quickEnabled = onQuickModelDragStart != null
                        val modelPillModifier = Modifier
                            .dsReportButtonAnchor(onModelAnchorChanged)
                            .dsJellyPopupRebound(expanded = isModelMenuOpen, trigger = modelMenuTrigger)
                            .pressScaleFeedback(pressed = if (quickEnabled) isPressingModel else modelSurfacePressed)
                            .onGloballyPositioned { pillCoords = it }
                            .then(
                                if (!quickEnabled) Modifier
                                else Modifier
                                    .semantics(mergeDescendants = true) {
                                        role = Role.Button
                                        onClick {
                                            currentOpenModel()
                                            true
                                        }
                                    }
                                    .pointerInput(Unit) {
                                        awaitEachGesture {
                                            val down = awaitFirstDown(requireUnconsumed = false)
                                            isPressingModel = true
                                            var longPressTriggered = false
                                            try {
                                                // Distinguish a cancelled tap from an actual long-press timeout.
                                                val tap = withTimeoutOrNull(260L) {
                                                    waitForUpOrCancellation() != null
                                                }
                                                if (tap == true) {
                                                    currentOpenModel()
                                                } else if (tap == null && currentEvent.changes.any {
                                                        it.id == down.id && it.pressed
                                                    }) {
                                                    longPressTriggered = true
                                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                                    currentDragStart?.invoke()
                                                    var sliding = false
                                                    while (true) {
                                                        // Keep the original pointer, even outside the trigger.
                                                        val event = awaitPointerEvent(PointerEventPass.Initial)
                                                        val change = event.changes.firstOrNull { it.id == down.id }
                                                            ?: break
                                                        if (change.isConsumed || event.changes.any { it.id != down.id && it.pressed }) break
                                                        val coords = pillCoords?.takeIf { it.isAttached } ?: break
                                                        // The popup has a separate window; both sides use screen pixels.
                                                        val position = coords.localToScreen(change.position)
                                                        if (!position.x.isFinite() || !position.y.isFinite()) break
                                                        // A stationary long press opens a persistent menu.
                                                        // Take slide-selection ownership only past the same slop as history.
                                                        if (sliding || (change.position - down.position).getDistance() > viewConfiguration.touchSlop) {
                                                            sliding = true
                                                            currentDragMove?.invoke(position)
                                                        }
                                                        change.consume()
                                                        if (!change.pressed) {
                                                            longPressTriggered = false
                                                            currentDragEnd?.invoke(true)
                                                            break
                                                        }
                                                    }
                                                }
                                            } finally {
                                                isPressingModel = false
                                                if (longPressTriggered) currentDragEnd?.invoke(false)
                                            }
                                        }
                                    }
                            )
                        val modelBorder = BorderStroke(
                            AgclioDesign.borders.hairline,
                            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                        )
                        val modelPillContent: @Composable () -> Unit = {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                val modelMark = remember(selectedModel.id, selectedModel.displayName, selectedModel.family) {
                                    BrandMarks.forModel(selectedModel.id, selectedModel.displayName, selectedModel.family)
                                }
                                if (modelMark != null) {
                                    BrandLogo(
                                        spec = modelMark,
                                        size = ai.antigem.ui.components.BrandLogoSizes.Capsule,
                                        tone = BrandLogoTone.BrandColor
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                }
                                Text(
                                    text = selectedModel.displayName,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false)
                                )

                                // 5h or 7d share left as a compact circular ring (horizontal, single-line)
                                val left = quota?.pillRemaining
                                if (left != null) {
                                    Spacer(modifier = Modifier.width(5.dp))
                                    val ringColor = ai.antigem.ui.models.quotaLeftColor(left)
                                    val trackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.14f)
                                    DsProgressRing(progress = left, diameter = 14.dp,
                                        strokeWidth = 2.dp, color = ringColor, trackColor = trackColor)
                                }

                                Spacer(modifier = Modifier.width(2.dp))
                                Icon(
                                    imageVector = DsRoundedIcons.Down,
                                    contentDescription = stringResource(R.string.chat_input_bar_switch_model),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(13.dp)
                                )
                            }
                        }
                        if (quickEnabled) {
                            Surface(
                                shape = RoundedCornerShape(AgclioDesign.radii.pill),
                                color = composerCapsuleFill,
                                modifier = modelPillModifier,
                                border = modelBorder,
                                content = modelPillContent
                            )
                        } else {
                            Surface(
                                onClick = onOpenModelSelector,
                                interactionSource = modelInteraction,
                                shape = RoundedCornerShape(AgclioDesign.radii.pill),
                                color = composerCapsuleFill,
                                modifier = modelPillModifier,
                                border = modelBorder,
                                content = modelPillContent
                            )
                        }
                    }

                    // a text-only model gets no image: OpenCode tells it the file could not be read. Sending stays allowed.
                    DsExpandableContent(expanded = selectedModel.supportsImages == false && attachments.any { isImageAttachment(it) }) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 6.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .clickable(enabled = showModelSelector, onClick = onOpenModelSelector)
                                .padding(horizontal = 4.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = DsRoundedIcons.ImageOff,
                                contentDescription = null,
                                tint = chatContentColors().warning,
                                modifier = Modifier.size(14.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.composer_image_not_supported, selectedModel.displayName),
                                fontSize = 11.5.sp,
                                lineHeight = 15.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    // 3. Bottom Action Row: [+] [Model Chip] ... [Voice / Send / Stop Button]
                    val actionBtnSize = AgclioDesign.sizes.composerActionButton
                    val highContrastBg = dsHighContrastFill()
                    val highContrastFg = dsOnHighContrastFill()
                    val attachmentVisuallyOpen = isPopupTriggerVisuallyOpen(isAttachmentMenuOpen, attachmentMenuTrigger)
                    val plusRotation = AppMotion.topBarExpandRotation(expanded = attachmentVisuallyOpen)
                    val attachBtnFill by animateColorAsState(
                        targetValue = if (attachmentVisuallyOpen) highContrastBg else composerCapsuleFill,
                        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, AgclioDesign.reducedMotion),
                        label = "composer_plus_fill"
                    )
                    val attachBtnTint by animateColorAsState(
                        targetValue = if (attachmentVisuallyOpen) highContrastFg else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f),
                        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, AgclioDesign.reducedMotion),
                        label = "composer_plus_tint"
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(
                                start = 2.dp,
                                end = 2.dp,
                                top = 4.dp,
                                bottom = 4.dp
                            ),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // [+] Attachment Button (+ -> × feedback when popover is open)
                        if (showAttachmentButton) {
                            val attachInteraction = remember { MutableInteractionSource() }
                            Surface(
                                onClick = onAttachClick,
                                interactionSource = attachInteraction,
                                shape = CircleShape,
                                color = attachBtnFill,
                                modifier = Modifier
                                    .size(actionBtnSize)
                                    .pressScaleFeedback(attachInteraction)
                                    .dsReportButtonAnchor(onAttachmentAnchorChanged)
                                    .dsJellyPopupRebound(expanded = isAttachmentMenuOpen, trigger = attachmentMenuTrigger)
                            ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = DsRoundedIcons.Add,
                                    contentDescription = stringResource(R.string.chat_input_bar_add_attachments),
                                    tint = attachBtnTint,
                                    modifier = Modifier
                                        .size(20.dp)
                                        .graphicsLayer { rotationZ = plusRotation.value }
                                )
                            }
                            }
                        }

                        composerActions?.invoke()
                        if (showModelSelector) {
                            Box(
                                modifier = Modifier.weight(1f).padding(horizontal = 6.dp),
                                contentAlignment = Alignment.CenterStart
                            ) { modelPicker() }
                        } else {
                            Spacer(Modifier.weight(1f))
                        }

                        val showStop = isStreaming && (!canSend || showStopWhileSending || !allowQueueWhileStreaming)
                        if (onToggleDictation != null) {
                            VoiceInputControl(isDictating, composerControlFill, chatContentColors().interaction, onToggleDictation)
                            Spacer(Modifier.width(6.dp))
                        }
                        if (showStop) {
                            DsCircleIconButton(
                                icon = DsRoundedIcons.Stop,
                                contentDescription = stringResource(R.string.chat_input_bar_stop),
                                onClick = onStopStreaming,
                                size = actionBtnSize,
                                iconSize = 18.dp,
                                containerColor = highContrastBg,
                                contentColor = highContrastFg,
                                shadowElevation = 0.dp,
                                border = null
                            )
                            if (canSend && allowQueueWhileStreaming) Spacer(Modifier.width(8.dp))
                        }
                        if (!canSend && !isStreaming && !isDictating && onStartVoiceMode != null) {
                            DsCircleIconButton(
                                icon = DsRoundedIcons.AudioWave,
                                contentDescription = stringResource(R.string.voice_mode_open),
                                onClick = onStartVoiceMode,
                                size = actionBtnSize,
                                iconSize = 19.dp,
                                containerColor = highContrastBg,
                                contentColor = highContrastFg,
                                shadowElevation = 0.dp,
                                border = null
                            )
                        } else if (!isDictating && (!showStop || (canSend && allowQueueWhileStreaming))) {
                            // Active-turn input uses the chat interaction accent; normal send and stop remain monochrome.
                            val activeTurnInput = isStreaming && canSend && allowQueueWhileStreaming
                            val sendFill = if (activeTurnInput) chatContentColors().interaction else highContrastBg
                            val sendInk = if (activeTurnInput) ThemeTokens.on(sendFill) else highContrastFg
                            val sendBtnColor = if (!isAuth || !isOnline || attachmentsBusy)
                                sendFill.copy(alpha = 0.45f) else sendFill
                            DsCircleIconButton(
                                icon = DsRoundedIcons.Send,
                                contentDescription = stringResource(R.string.chat_input_bar_send),
                                onClick = {
                                    if (!canSend) return@DsCircleIconButton
                                    if (!isAuth) {
                                        AppToastHelper.showNotice(
                                            message = context.getString(R.string.main_ui_please_sign_in_first_to_send_messages),
                                            type = ChatToastType.ERROR,
                                            actionLabel = onAuthBlockedAction?.let { context.getString(R.string.composer_action_sign_in) },
                                            onAction = onAuthBlockedAction,
                                            dedupeKey = "composer:auth_blocked",
                                        )
                                        return@DsCircleIconButton
                                    }
                                    if (attachmentsBusy) {
                                        AppToastHelper.showToast(context.getString(R.string.main_ui_wait_until_the_attachments_are_ready))
                                        return@DsCircleIconButton
                                    }
                                    if (!isOnline) {
                                        AppToastHelper.showNotice(
                                            message = offlineMessage,
                                            type = ChatToastType.ERROR,
                                            actionLabel = onOfflineBlockedAction?.let { context.getString(R.string.chat_screen_reconnect) },
                                            onAction = onOfflineBlockedAction,
                                            dedupeKey = "composer:offline_blocked",
                                        )
                                        return@DsCircleIconButton
                                    }
                                    // Single-owner clearing: caller clears draft & textFieldState only after validation and submission succeed.
                                    onSendMessage(textFieldState.text.toString().trim())
                                },
                                size = actionBtnSize,
                                iconSize = 19.dp,
                                containerColor = sendBtnColor,
                                contentColor = sendInk,
                                shadowElevation = 0.dp,
                                border = null,
                                animatePress = canSend
                            )
                        }
                    }

                }
                    }
                    // An edge-only hit target keeps context details accessible without adding layout height.
                    if (contextState != null && onOpenContextDetails != null) {
                        val openDetails by rememberUpdatedState(onOpenContextDetails)
                        Box(Modifier
                            .align(if (contextAtTop) Alignment.TopCenter else Alignment.BottomCenter)
                            .fillMaxWidth(0.72f)
                            .height(if (contextAtTop) 8.dp else 4.dp)
                            .pointerInput(Unit) { detectTapGestures { openDetails() } }
                            .semantics { onClick { openDetails(); true } })
                    }
                    }
            }
            ChatInputCollapsedCapsule(
                progressX = { composerCollapseXState.value },
                progressY = { composerCollapseYState.value },
                isDark = isDark,
                isStreaming = isStreaming,
                isBackgroundActive = isBackgroundActive,
                collapsedStatusPhase = collapsedStatusPhase,
                collapsedStatusMeta = collapsedStatusMeta,
                onExpandComposer = onExpandComposer,
            )
            }
        }
    }
}
}

