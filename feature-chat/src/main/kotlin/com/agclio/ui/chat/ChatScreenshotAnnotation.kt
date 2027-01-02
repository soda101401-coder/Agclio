package com.agclio.ui.chat

import com.agclio.core.resources.R
import com.agclio.data.files.AttachedFiles
import com.agclio.data.files.ImageShrinker
import com.agclio.domain.model.ChatAttachment
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsFullScreenDialog
import com.agclio.ui.designsystem.rememberDsFocusOverlayState
import com.agclio.ui.designsystem.DsPageFrame
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.theme.AgclioDesign
import com.agclio.theme.chatContentColors
import com.agclio.theme.isAppInDarkTheme
import com.agclio.ui.designsystem.DsBlockScanIndicator
import com.agclio.ui.designsystem.DsTopBar
import com.agclio.ui.designsystem.DsTopBarIconButton
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.net.Uri
import android.util.Base64
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

internal const val MAX_SCREENSHOT_BOXES = 3

internal data class ScreenshotBox(val left: Float, val top: Float, val right: Float, val bottom: Float)

internal fun screenshotBox(startX: Float, startY: Float, endX: Float, endY: Float): ScreenshotBox? {
    if (!startX.isFinite() || !startY.isFinite() || !endX.isFinite() || !endY.isFinite()) return null
    val x1 = startX.coerceIn(0f, 1f)
    val y1 = startY.coerceIn(0f, 1f)
    val x2 = endX.coerceIn(0f, 1f)
    val y2 = endY.coerceIn(0f, 1f)
    if (abs(x1 - x2) < .015f || abs(y1 - y2) < .015f) return null
    return ScreenshotBox(minOf(x1, x2), minOf(y1, y2), maxOf(x1, x2), maxOf(y1, y2))
}

private fun screenshotBox(start: Offset, end: Offset) = screenshotBox(start.x, start.y, end.x, end.y)

@Composable
internal fun rememberScreenshotAnnotationPicker(viewModel: ChatViewModel): () -> Unit {
    val context = LocalContext.current
    // Only the opaque request token and returned URI references enter saved instance state.
    // A recreated process does not own the in-memory draft, even if an ID happens to match.
    var token by rememberSaveable { mutableStateOf<String?>(null) }
    var returned by rememberSaveable { mutableStateOf<ArrayList<String>?>(null) }
    var verified by remember { mutableStateOf(false) }
    fun clear() {
        if (viewModel.screenshotPickerRequest?.token == token) viewModel.screenshotPickerRequest = null
        token = null
        returned = null
        verified = false
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris ->
        if (uris.isEmpty()) clear()
        else returned = ArrayList(uris.map(Uri::toString))
    }
    val uris = remember(returned) { returned?.map(Uri::parse) }
    val request = viewModel.screenshotPickerRequest
    val expectedToken = token
    val accessError = stringResource(R.string.screenshot_annotation_access_lost)
    val targetError = stringResource(R.string.screenshot_annotation_target_lost)
    fun toast(message: String) {
        com.agclio.ui.components.AppToastHelper.showToast(message, com.agclio.ui.components.ChatToastType.ERROR)
    }
    fun matches() = request?.matches(expectedToken, viewModel.screenshotDraftTarget()) == true
    LaunchedEffect(uris, expectedToken) {
        if (uris == null) return@LaunchedEffect
        if (!matches()) {
            toast(targetError)
            clear()
            return@LaunchedEffect
        }
        val (readable, singleIsImage) = withContext(Dispatchers.IO) {
            val allReadable = uris.all { uri ->
                coroutineContext.ensureActive()
                try {
                    uri.scheme == android.content.ContentResolver.SCHEME_CONTENT &&
                        context.contentResolver.openInputStream(uri)?.use { true } == true
                } catch (_: SecurityException) { false }
                catch (_: java.io.IOException) { false }
                catch (_: IllegalArgumentException) { false }
            }
            val isSingleImage = allReadable && uris.size == 1 && run {
                val uri = uris.single()
                val mime = context.contentResolver.getType(uri)
                if (mime != null) {
                    mime.startsWith("image/")
                } else {
                    val name = runCatching {
                        context.contentResolver.query(
                            uri,
                            arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                            null,
                            null,
                            null,
                        )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
                    }.getOrNull()
                    name != null && AttachedFiles.mimeOf(name).startsWith("image/")
                }
            }
            allReadable to isSingleImage
        }
        when {
            !matches() -> { toast(targetError); clear() }
            !readable -> { toast(accessError); clear() }
            uris.size != 1 || !singleIsImage -> {
                viewModel.addAttachmentsFromUrisImpl(uris, context, ::matches)
                clear()
            }
            else -> verified = true
        }
    }
    if (verified && uris?.size == 1 && request != null) {
        // Keep a visible annotation session tied to the original draft even while the user is editing it.
        val destinations = remember(viewModel) {
            viewModel.currentConversation.map { viewModel.screenshotDraftTarget() }.distinctUntilChanged()
        }
        val currentDestination by destinations.collectAsStateWithLifecycle(initialValue = request.target)
        LaunchedEffect(currentDestination, expectedToken) {
            if (!matches()) {
                toast(targetError)
                clear()
            }
        }
        key(expectedToken) {
            ScreenshotAnnotationDialog(
                uri = uris.single(),
                allowsMarkup = !viewModel.isAcpActive ||
                    request.target.focus.first != null,
                onDismiss = ::clear,
                onAddOriginal = {
                    if (matches()) viewModel.addAttachmentsFromUrisImpl(uris, context, ::matches)
                    else toast(targetError)
                    clear()
                },
                onSave = { bitmap, boxes ->
                    if (matches()) {
                        val bytes = withContext(Dispatchers.IO) { renderScreenshot(bitmap, boxes) }
                        if (matches()) viewModel.addAnnotatedScreenshotToDraft(context, request.target.focus, bytes, ::matches)
                        else toast(targetError)
                    } else toast(targetError)
                    clear()
                },
            )
        }
    }
    return {
        if (token == null && returned == null) {
            val launchRequest = ScreenshotPickerRequest(target = viewModel.screenshotDraftTarget())
            viewModel.screenshotPickerRequest = launchRequest
            token = launchRequest.token
            try {
                launcher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
            } catch (_: android.content.ActivityNotFoundException) {
                toast(accessError)
                clear()
            }
        }
    }
}

