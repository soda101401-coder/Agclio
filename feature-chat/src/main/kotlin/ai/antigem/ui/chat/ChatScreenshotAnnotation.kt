package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.data.files.AttachedFiles
import ai.antigem.data.files.ImageShrinker
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsModalDialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.net.Uri
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.roundToInt

private data class PickedScreenshot(val uri: Uri, val focus: Pair<String?, Long>)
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
    var pickerFocus by remember { mutableStateOf<Pair<String?, Long>?>(null) }
    var selected by remember { mutableStateOf<PickedScreenshot?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris: List<Uri> ->
        val focus = pickerFocus
        pickerFocus = null
        if (focus != null && uris.isNotEmpty()) {
            if (focus != viewModel.attachmentFocus()) viewModel.notifyAttachmentFocusChanged()
            else if (uris.size == 1) selected = PickedScreenshot(uris.single(), focus)
            else viewModel.addAttachmentsFromUris(uris, context)
        }
    }
    selected?.let { choice ->
        key(choice) {
            ScreenshotAnnotationDialog(
                uri = choice.uri,
                allowsMarkup = !viewModel.isAcpActive ||
                    viewModel.acpBackend.supportsDirectAttachment(choice.focus.first, "image/jpeg"),
                onDismiss = { selected = null },
                onAddOriginal = {
                    selected = null
                    if (viewModel.attachmentFocus() == choice.focus) {
                        viewModel.addAttachmentsFromUris(listOf(choice.uri), context)
                    } else viewModel.notifyAttachmentFocusChanged()
                },
                onSave = { bitmap, boxes ->
                    if (viewModel.attachmentFocus() != choice.focus) {
                        selected = null
                        viewModel.notifyAttachmentFocusChanged()
                    } else {
                        val bytes = withContext(Dispatchers.IO) { renderScreenshot(bitmap, boxes) }
                        if (viewModel.attachmentFocus() != choice.focus) {
                            selected = null
                            viewModel.notifyAttachmentFocusChanged()
                        } else {
                            viewModel.addAnnotatedScreenshotToDraft(context, choice.focus, bytes)
                            selected = null
                        }
                    }
                },
            )
        }
    }
    return {
        pickerFocus = viewModel.attachmentFocus()
        launcher.launch("image/*")
    }
}

private suspend fun ChatViewModel.addAnnotatedScreenshotToDraft(
    context: Context,
    focus: Pair<String?, Long>,
    bytes: ByteArray,
) {
    prepareAttachments(focus) {
        check(!isAcpActive || acpBackend.supportsDirectAttachment(focus.first, "image/jpeg"))
        val attachment = ChatAttachment(
            id = newAttachmentId(),
            name = "annotated-screenshot.jpg",
            path = "",
            isImage = true,
            size = bytes.size.toLong(),
            mimeType = "image/jpeg",
            base64 = Base64.encodeToString(bytes, Base64.NO_WRAP),
        )
        withContext(NonCancellable) {
            val saved = withContext(Dispatchers.IO) {
                AttachedFiles.saveLocal(context, attachment, bytes.inputStream())
            }
            if (attachmentFocus() == focus) _attachments.update { it + saved }
            else {
                withContext(Dispatchers.IO) { AttachedFiles.discardLocal(context, saved) }
                notifyAttachmentFocusChanged()
            }
        }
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
            runCatching { decodeScreenshot(context, uri) }.getOrNull()
        }
        loading = false
    }
    DsModalDialog(onDismissRequest = { if (!saving) onDismiss() }, modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(stringResource(R.string.screenshot_annotation_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(when {
                loading -> R.string.screenshot_annotation_loading
                source == null -> R.string.screenshot_annotation_preview_failed
                saveFailed -> R.string.screenshot_annotation_save_failed
                !allowsMarkup -> R.string.screenshot_annotation_unsupported
                else -> R.string.screenshot_annotation_hint
            }), style = MaterialTheme.typography.bodyMedium)
            source?.let { bitmap ->
                ScreenshotCanvas(bitmap, boxes, allowsMarkup && !saving) { box ->
                    if (boxes.size < MAX_SCREENSHOT_BOXES) boxes = boxes + box
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DsButton(stringResource(R.string.screenshot_annotation_undo),
                    onClick = { boxes = boxes.dropLast(1) }, enabled = boxes.isNotEmpty() && !saving,
                    modifier = Modifier.weight(1f), kind = DsButtonKind.SECONDARY)
                DsButton(stringResource(R.string.accounts_ui_cancel), onDismiss,
                    enabled = !saving, modifier = Modifier.weight(1f), kind = DsButtonKind.SECONDARY)
            }
            if (boxes.isEmpty()) {
                DsButton(stringResource(R.string.screenshot_annotation_original), onAddOriginal,
                    enabled = !loading && !saving, modifier = Modifier.fillMaxWidth())
            } else {
                DsButton(stringResource(R.string.screenshot_annotation_add), modifier = Modifier.fillMaxWidth(),
                    loading = saving, enabled = allowsMarkup, onClick = {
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
                    })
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
    var start by remember { mutableStateOf<Offset?>(null) }
    var end by remember { mutableStateOf<Offset?>(null) }
    val currentOnBox by rememberUpdatedState(onBox)
    BoxWithConstraints(
        Modifier.fillMaxWidth().height(250.dp),
        contentAlignment = Alignment.Center,
    ) {
        val ratio = bitmap.width.toFloat() / bitmap.height
        val imageWidth = minOf(maxWidth, maxHeight * ratio)
        val imageHeight = imageWidth / ratio
        Box(Modifier.size(imageWidth, imageHeight).pointerInput(enabled, boxes.size) {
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
        }) {
            Image(bitmap.asImageBitmap(), contentDescription = stringResource(R.string.screenshot_annotation_preview),
                modifier = Modifier.fillMaxSize())
            androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
                val inFlight = start?.let { a -> end?.let { b -> screenshotBox(a, b) } }
                val marks = if (inFlight == null) boxes else boxes + inFlight
                drawContext.canvas.nativeCanvas.let { canvas ->
                    drawMarks(canvas, size.width, size.height, marks)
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
        drawMarks(canvas, copy.width.toFloat(), copy.height.toFloat(), boxes)
        return ByteArrayOutputStream().use { bytes ->
            check(copy.compress(Bitmap.CompressFormat.JPEG, 90, bytes))
            bytes.toByteArray()
        }
    } finally {
        copy.recycle()
    }
}

private fun drawMarks(canvas: android.graphics.Canvas, width: Float, height: Float, boxes: List<ScreenshotBox>) {
    val scale = minOf(width, height)
    val radius = (scale * .035f).coerceAtLeast(4f)
    val stroke = (scale * .008f).coerceAtLeast(1f)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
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
