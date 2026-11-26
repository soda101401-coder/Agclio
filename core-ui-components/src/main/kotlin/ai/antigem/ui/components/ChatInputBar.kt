package ai.antigem.ui.components

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import android.content.Intent
import android.widget.Toast
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.draw.rotate
import ai.antigem.ui.designsystem.dsHighContrastFill
import ai.antigem.ui.designsystem.dsOnHighContrastFill
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.ui.graphics.Brush
import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ImageNotSupported
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.rounded.HeadsetMic
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import android.net.Uri
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.ModelFamily
import ai.antigem.domain.model.ModelQuota
import ai.antigem.domain.model.ThinkingPreference
import ai.antigem.theme.*
import java.io.File

/** Measured composer surface width, provided to the chat's modal model picker. */
val LocalChatComposerWidth = compositionLocalOf<Dp?> { null }

/**
 * Claude Android style unified input bar:
 * - Single rounded container enclosing the text field, attachments, [+] button, model selector, audio call, and send/stop button.
 */
@Composable
fun ChatInputBar(
    selectedModel: AiModel,
    quota: ModelQuota?,
    thinkingPreference: ThinkingPreference,
    /** The typed text; the keyboard edits it directly, so typing never waits on the screen redrawing. */
    textFieldState: TextFieldState,
    onOpenModelSelector: () -> Unit,
    onOpenThinkingSelector: () -> Unit,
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
    onTranscribeAudioFile: ((File, onDone: (String) -> Unit, onError: (String) -> Unit) -> Unit)? = null,
    isTranscribingAudio: Boolean = false,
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
    showTopFade: Boolean = false,
    isAttachmentMenuOpen: Boolean = false,
    contextState: ai.antigem.domain.model.ContextWindowState? = null,
    onOpenContextDetails: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    composerControls: (@Composable (modelPicker: @Composable () -> Unit) -> Unit)? = null,
    onComposerWidthChanged: ((Int) -> Unit)? = null,
    composerActions: (@Composable () -> Unit)? = null
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val isDark = isAppInDarkTheme()

    // derived, so the bar redraws only when the box turns empty / non-empty, not on every key press
    val hasText by remember(textFieldState) { derivedStateOf { textFieldState.text.isNotBlank() } }
    val canSend = hasText || attachments.isNotEmpty()
    // attachments still being prepared or copied must be ready first (they go with the message)
    val attachmentsBusy = isUploadingAttachment || attachmentProgress.isNotEmpty()
    val familyColor = if (selectedModel.family == ModelFamily.CLAUDE) AppColors.primary else AppColors.info
    val fileLinkHandler = LocalFileLinkHandler.current
    var previewImageUrl by remember { mutableStateOf<String?>(null) }

    if (previewImageUrl != null) {
        FullScreenImageDialog(
            imageUrl = previewImageUrl!!,
            title = stringResource(R.string.main_ui_attachment_preview),
            onDismiss = { previewImageUrl = null }
        )
    }

    val fadeHeight by animateDpAsState(
        targetValue = if (showTopFade) 12.dp else 0.dp,
        animationSpec = tween(durationMillis = 200),
        label = "composer_top_fade"
    )
    val bgColor = MaterialTheme.colorScheme.background

    Column(modifier = modifier.fillMaxWidth()) {
        if (fadeHeight > 0.dp) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(fadeHeight)
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(Color.Transparent, bgColor.copy(alpha = 0.85f))
                        )
                    )
            )
        }
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = bgColor
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp)
            ) {
            QueuedMessagesCard(
                messages = queuedMessages,
                onSendNow = onSendQueuedNow,
                onDelete = onDeleteQueued,
                modifier = Modifier.padding(bottom = 4.dp)
            )

            // Claude-style unified rounded input card (dynamic border glow active only while running)
            LaunchedEffect(context) {
                ai.antigem.data.preferences.ComposerGlowPrefs.init(context)
            }
            val glowConfig by ai.antigem.data.preferences.ComposerGlowPrefs.config.collectAsState()
            val showActiveGlow = (isStreaming || isBackgroundActive) && glowConfig.isEnabled
            val composerRadius = AntiGemDesign.radii.composer
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(if (onComposerWidthChanged != null) Modifier.onSizeChanged {
                        onComposerWidthChanged(it.width)
                    } else Modifier)
                    .composerActiveBorderGlow(
                        active = showActiveGlow,
                        config = glowConfig,
                        cornerRadius = composerRadius,
                        isDark = isDark
                    ),
                shape = RoundedCornerShape(composerRadius),
                color = MaterialTheme.colorScheme.surface,
                shadowElevation = if (isDark) 0.dp else 1.dp,
                tonalElevation = 0.dp,
                border = if (showActiveGlow) null else BorderStroke(
                    AntiGemDesign.borders.hairline,
                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDark) 0.55f else 0.45f)
                )
            ) {
                    val showContextProgress = contextState != null
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(
                                start = 12.dp,
                                end = 12.dp,
                                top = 8.dp,
                                bottom = if (showContextProgress) 0.dp else 8.dp
                            )
                    ) {
                        if (isTranscribingAudio) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = AppColors.primary.copy(alpha = 0.12f),
                                border = BorderStroke(1.dp, AppColors.primary.copy(alpha = 0.4f)),
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp)
                            ) {
                                Row(modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                    CircularProgressIndicator(modifier = Modifier.size(13.dp), strokeWidth = 2.dp, color = AppColors.primary)
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(stringResource(R.string.chat_input_bar_transcribing_audio_via_agy_hub), fontSize = 12.sp, color = AppColors.primary, fontWeight = FontWeight.Medium)
                                }
                            }
                        }
                        // 1. Text Field Area on Top (Foundation BasicTextField avoids M3's forced 56dp minHeight
                        //    while preserving TextFieldState, IME composition, cursor & natural multi-line growth)
                        val placeholderText = stringResource(
                            R.string.chat_input_bar_reply_to,
                            (selectedModel.displayName.split(" ").firstOrNull() ?: "Gemini").toString()
                        )
                        androidx.compose.foundation.text.BasicTextField(
                            state = textFieldState,
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(focusRequester)
                                .padding(horizontal = 6.dp, vertical = 8.dp),
                            textStyle = TextStyle(
                                fontSize = 15.5.sp,
                                lineHeight = 22.sp,
                                color = MaterialTheme.colorScheme.onSurface
                            ),
                            cursorBrush = androidx.compose.ui.graphics.SolidColor(AppColors.primary),
                            lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 6),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Default),
                            decorator = { innerTextField ->
                                Box(
                                    modifier = Modifier.fillMaxWidth(),
                                    contentAlignment = Alignment.CenterStart
                                ) {
                                    if (textFieldState.text.isEmpty()) {
                                        Text(
                                            text = placeholderText,
                                            fontSize = 15.5.sp,
                                            lineHeight = 22.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    innerTextField()
                                }
                            }
                        )

                    // 2. Attachments Preview (if any)
                    if (attachments.isNotEmpty() || isUploadingAttachment) {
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
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.background,
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(14.dp),
                                            strokeWidth = 2.dp,
                                            color = AppColors.primary
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(
                                            text = stringResource(R.string.chat_input_bar_preparing_attachment),
                                            fontSize = 11.5.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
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
                                        else -> null
                                    }
                                }

                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.background,
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        // Clickable preview + name container
                                        Row(
                                            modifier = Modifier
                                                .clickable {
                                                    if (att.reference && !isImg) {
                                                        // a file on the agent's machine: opened like any file link (encoded, the handler decodes);
                                                        // still copying: nothing to open yet
                                                        if (att.path.isNotBlank()) fileLinkHandler.onOpenFile(java.net.URLEncoder.encode(att.path, "UTF-8"))
                                                        return@clickable
                                                    }
                                                    val ext = (att.name.ifBlank { att.path }).substringAfterLast('.', "").lowercase()
                                                    val isText = att.mimeType?.startsWith("text/") == true ||
                                                            att.mimeType?.contains("json") == true ||
                                                            att.mimeType?.contains("javascript") == true ||
                                                            att.mimeType?.contains("xml") == true ||
                                                            att.mimeType?.contains("yaml") == true ||
                                                            att.mimeType?.contains("toml") == true ||
                                                            ext in listOf("txt", "md", "markdown", "kt", "kts", "java", "py", "js", "ts", "jsx", "tsx", "html", "css", "json", "xml", "yaml", "yml", "toml", "sh", "bash", "c", "cpp", "h", "hpp", "rs", "go", "sql", "gradle", "properties", "conf", "ini", "log", "env")
                                                    if (isImg && imgSource != null) {
                                                        previewImageUrl = imgSource
                                                    } else if (isText) {
                                                        val targetPath = when {
                                                            att.path.isNotBlank() -> att.path
                                                            !att.localUri.isNullOrBlank() -> att.localUri.orEmpty()
                                                            else -> att.name
                                                        }
                                                        fileLinkHandler.onOpenFile(targetPath)
                                                    } else {
                                                        try {
                                                            val attUrl = att.url
                                                            val uri = when {
                                                                !attUrl.isNullOrBlank() && (attUrl.startsWith("content://") || attUrl.startsWith("file://")) -> Uri.parse(attUrl)
                                                                att.path.isNotBlank() && File(att.path).exists() -> {
                                                                    val file = File(att.path)
                                                                    androidx.core.content.FileProvider.getUriForFile(
                                                                        context,
                                                                        "${context.packageName}.fileprovider",
                                                                        file
                                                                    )
                                                                }
                                                                !att.url.isNullOrBlank() -> Uri.parse(att.url)
                                                                else -> null
                                                            }
                                                            if (uri != null) {
                                                                val intent = Intent(Intent.ACTION_VIEW).apply {
                                                                    setDataAndType(uri, att.mimeType ?: "*/*")
                                                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                                                }
                                                                context.startActivity(Intent.createChooser(intent, context.getString(R.string.main_ui_open, att.name)))
                                                            } else {
                                                                Toast.makeText(context, att.name, Toast.LENGTH_SHORT).show()
                                                            }
                                                        } catch (e: Exception) {
                                                            Toast.makeText(context, context.getString(R.string.main_ui_cannot_open, e.message), Toast.LENGTH_SHORT).show()
                                                        }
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
                                                    imageVector = Icons.Rounded.Mic,
                                                    contentDescription = null,
                                                    tint = AppColors.primary,
                                                    modifier = Modifier.size(20.dp).padding(start = 4.dp)
                                                )
                                            } else {
                                                Icon(
                                                    imageVector = Icons.AutoMirrored.Outlined.InsertDriveFile,
                                                    contentDescription = null,
                                                    tint = AppColors.primary,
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
                                                    LinearProgressIndicator(
                                                        progress = { copyProgress },
                                                        modifier = Modifier
                                                            .width(110.dp)
                                                            .padding(top = 2.dp)
                                                            .height(3.dp)
                                                            .clip(RoundedCornerShape(2.dp)),
                                                        color = AppColors.primary
                                                    )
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
                                        IconButton(
                                            onClick = { onRemoveAttachment(att.id) },
                                            modifier = Modifier.size(24.dp).padding(end = 4.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Outlined.Close,
                                                contentDescription = stringResource(R.string.browser_screen_remove),
                                                tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                                                modifier = Modifier.size(13.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    val modelPicker: @Composable () -> Unit = {
                        Surface(
                            onClick = {
                                focusManager.clearFocus(force = true)
                                keyboardController?.hide()
                                onOpenModelSelector()
                            },
                            shape = RoundedCornerShape(AntiGemDesign.radii.pill),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            border = BorderStroke(
                                AntiGemDesign.borders.hairline,
                                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                            )
                        ) {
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
                                        size = 15.dp,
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
                                    val ringColor = ai.antigem.ui.models.quotaIndicatorColor(left)
                                    val trackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.14f)
                                    androidx.compose.foundation.Canvas(
                                        modifier = Modifier.size(14.dp)
                                    ) {
                                        val strokePx = 2.dp.toPx()
                                        val stroke = androidx.compose.ui.graphics.drawscope.Stroke(
                                            width = strokePx,
                                            cap = androidx.compose.ui.graphics.StrokeCap.Round
                                        )
                                        drawArc(
                                            color = trackColor,
                                            startAngle = 0f,
                                            sweepAngle = 360f,
                                            useCenter = false,
                                            style = stroke
                                        )
                                        drawArc(
                                            color = ringColor,
                                            startAngle = -90f,
                                            sweepAngle = 360f * left.coerceIn(0f, 1f),
                                            useCenter = false,
                                            style = stroke
                                        )
                                    }
                                }

                                Spacer(modifier = Modifier.width(2.dp))
                                Icon(
                                    imageVector = Icons.Default.KeyboardArrowDown,
                                    contentDescription = stringResource(R.string.chat_input_bar_switch_model),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(13.dp)
                                )
                            }
                        }
                    }
                    if (showModelSelector) composerControls?.invoke(modelPicker)

                    // a text-only model gets no image: OpenCode tells it the file could not be read. Sending stays allowed.
                    if (selectedModel.supportsImages == false && attachments.any { isImageAttachment(it) }) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 6.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .clickable(onClick = onOpenModelSelector)
                                .padding(horizontal = 4.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.ImageNotSupported,
                                contentDescription = null,
                                tint = AppColors.primary,
                                modifier = Modifier.size(14.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "${selectedModel.displayName} 无法读取这张图片。点此切换模型，也可以继续发送。",
                                fontSize = 11.5.sp,
                                lineHeight = 15.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    // 3. Bottom Action Row: [+] [Model Chip] ... [Voice / Send / Stop Button]
                    val actionBtnSize = AntiGemDesign.sizes.composerActionButton
                    val highContrastBg = dsHighContrastFill()
                    val highContrastFg = dsOnHighContrastFill()
                    val softNeutralBg = MaterialTheme.colorScheme.surfaceVariant
                    val plusRotation by animateFloatAsState(
                        targetValue = if (isAttachmentMenuOpen) 45f else 0f,
                        animationSpec = AppMotion.Springs.snappy(AntiGemDesign.reducedMotion),
                        label = "composer_plus_rotation"
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(
                                start = 2.dp,
                                end = 2.dp,
                                top = 4.dp,
                                bottom = if (showContextProgress) 2.dp else 4.dp
                            ),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // [+] Attachment Button (+ -> × feedback when popover is open)
                        Surface(
                            onClick = onAttachClick,
                            shape = CircleShape,
                            color = if (isAttachmentMenuOpen) highContrastBg else softNeutralBg,
                            modifier = Modifier.size(actionBtnSize)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Outlined.Add,
                                    contentDescription = stringResource(R.string.chat_input_bar_add_attachments),
                                    tint = if (isAttachmentMenuOpen) highContrastFg else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f),
                                    modifier = Modifier
                                        .size(20.dp)
                                        .rotate(plusRotation)
                                )
                            }
                        }

                        composerActions?.invoke()
                        if (showModelSelector && composerControls == null) {
                            Box(
                                modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                                contentAlignment = Alignment.CenterStart
                            ) { modelPicker() }
                        } else Spacer(Modifier.weight(1f))

                        val showStop = isStreaming && (!canSend || composerControls != null)
                        if (showStop) {
                            Surface(
                                onClick = onStopStreaming,
                                shape = CircleShape,
                                color = highContrastBg,
                                modifier = Modifier.size(actionBtnSize)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        Icons.Default.Stop,
                                        contentDescription = stringResource(R.string.chat_input_bar_stop),
                                        tint = highContrastFg,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                            if (canSend) Spacer(Modifier.width(8.dp))
                        }
                        if (!showStop || canSend) {
                            val sendBtnColor = when {
                                isBackgroundActive -> ai.antigem.theme.AppColors.warning
                                !isAuth || !isOnline || attachmentsBusy -> highContrastBg.copy(alpha = 0.45f)
                                else -> highContrastBg
                            }
                            val sendIconTint = when {
                                isBackgroundActive -> ai.antigem.theme.AppColors.onBackground
                                else -> highContrastFg
                            }
                            Surface(
                                onClick = {
                                    if (!canSend) return@Surface
                                    if (!isAuth) {
                                        Toast.makeText(context, context.getString(R.string.main_ui_please_sign_in_first_to_send_messages), Toast.LENGTH_SHORT).show()
                                        return@Surface
                                    }
                                    if (attachmentsBusy) {
                                        Toast.makeText(context, context.getString(R.string.main_ui_wait_until_the_attachments_are_ready), Toast.LENGTH_SHORT).show()
                                        return@Surface
                                    }
                                    if (!isOnline) {
                                        Toast.makeText(context, offlineMessage, Toast.LENGTH_SHORT).show()
                                        return@Surface
                                    }
                                    // Single-owner clearing: caller clears draft & textFieldState only after validation and submission succeed.
                                    onSendMessage(textFieldState.text.toString().trim())
                                },
                                shape = CircleShape,
                                color = sendBtnColor,
                                modifier = Modifier.size(actionBtnSize)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        Icons.Default.ArrowUpward,
                                        contentDescription = stringResource(R.string.chat_input_bar_send),
                                        tint = sendIconTint,
                                        modifier = Modifier.size(19.dp)
                                    )
                                }
                            }
                        }
                    }

                    // 4. Embedded subtle context-capacity progress line (72% width, 1.75dp height, 7dp from bottom edge)
                    if (contextState != null) {
                        EmbeddedContextProgressLine(
                            contextState = contextState,
                            isDark = isDark,
                            onClick = { onOpenContextDetails?.invoke() }
                        )
                    }
                }
            }
        }
    }
}
}