private suspend fun ChatViewModel.addAnnotatedScreenshotToDraft(
    context: Context,
    focus: Pair<String?, Long>,
    bytes: ByteArray,
    sameDestination: () -> Boolean,
) {
    prepareAttachments(focus) {
        check(!isAcpActive || focus.first != null)
        val attachment = withContext(Dispatchers.IO) { ChatAttachment(
            id = newAttachmentId(),
            name = "annotated-screenshot.jpg",
            path = "",
            isImage = true,
            size = bytes.size.toLong(),
            mimeType = "image/jpeg",
            base64 = Base64.encodeToString(bytes, Base64.NO_WRAP),
        ) }
        if (!sameDestination()) { notifyAttachmentFocusChanged(); return@prepareAttachments }
        val caller = currentCoroutineContext()
        caller.ensureActive()
        withContext(NonCancellable) {
            val saved = withContext(Dispatchers.IO) {
                AttachedFiles.saveLocal(context, attachment, bytes.inputStream())
            }
            if (caller.isActive && attachmentFocus() == focus && sameDestination()) _attachments.update { it + saved }
            else {
                withContext(Dispatchers.IO) { AttachedFiles.discardLocal(context, saved) }
                if (caller.isActive) notifyAttachmentFocusChanged()
            }
        }
        caller.ensureActive()
    }
}

private fun decodeScreenshot(context: Context, uri: Uri): Bitmap =
    ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val largest = maxOf(info.size.width, info.size.height)
        require(largest > 0)
        val scale = minOf(1f, ImageShrinker.MAX_SIDE.toFloat() / largest)
        decoder.setTargetSize((info.size.width * scale).roundToInt().coerceAtLeast(1),
            (info.size.height * scale).roundToInt().coerceAtLeast(1))
    }

