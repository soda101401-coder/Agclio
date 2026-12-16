package ai.antigem.ui.components

import ai.antigem.ui.designsystem.dsDockCollapseLowerLayer
import ai.antigem.ui.designsystem.dsFloatingControlElevation
import ai.antigem.ui.designsystem.dsMaterialBackdrop
import ai.antigem.ui.designsystem.dsSubtleSpecularHighlight
import ai.antigem.ui.designsystem.dsReportButtonAnchor
import androidx.compose.ui.unit.IntRect

import ai.antigem.ui.designsystem.DsProgressRing
import ai.antigem.ui.designsystem.DsProgress
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsLoadingRow

import ai.antigem.core.resources.R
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
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.KeyboardArrowDown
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

/** Measured composer surface width, provided to the chat's modal model picker. */
val LocalChatComposerWidth = compositionLocalOf<Dp?> { null }

// Keep the Markdown paragraph boundary in the draft while showing just one
// empty typing line after a quote. Ordinary text and intentional extra lines are unchanged.
private val compactQuoteTail = OutputTransformation {
    compactQuoteSeparatorIndex(asCharSequence())?.let { replace(it, it + 1, "") }
}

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
    focusRequester: FocusRequester = remember { FocusRequester() },
    /** Messages sent while the agent was working, waiting to be delivered (card above the box). */
    queuedMessages: List<ai.antigem.domain.model.QueuedMessage> = emptyList(),
    onSendQueuedNow: (String) -> Unit = {},
    onDeleteQueued: (String) -> Unit = {},
    showModelSelector: Boolean = true,
    modelAgent: ai.antigem.domain.model.AgentKind = ai.antigem.domain.model.AgentKind.AGY,
    isAttachmentMenuOpen: Boolean = false,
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
    onExpandComposer: (() -> Unit)? = null,
    isDictating: Boolean = false,
    onToggleDictation: (() -> Unit)? = null,
    onStartVoiceMode: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val isDark = isAppInDarkTheme()

    // derived, so the bar redraws only when the box turns empty / non-empty, not on every key press
    val hasText by remember(textFieldState) { derivedStateOf { textFieldState.text.isNotBlank() } }
    val canSend = hasText || attachments.isNotEmpty()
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

    val composerFill = ai.antigem.ui.designsystem.dsMaterialCardColor(MaterialTheme.colorScheme.surface)
    val composerControlFill = ai.antigem.ui.designsystem.dsMaterialCardColor(MaterialTheme.colorScheme.surfaceVariant)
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

            // Only the optional companion paints its feet over the composer edge.
            val statusLayer = if (workspaceStatusOverhang) Modifier.zIndex(1f) else Modifier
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
                            .workspaceCapsuleMotion(workspaceCapsuleVisible, reducedMotion),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        workspaceAction()
                    }
                    workspaceStatus?.let { status ->
                        Spacer(Modifier.width(8.dp))
                        status()
                    }
                }
            } else if (workspaceStatus != null) {
                Box(
                    statusLayer.fillMaxWidth().padding(start = 4.dp, end = 4.dp, bottom = 6.dp),
                    contentAlignment = Alignment.CenterEnd
                ) { workspaceStatus() }
            }

            // Claude-style unified rounded input card (dynamic border glow active only while running)
            remember(context) {
                ai.antigem.data.preferences.ComposerGlowPrefs.init(context)
            }
            val glowConfig by ai.antigem.data.preferences.ComposerGlowPrefs.config.collectAsState()
            val showActiveGlow = (isStreaming || isBackgroundActive) && glowConfig.isEnabled
            val composerRadius = AgclioDesign.radii.composer
            val composerShape = RoundedCornerShape(composerRadius)
            val readableComposerFill = composerFill.copy(
                alpha = composerFill.alpha.coerceAtLeast(if (isDark) 0.90f else 0.95f)
            )
            val composerCollapsed = scrollCollapseComposer &&
                !hasText &&
                attachments.isEmpty() &&
                !isAttachmentMenuOpen &&
                !isDictating &&
                isOnline &&
                isAuth
            val composerCollapseProgress by animateFloatAsState(
                targetValue = if (composerCollapsed) 1f else 0f,
                animationSpec = if (AgclioDesign.reducedMotion) androidx.compose.animation.core.snap()
                else androidx.compose.animation.core.spring(dampingRatio = 0.88f, stiffness = 420f),
                label = "chat_composer_scroll_collapse"
            )
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.BottomCenter
            ) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .dsDockCollapseLowerLayer(
                        progress = { composerCollapseProgress },
                        slideDistanceDp = 96.dp
                    )
                    .dsReportButtonAnchor(onComposerBoundsChanged)
                    .then(if (onComposerWidthChanged != null) Modifier.onSizeChanged {
                        onComposerWidthChanged(it.width)
                    } else Modifier)
                    .then(
                        if (!showActiveGlow) Modifier.dsSubtleSpecularHighlight(composerShape, enabled = true)
                        else Modifier
                    )
                    .then(if (contextState != null) Modifier.composerContextBorder(
                        contextState, composerRadius, contextAtTop, showActiveGlow
                    ) else Modifier)
                    .composerActiveBorderGlow(
                        active = showActiveGlow,
                        config = glowConfig,
                        cornerRadius = composerRadius,
                        isDark = isDark
                    ),
                shape = composerShape,
                color = readableComposerFill,
                shadowElevation = if (isDark || readableComposerFill.alpha < 1f) 0.dp else 3.dp,
                tonalElevation = 0.dp,
                border = null
            ) {
                    Box(Modifier.fillMaxWidth()) {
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
                            outputTransformation = compactQuoteTail,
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
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .defaultMinSize(minHeight = inputLineHeightDp),
                                    contentAlignment = Alignment.CenterStart
                                ) {
                                    if (textFieldState.text.isEmpty()) {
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
                                val isImg = isImageAttachment(att)
                                val copyProgress = attachmentProgress[att.id]

                                val imgSource = remember(att) {
                                    when {
                                        !att.localUri.isNullOrBlank() -> att.localUri
                                        !att.url.isNullOrBlank() -> att.url
                                        att.path.isNotBlank() -> if (att.path.startsWith("file://") || att.path.startsWith("http")) att.path else "file://${att.path}"
                                        isImg && !att.base64.isNullOrBlank() -> "data:${att.mimeType ?: "image/jpeg"};base64,${att.base64}"
                                        else -> null
                                    }
                                }

                                Surface(
                                    shape = RoundedCornerShape(AgclioDesign.radii.md),
                                    color = MaterialTheme.colorScheme.background,
                                    border = BorderStroke(AgclioDesign.borders.hairline, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        // Clickable preview + name container
                                        Row(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(AgclioDesign.radii.md))
                                                .clickable {
                                                    when {
                                                        isImg && imgSource != null -> previewImageUrl = imgSource
                                                        att.reference && att.path.isNotBlank() -> fileLinkHandler.openAttachmentPath(att.path)
                                                        !att.localUri.isNullOrBlank() || !att.base64.isNullOrBlank() ->
                                                            attachmentScope.launch { openChatLocalAttachment(context, att) }
                                                        att.path.isNotBlank() -> fileLinkHandler.openAttachmentPath(att.path)
                                                        !att.url.isNullOrBlank() -> fileLinkHandler.openAttachmentPath(att.url.orEmpty())
                                                        else -> AppToastHelper.showToast(
                                                            context.getString(R.string.message_bubble_attachment_unavailable, att.name),
                                                            ChatToastType.ERROR
                                                        )
                                                    }
                                                }
                                                .padding(start = 5.dp, end = 2.dp, top = 4.dp, bottom = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            if (isImg && imgSource != null) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(36.dp)
                                                        .clip(RoundedCornerShape(8.dp))
                                                ) {
                                                    AsyncImage(
                                                        model = imgSource,
                                                        contentDescription = att.name,
                                                        contentScale = ContentScale.Crop,
                                                        modifier = Modifier.fillMaxSize()
                                                    )
                                                }
                                            } else if (att.isAudio) {
                                                Icon(
                                                    imageVector = DsRoundedIcons.Mic,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    modifier = Modifier.size(20.dp).padding(start = 4.dp)
                                                )
                                            } else {
                                                Icon(
                                                    imageVector = DsRoundedIcons.File,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    modifier = Modifier.size(20.dp).padding(start = 4.dp)
                                                )
                                            }
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Column(modifier = Modifier.widthIn(max = 130.dp)) {
                                                Text(
                                                    text = att.name,
                                                    fontSize = 12.sp,
                                                    fontWeight = FontWeight.Medium,
                                                    color = MaterialTheme.colorScheme.onSurface,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                // a file sent by path: its size, or how far its copy to the agent's machine is
                                                if (copyProgress != null) {
                                                    Text(
                                                        text = stringResource(R.string.chat_input_bar_copying, ((copyProgress * 100).toInt()).toString()),
                                                        fontSize = 10.5.sp,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        maxLines = 1
                                                    )
                                                    DsProgress(progress = copyProgress,
                                                        modifier = Modifier.width(110.dp).padding(top = 2.dp))
                                                } else if (att.reference && att.size > 0) {
                                                    Text(
                                                        text = ai.antigem.data.files.FileKinds.formatSize(att.size),
                                                        fontSize = 10.5.sp,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        maxLines = 1
                                                    )
                                                }
                                            }
                                        }

                                        Spacer(modifier = Modifier.width(2.dp))
                                        DsIconButton(
                                            icon = DsRoundedIcons.Close,
                                            label = stringResource(R.string.browser_screen_remove),
                                            onClick = { onRemoveAttachment(att.id) },
                                            modifier = Modifier.size(24.dp).padding(end = 4.dp),
                                            tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                                            iconSize = 13.dp
                                        )
                                    }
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
                                color = composerControlFill,
                                modifier = modelPillModifier,
                                border = modelBorder,
                                content = modelPillContent
                            )
                        } else {
                            Surface(
                                onClick = onOpenModelSelector,
                                interactionSource = modelInteraction,
                                shape = RoundedCornerShape(AgclioDesign.radii.pill),
                                color = composerControlFill,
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
                    val plusRotation = animateFloatAsState(
                        targetValue = if (isAttachmentMenuOpen) 45f else 0f,
                        animationSpec = AppMotion.Springs.snappy(AgclioDesign.reducedMotion),
                        label = "composer_plus_rotation"
                    )
                    val attachBtnFill by animateColorAsState(
                        targetValue = if (isAttachmentMenuOpen) highContrastBg else composerControlFill,
                        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, AgclioDesign.reducedMotion),
                        label = "composer_plus_fill"
                    )
                    val attachBtnTint by animateColorAsState(
                        targetValue = if (isAttachmentMenuOpen) highContrastFg else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f),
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
                                        AppToastHelper.showToast(context.getString(R.string.main_ui_please_sign_in_first_to_send_messages))
                                        return@DsCircleIconButton
                                    }
                                    if (attachmentsBusy) {
                                        AppToastHelper.showToast(context.getString(R.string.main_ui_wait_until_the_attachments_are_ready))
                                        return@DsCircleIconButton
                                    }
                                    if (!isOnline) {
                                        AppToastHelper.showToast(offlineMessage, ChatToastType.ERROR)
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
            if (composerCollapseProgress > 0.04f) {
                val pillAlpha = ((composerCollapseProgress - 0.14f) / 0.86f).coerceIn(0f, 1f)
                val pillGlass = ai.antigem.ui.designsystem.dsMaterialHasBackdrop()
                val pillBase = ai.antigem.ui.designsystem.dsGroupedCardColor()
                val pillRunning = isStreaming || isBackgroundActive
                val pulseAlpha = AppMotion.statusPulseAlpha(active = pillRunning)
                Surface(
                    onClick = { onExpandComposer?.invoke() },
                    shape = CircleShape,
                    color = if (pillGlass) Color.Transparent else ai.antigem.ui.designsystem.dsMaterialCardColor(pillBase),
                    border = ai.antigem.ui.designsystem.dsFloatingControlBorder(),
                    shadowElevation = 0.dp,
                    modifier = Modifier
                        .padding(bottom = 6.dp)
                        .graphicsLayer {
                            alpha = pillAlpha
                            translationY = (1f - composerCollapseProgress) * 18.dp.toPx()
                            val s = 0.92f + 0.08f * composerCollapseProgress
                            scaleX = s
                            scaleY = s
                        }
                        .dsFloatingControlElevation(shape = CircleShape, isDark = isDark)
                        .then(
                            if (pillGlass) Modifier.dsMaterialBackdrop(CircleShape, pillBase, pressedScale = 1.04f)
                            else Modifier.dsSubtleSpecularHighlight(CircleShape, enabled = true)
                        )
                ) {
                    Row(
                        modifier = Modifier
                            .heightIn(min = 42.dp)
                            .padding(start = 14.dp, end = if (pillRunning) 8.dp else 16.dp, top = 6.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (pillRunning) {
                            Box(
                                Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .graphicsLayer { alpha = pulseAlpha?.value ?: 1f }
                                    .background(ai.antigem.theme.AppColors.success)
                            )
                            Text(
                                text = stringResource(R.string.composer_scroll_pill_running),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1
                            )
                            ai.antigem.ui.designsystem.DsButton(
                                text = stringResource(R.string.chat_input_bar_stop),
                                onClick = onStopStreaming,
                                kind = ai.antigem.ui.designsystem.DsButtonKind.SECONDARY,
                                size = ai.antigem.ui.designsystem.DsButtonSize.COMPACT
                            )
                        } else {
                            Icon(
                                imageVector = DsRoundedIcons.Edit,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = stringResource(R.string.composer_scroll_pill_reply),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
            }
        }
    }
}
}

// The dock height anchors both the jump button and the timeline. Keep measuring
// the actual slot (including large fonts) but never place an invisible control.
@Composable
private fun Modifier.workspaceCapsuleMotion(visible: Boolean, reducedMotion: Boolean): Modifier {
    val target = if (visible) 1f else 0f
    val fade = animateFloatAsState(
        target, AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion),
        label = "workspace_capsule_fade"
    )
    val progress = animateFloatAsState(
        target, AppMotion.Springs.snappy(reducedMotion), label = "workspace_capsule_motion"
    )
    val painted = remember(fade) { derivedStateOf { fade.value > 0f } }
    val slot = if (visible) this else clearAndSetSemantics {}.focusProperties { canFocus = false }
    return slot.layout { measurable, constraints ->
        val capsule = measurable.measure(constraints)
        layout(capsule.width, capsule.height) {
            if (painted.value) {
                capsule.placeRelativeWithLayer(0, 0) {
                    alpha = fade.value
                    transformOrigin = TransformOrigin(0f, 1f)
                    val hidden = 1f - progress.value
                    scaleX = 1f - 0.16f * hidden
                    scaleY = scaleX
                    translationY = (capsule.height / 3) * hidden
                }
            }
        }
    }
}

@Composable
private fun Modifier.composerContextBorder(
    contextState: ai.antigem.domain.model.ContextWindowState,
    cornerRadius: Dp,
    atTop: Boolean,
    insetFromGlow: Boolean
): Modifier {
    val current = contextState.currentTokens.value
    val threshold = contextState.autoCompactionThresholdTokens.value
    val rawFraction = contextState.usageFraction
        ?: if (current != null && threshold != null && threshold > 0) {
            current.toFloat() / threshold.toFloat()
        } else null

    // Preserve the actual fraction; an unknown value has no filled progress.
    val knownFraction = rawFraction?.takeIf { it.isFinite() }?.coerceIn(0f, 1f)
    val targetFraction = knownFraction ?: 0f

    val trackColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
    val normalColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
    val warningColor = ai.antigem.theme.AppColors.warning
    val criticalColor = ai.antigem.theme.AppColors.danger

    val isCritical = contextState.isCompacting ||
        (threshold != null && current != null && current >= threshold) ||
        (knownFraction != null && knownFraction >= 0.90f)
    val isWarning = !isCritical && (
        (threshold != null && current != null && current >= (threshold * 0.85f).toInt()) ||
            (knownFraction != null && knownFraction >= 0.75f)
        )

    val targetColor = when {
        isCritical -> criticalColor
        isWarning -> warningColor
        else -> normalColor
    }

    val animatedFraction = animateFloatAsState(
        targetValue = targetFraction,
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, AgclioDesign.reducedMotion),
        label = "composer_context_fraction"
    )
    val animatedColor = animateColorAsState(
        targetValue = targetColor,
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, AgclioDesign.reducedMotion),
        label = "composer_context_color"
    )

    return drawWithCache {
        val strokeWidth = 2.dp.toPx()
        val inset = if (insetFromGlow) 3.dp.toPx() else strokeWidth / 2f
        val left = inset
        val right = size.width - inset
        val top = inset
        val bottom = size.height - inset
        val radius = (cornerRadius.toPx() - inset).coerceAtMost(
            minOf(right - left, bottom - top) / 2f
        )
        val path = if (radius > 0f) {
            // 75° of each corner, mirrored vertically for the bottom position.
            Path().apply {
                if (atTop) {
                    arcTo(Rect(left, top, left + 2 * radius, top + 2 * radius), 195f, 75f, true)
                    lineTo(right - radius, top)
                    arcTo(Rect(right - 2 * radius, top, right, top + 2 * radius), 270f, 75f, false)
                } else {
                    arcTo(Rect(left, bottom - 2 * radius, left + 2 * radius, bottom), 165f, -75f, true)
                    lineTo(right - radius, bottom)
                    arcTo(Rect(right - 2 * radius, bottom - 2 * radius, right, bottom), 90f, -75f, false)
                }
            }
        } else null
        val stroke = Stroke(width = strokeWidth, cap = StrokeCap.Round)
        val measure = path?.let { p -> PathMeasure().apply { setPath(p, false) } }
        val segment = Path()
        onDrawWithContent {
            drawContent()
            if (path == null || measure == null) return@onDrawWithContent
            drawPath(path, trackColor, style = stroke)
            val fraction = animatedFraction.value.coerceIn(0f, 1f)
            if (knownFraction != null && fraction > 0f) {
                segment.reset()
                measure.getSegment(0f, measure.length * fraction, segment, true)
                drawPath(segment, animatedColor.value, style = stroke)
            }
        }
    }
}


/** An attachment shown and sent as a picture; an image sent only by path (too big to shrink, TIFF, …) counts as a file. */
private fun isImageAttachment(att: ChatAttachment): Boolean =
    !(att.reference && att.base64.isNullOrBlank()) && (
        att.isImage || att.name.endsWith(".jpg", true) || att.name.endsWith(".png", true) ||
            att.name.endsWith(".jpeg", true) || att.name.endsWith(".webp", true) ||
            att.name.endsWith(".gif", true) || att.mimeType?.startsWith("image/") == true
        )