@Composable
private fun EmbeddedContextProgressLine(
    contextState: ai.antigem.domain.model.ContextWindowState,
    isDark: Boolean,
    onClick: () -> Unit
) {
    val current = contextState.currentTokens.value
    val threshold = contextState.autoCompactionThresholdTokens.value
    val rawFraction = contextState.usageFraction
        ?: if (current != null && threshold != null && threshold > 0) {
            (current.toFloat() / threshold.toFloat()).coerceIn(0f, 1f)
        } else 0f

    val targetFraction = when {
        contextState.isCompacting -> rawFraction.coerceIn(0.15f, 1f)
        rawFraction > 0f -> rawFraction.coerceIn(0.02f, 1f)
        else -> 0f
    }

    val trackColor = if (isDark) Color(0xFF3A3A3A) else Color(0xFFE7E7E7)
    val normalColor = if (isDark) Color(0xFF8C8C8C) else Color(0xFF9A9A9A)
    val warningColor = if (isDark) Color(0xFFC79A4A) else Color(0xFFB88A3B)
    val criticalColor = if (isDark) Color(0xFFD46A6A) else Color(0xFFC85A5A)

    val isCritical = contextState.isCompacting ||
        (threshold != null && current != null && current >= threshold) ||
        rawFraction >= 0.90f
    val isWarning = !isCritical && (
        (threshold != null && current != null && current >= (threshold * 0.85f).toInt()) ||
            rawFraction >= 0.75f
        )

    val targetColor = when {
        isCritical -> criticalColor
        isWarning -> warningColor
        else -> normalColor
    }

    val animatedFraction by animateFloatAsState(
        targetValue = targetFraction,
        animationSpec = tween(durationMillis = 180),
        label = "composer_context_fraction"
    )
    val animatedColor by animateColorAsState(
        targetValue = targetColor,
        animationSpec = tween(durationMillis = 180),
        label = "composer_context_color"
    )

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(14.dp)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            )
            .padding(bottom = 7.dp),
        contentAlignment = Alignment.BottomCenter
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(0.72f)
                .height(1.75.dp)
                .clip(CircleShape)
                .background(trackColor)
        ) {
            if (animatedFraction > 0f) {
                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .fillMaxWidth(animatedFraction)
                        .clip(CircleShape)
                        .background(animatedColor)
                )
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