@Composable
private fun ScreenshotAnnotationDialog(
    uri: Uri,
    allowsMarkup: Boolean,
    onDismiss: () -> Unit,
    onAddOriginal: () -> Unit,
    onSave: suspend (Bitmap, List<ScreenshotBox>) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var source by remember { mutableStateOf<Bitmap?>(null) }
    var boxes by remember { mutableStateOf(emptyList<ScreenshotBox>()) }
    var loading by remember { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    var saveFailed by remember { mutableStateOf(false) }
    LaunchedEffect(uri) {
        source = withContext(Dispatchers.IO) {
            try { decodeScreenshot(context, uri) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { null }
        }
        loading = false
    }
    val colors = MaterialTheme.colorScheme
    val interactionAccent = chatContentColors().interaction
    val isDark = isAppInDarkTheme()
    val statusText = when {
        loading -> stringResource(R.string.screenshot_annotation_loading)
        source == null -> stringResource(R.string.screenshot_annotation_preview_failed)
        saveFailed -> stringResource(R.string.screenshot_annotation_save_failed)
        !allowsMarkup -> stringResource(R.string.screenshot_annotation_unsupported)
        boxes.isNotEmpty() -> stringResource(R.string.screenshot_annotation_hint_marked, boxes.size, MAX_SCREENSHOT_BOXES)
        else -> stringResource(R.string.screenshot_annotation_hint)
    }
    val focusMotion = rememberDsFocusOverlayState()
    val latestDismiss by rememberUpdatedState(onDismiss)
    val dismissWithMotion = { if (!saving) focusMotion.dismiss { latestDismiss() } }
    DsFullScreenDialog(
        onDismissRequest = { if (!saving) latestDismiss() },
        dismissOnBackPress = !saving,
        focusOverlayMotion = focusMotion,
    ) {
        // ui-native: 交互式截图标注画布
        DsPageFrame(
            focusOverlayMotion = focusMotion,
            overlayHeader = false,
            header = {
                DsTopBar(
                    title = stringResource(R.string.screenshot_annotation_title),
                    navigationIcon = DsRoundedIcons.Close,
                    navigationDescription = stringResource(R.string.accounts_ui_cancel),
                    onNavigateBack = dismissWithMotion,
                    scrolled = false,
                    titleTrailing = if (boxes.isNotEmpty()) {
                        {
                            Text(
                                text = "${boxes.size}/$MAX_SCREENSHOT_BOXES",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = interactionAccent,
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(interactionAccent.copy(alpha = if (isDark) 0.18f else 0.10f))
                                    .padding(horizontal = 7.dp, vertical = 2.dp),
                            )
                        }
                    } else null,
                    actions = {
                        DsTopBarIconButton(
                            icon = DsRoundedIcons.Undo,
                            contentDescription = stringResource(R.string.screenshot_annotation_undo),
                            enabled = boxes.isNotEmpty() && !saving,
                            onClick = { boxes = boxes.dropLast(1) },
                        )
                    },
                )
            },
            footer = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (saveFailed) colors.error else colors.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (boxes.isEmpty()) {
                        DsButton(
                            text = stringResource(R.string.screenshot_annotation_original),
                            onClick = onAddOriginal,
                            enabled = !loading && !saving,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            DsButton(
                                text = stringResource(R.string.screenshot_annotation_original_short),
                                onClick = onAddOriginal,
                                enabled = !loading && !saving,
                                modifier = Modifier.weight(1f),
                                kind = DsButtonKind.SECONDARY,
                            )
                            DsButton(
                                text = stringResource(R.string.screenshot_annotation_add),
                                modifier = Modifier.weight(1.35f),
                                loading = saving,
                                enabled = allowsMarkup,
                                onClick = {
                                    val bitmap = source ?: return@DsButton
                                    val marks = boxes
                                    saving = true
                                    saveFailed = false
                                    scope.launch {
                                        try {
                                            onSave(bitmap, marks)
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (_: Exception) {
                                            saveFailed = true
                                        } finally {
                                            saving = false
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            },
        ) {
            val stageShape = RoundedCornerShape(AgclioDesign.radii.lg)
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .clip(stageShape)
                    .background(colors.surfaceContainerLow)
                    .border(AgclioDesign.borders.hairline, colors.outlineVariant.copy(alpha = 0.45f), stageShape)
                    .padding(12.dp),
                contentAlignment = Alignment.Center,
            ) {
                when {
                    loading -> {
                        DsBlockScanIndicator(
                            color = colors.onSurfaceVariant,
                            blockCount = 3,
                            blockWidth = 4.dp,
                            blockHeight = 7.dp,
                            blockSpacing = 2.dp,
                            lift = 2.dp,
                            cornerRadius = 1.5.dp,
                        )
                    }
                    source != null -> {
                        ScreenshotCanvas(source!!, boxes, allowsMarkup && !saving) { box ->
                            if (boxes.size < MAX_SCREENSHOT_BOXES) boxes = boxes + box
                        }
                    }
                    else -> {
                        Text(
                            text = stringResource(R.string.screenshot_annotation_preview_failed),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ScreenshotCanvas(
    bitmap: Bitmap,
    boxes: List<ScreenshotBox>,
    enabled: Boolean,
    onBox: (ScreenshotBox) -> Unit,
) {
    var start by remember(enabled, boxes.size) { mutableStateOf<Offset?>(null) }
    var end by remember(enabled, boxes.size) { mutableStateOf<Offset?>(null) }
    val currentOnBox by rememberUpdatedState(onBox)
    val markPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG) }
    val image = remember(bitmap) { bitmap.asImageBitmap() }
    val frameShape = RoundedCornerShape(12.dp)
    val frameBorder = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
    BoxWithConstraints(
        Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        val ratio = bitmap.width.toFloat() / bitmap.height
        val imageWidth = minOf(maxWidth, maxHeight * ratio).coerceAtLeast(1.dp)
        val imageHeight = (imageWidth / ratio).coerceAtLeast(1.dp)
        Box(
            Modifier
                .size(imageWidth, imageHeight)
                .clip(frameShape)
                .border(AgclioDesign.borders.hairline, frameBorder, frameShape)
                .pointerInput(enabled, boxes.size) {
                    if (!enabled || boxes.size >= MAX_SCREENSHOT_BOXES) return@pointerInput
                    fun Offset.normalized() = Offset(x / size.width, y / size.height)
                    detectDragGestures(
                        onDragStart = { start = it.normalized(); end = start },
                        onDragEnd = {
                            start?.let { a -> end?.let { b -> screenshotBox(a, b)?.let(currentOnBox) } }
                            start = null
                            end = null
                        },
                        onDragCancel = { start = null; end = null },
                    ) { change, _ ->
                        end = change.position.normalized()
                        change.consume()
                    }
                }
        ) {
            Image(image, contentDescription = stringResource(R.string.screenshot_annotation_preview),
                modifier = Modifier.fillMaxSize())
            androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
                val inFlight = start?.let { a -> end?.let { b -> screenshotBox(a, b) } }
                val marks = if (inFlight == null) boxes else boxes + inFlight
                drawContext.canvas.nativeCanvas.let { canvas ->
                    drawMarks(canvas, size.width, size.height, marks, markPaint)
                }
            }
        }
    }
}

private fun renderScreenshot(source: Bitmap, boxes: List<ScreenshotBox>): ByteArray {
    val copy = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
    try {
        val canvas = android.graphics.Canvas(copy)
        canvas.drawColor(android.graphics.Color.WHITE)
        canvas.drawBitmap(source, 0f, 0f, null)
        drawMarks(canvas, copy.width.toFloat(), copy.height.toFloat(), boxes, Paint(Paint.ANTI_ALIAS_FLAG))
        return ImageShrinker.fromBitmap(copy).bytes
    } finally {
        copy.recycle()
    }
}

private fun drawMarks(canvas: android.graphics.Canvas, width: Float, height: Float, boxes: List<ScreenshotBox>, paint: Paint) {
    val scale = minOf(width, height)
    val radius = (scale * .035f).coerceAtLeast(4f)
    val stroke = (scale * .008f).coerceAtLeast(1f)
    val red = android.graphics.Color.rgb(199, 35, 53)
    val white = android.graphics.Color.WHITE
    boxes.forEachIndexed { index, box ->
        val left = box.left * width
        val top = box.top * height
        val right = box.right * width
        val bottom = box.bottom * height
        paint.style = Paint.Style.STROKE
        paint.color = white
        paint.strokeWidth = stroke * 1.8f
        canvas.drawRect(left, top, right, bottom, paint)
        paint.color = red
        paint.strokeWidth = stroke
        canvas.drawRect(left, top, right, bottom, paint)
        val x = left.coerceIn(radius.coerceAtMost(width / 2), (width - radius).coerceAtLeast(width / 2))
        val y = top.coerceIn(radius.coerceAtMost(height / 2), (height - radius).coerceAtLeast(height / 2))
        paint.style = Paint.Style.FILL
        canvas.drawCircle(x, y, radius, paint)
        paint.color = white
        paint.textAlign = Paint.Align.CENTER
        paint.textSize = radius * 1.4f
        paint.isFakeBoldText = true
        canvas.drawText((index + 1).toString(), x, y - (paint.ascent() + paint.descent()) / 2, paint)
    }
}
