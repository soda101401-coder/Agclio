package ai.antigem.ui.files

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.core.content.FileProvider
import ai.antigem.data.files.ExplorerEntry
import ai.antigem.data.files.ExplorerPrefs
import ai.antigem.data.files.ExplorerSide
import ai.antigem.data.files.ExplorerSource
import ai.antigem.data.files.PhoneSource
import ai.antigem.data.files.FileKind
import ai.antigem.data.files.FileKinds
import ai.antigem.data.files.FileOpener
import ai.antigem.data.files.FileProbe
import ai.antigem.data.files.IdeFileLauncher
import ai.antigem.data.files.OpenChoice
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.components.FullscreenVideo
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsProgress
import ai.antigem.ui.designsystem.dsGroupedCardColor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

/**
 * Opens file paths tapped outside the Files screen (chat messages, tool output, artifacts). Text opens straight in the
 * code editor; anything else (video, audio, PDF, archive, binary) shows the same "Open with" sheet as Files, so a video
 * plays in the user's own player instead of being loaded into the editor. Text vs not-text is read from the file's
 * first bytes, not its extension. Draw [FileLinkOpenerHost] once next to where [open] is called.
 */
@Stable
class FileLinkOpener internal constructor(private val context: Context, private val scope: CoroutineScope) {

    internal var onOpenedInIde: () -> Unit = {}
    internal var onPreviewMarkdown: (path: String) -> Unit = {}
    internal var onShowFolder: ((path: String) -> Unit)? = null

    internal var busy by mutableStateOf<String?>(null)
    internal var progress by mutableStateOf<Float?>(null)
    internal var sheet by mutableStateOf<SheetRequest?>(null)
    internal var archive by mutableStateOf<FileProbe.Result.Found?>(null)
    internal var extractTo by mutableStateOf<FileProbe.Result.Found?>(null)
    /** A picture shown in the built-in viewer (the same one as for images in a chat). */
    internal var image by mutableStateOf<FileProbe.Result.Found?>(null)
    internal var document by mutableStateOf<NativeArtifactPreview?>(null)
    private var job: Job? = null

    internal data class SheetRequest(
        val file: FileProbe.Result.Found, val ide: Boolean = true, val onAttach: (() -> Unit)? = null,
    )

    /** A tapped path: text opens in the editor, anything else asks how to open it. */
    fun open(path: String, line: Int? = null, column: Int = 1) = start(path, alwaysAsk = false, line = line, column = column)

    /** Always shows the choices, text files included ("Open with…"). */
    fun openWith(path: String) = start(path, alwaysAsk = true)

    fun openWith(path: String, onAttach: () -> Unit) =
        start(path, alwaysAsk = true, onAttach = onAttach)

    private fun start(
        path: String, alwaysAsk: Boolean, line: Int? = null, column: Int = 1, onAttach: (() -> Unit)? = null,
    ) {
        if (job?.isActive == true) return
        val name = path.trimEnd('/').substringAfterLast('/').ifBlank { path }
        job = scope.launch {
            busy = context.getString(R.string.workspace_file_opening, name)
            progress = null
            val r = try { FileProbe.probe(path) } finally { busy = null }
            when (r) {
                is FileProbe.Result.Unavailable -> toast(r.message)
                is FileProbe.Result.Folder -> onShowFolder?.invoke(r.path) ?: toast(context.getString(R.string.workspace_file_is_folder, name))
                is FileProbe.Result.Found -> {
                    val remembered = ExplorerPrefs.rememberedChoice(FileKinds.extOf(r.name))
                    when {
                        alwaysAsk || FileKinds.of(r.name) == FileKind.APK -> sheet = SheetRequest(r, onAttach = onAttach)
                        FileKinds.of(r.name) == FileKind.MARKDOWN && r.textual && line == null -> onPreviewMarkdown(r.path)
                        r.textual -> openInIde(r, force = false, line = line, column = column)
                        remembered != null && (remembered != OpenChoice.PREVIEW || canPreview(r)) -> performNow(r, remembered)
                        else -> sheet = SheetRequest(r)
                    }
                }
            }
        }
    }

    /** Phone files use the native ZIP implementation; managed archives use their own file service. */
    internal fun canPreview(f: FileProbe.Result.Found): Boolean =
        FileKinds.of(f.name) == FileKind.PDF || FileKinds.extOf(f.name) == "apk" || f.textual || FileKinds.of(f.name) == FileKind.MARKDOWN || FileKinds.of(f.name) == FileKind.VIDEO || FileKinds.of(f.name) == FileKind.IMAGE ||
            !f.local || FileKinds.extOf(f.name).equals("zip", ignoreCase = true)

    internal fun perform(f: FileProbe.Result.Found, choice: OpenChoice) = launchJob { performNow(f, choice) }

    private suspend fun performNow(f: FileProbe.Result.Found, choice: OpenChoice) {
        when (choice) {
            // the sheet already warned when it is not text, so no second question
            OpenChoice.IDE -> openInIde(f, force = true)
            OpenChoice.EXTERNAL -> openExternal(f)
            OpenChoice.SHARE -> share(f)
            OpenChoice.PREVIEW -> when (FileKinds.of(f.name)) {
                FileKind.MARKDOWN -> onPreviewMarkdown(f.path)
                FileKind.VIDEO -> FullscreenVideo.play(context, f.path, f.name)
                FileKind.IMAGE -> image = f
                FileKind.PDF -> previewDocument(f)
                FileKind.APK -> if (FileKinds.extOf(f.name) == "apk") previewDocument(f) else openExternal(f)
                else -> if (f.textual) openInIde(f, force = false) else {
                    if (f.local) PhoneSource.init(context)
                    archive = f
                }
            }
        }
    }

    private suspend fun previewDocument(f: FileProbe.Result.Found) {
        busy = context.getString(R.string.workspace_file_prepare, f.name)
        progress = null
        val result = try {
            FileOpener.materialize(context, f.path, f.size, local = f.local) { progress = it }
        } finally { busy = null }
        result.onSuccess { document = NativeArtifactPreview(it, f.name, FileKinds.of(f.name)) }
            .onFailure { toast(it.message ?: context.getString(R.string.workspace_file_could_not_open, f.name)) }
    }

    private suspend fun share(f: FileProbe.Result.Found) {
        busy = context.getString(R.string.workspace_file_prepare, f.name)
        progress = null
        val uri = try { uriOf(f) } finally { busy = null }
        uri.onSuccess { FileOpener.share(context, listOf(it to f.name))?.let(::toast) }
            .onFailure { toast(it.message ?: context.getString(R.string.workspace_file_could_not_share, f.name)) }
    }

    /** A content uri other apps can read: a file on this phone directly, a bridge file copied here first. */
    private suspend fun uriOf(f: FileProbe.Result.Found) =
        if (f.local) runCatching { FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", File(f.path)) }
        else FileOpener.uriFor(context, f.path, f.size) { progress = it }

    private fun launchJob(block: suspend () -> Unit) {
        if (job?.isActive == true) return
        job = scope.launch { block() }
    }

    private suspend fun openInIde(f: FileProbe.Result.Found, force: Boolean, line: Int? = null, column: Int = 1) {
        busy = context.getString(R.string.workspace_file_opening, f.name)
        progress = null
        val outcome = try {
            if (f.local) IdeFileLauncher.openLocal(f.path, f.name, f.size, f.textual, f.mime, force)
            else IdeFileLauncher.open(f.path, f.name, f.size, force, textual = f.textual)
        } finally {
            busy = null
        }
        when (outcome) {
            is IdeFileLauncher.Outcome.Opened -> {
                if (line != null) ai.antigem.data.daemon.IdeDaemonManager.requestSourceLocation(f.path, line, column)
                onOpenedInIde()
            }
            // the bridge read it and found binary content after all
            is IdeFileLauncher.Outcome.NeedsConfirm -> sheet = SheetRequest(f.copy(textual = false))
            is IdeFileLauncher.Outcome.Failed -> {
                toast(outcome.message)
                // too big for the editor: another app may still open it
                if (!IdeFileLauncher.fitsEditor(f.name, f.size, f.textual)) sheet = SheetRequest(f, ide = false)
            }
        }
    }

    private suspend fun openExternal(f: FileProbe.Result.Found) {
        busy = context.getString(R.string.workspace_file_prepare, f.name)
        progress = null
        val uri = try { uriOf(f) } finally { busy = null }
        uri.onSuccess { FileOpener.view(context, it, f.name, contentMime = f.mime)?.let(::toast) }
            .onFailure { toast(it.message ?: context.getString(R.string.workspace_file_could_not_open, f.name)) }
    }

    internal fun extract(f: FileProbe.Result.Found, targetDir: String?) = launchJob {
        busy = context.getString(R.string.workspace_file_extracting, f.name)
        progress = null
        val r = try {
            if (f.local) PhoneSource.init(context)
            ExplorerSource.of(if (f.local) ExplorerSide.PHONE else ExplorerSide.BRIDGE).extract(f.path, targetDir)
        } finally { busy = null }
        if (r.ok) {
            AppToastHelper.showToast(context.getString(R.string.workspace_file_extracted, r.count), ChatToastType.SUCCESS)
            // The existing navigation callback addresses the managed file browser only.
            if (!f.local) r.path?.let { dir -> onShowFolder?.invoke(dir) }
        } else {
            toast(r.error ?: context.getString(R.string.workspace_file_extract_failed))
        }
    }

    internal fun cancel() {
        job?.cancel()
        busy = null
        progress = null
    }

    private fun toast(message: String) = AppToastHelper.showToast(message, ChatToastType.ERROR)
}

/**
 * [onOpenedInIde] runs after a file opened in the editor (switch to the IDE). [onPreviewMarkdown] shows the Markdown
 * viewer. [onShowFolder] opens a folder in Files; without it, tapping a folder path just says it is a folder.
 */
@Composable
fun rememberFileLinkOpener(
    onOpenedInIde: () -> Unit,
    onPreviewMarkdown: (path: String) -> Unit,
    onShowFolder: ((path: String) -> Unit)? = null
): FileLinkOpener {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val opener = remember(context, scope) { FileLinkOpener(context, scope) }
    opener.onOpenedInIde = onOpenedInIde
    opener.onPreviewMarkdown = onPreviewMarkdown
    opener.onShowFolder = onShowFolder
    return opener
}

@Composable
fun FileLinkOpenerHost(opener: FileLinkOpener) {
    opener.sheet?.let { req ->
        val f = req.file
        val entry = remember(f) { ExplorerEntry(f.name, f.path, isDir = false, size = f.size) }
        OpenWithSheet(
            entry = entry,
            ideAvailable = req.ide,
            contentIsText = f.textual,
            allowPreview = opener.canPreview(f),
            nativeDocumentPreview = true,
            onAttach = req.onAttach?.let { attach -> { opener.sheet = null; attach() } },
            onChoose = { choice, rememberIt ->
                opener.sheet = null
                val ext = FileKinds.extOf(f.name)
                if (rememberIt && ext.isNotBlank()) {
                    ExplorerPrefs.rememberChoice(ext, choice)
                    AppToastHelper.showToast(".$ext 文件现在用「${choice.label}」打开。可在 文件 › 排序与视图 里修改。", ChatToastType.INFO)
                }
                opener.perform(f, choice)
            },
            onDismiss = { opener.sheet = null }
        )
    }

    opener.document?.let { preview ->
        NativeArtifactPreviewDialog(preview, onDismiss = { opener.document = null })
    }

    opener.archive?.let { f ->
        val entry = remember(f) { ExplorerEntry(f.name, f.path, isDir = false, size = f.size) }
        ArchiveSheet(
            entry = entry,
            onExtractHere = { opener.archive = null; opener.extract(f, null) },
            onExtractTo = { opener.archive = null; opener.extractTo = f },
            onDismiss = { opener.archive = null },
            side = if (f.local) ExplorerSide.PHONE else ExplorerSide.BRIDGE
        )
    }

    opener.image?.let { f ->
        ai.antigem.ui.components.FullScreenImageDialog(imageUrl = f.path, title = f.name, onDismiss = { opener.image = null })
    }

    opener.extractTo?.let { f ->
        FileExplorerDialog(
            stateKey = "destination",
            initialPath = f.path.substringBeforeLast('/', "").ifBlank { null },
            title = stringResource(R.string.workspace_file_extract_named_to, f.name),
            confirmLabel = stringResource(R.string.workspace_file_extract_here),
            showClipboard = false,
            allowPhoneTab = f.local,
            initialSide = if (f.local) ExplorerSide.PHONE else ExplorerSide.BRIDGE,
            onConfirmFolder = {},
            onConfirmFolderAt = { dest, side ->
                if (side == (if (f.local) ExplorerSide.PHONE else ExplorerSide.BRIDGE)) {
                    opener.extractTo = null
                    opener.extract(f, dest)
                } else {
                    AppToastHelper.showToast("解压目标必须与压缩包位于同一设备。", ChatToastType.ERROR)
                }
            },
            onDismiss = { opener.extractTo = null }
        )
    }

    opener.busy?.let { label ->
        // quick checks finish before this shows, so taps on small files do not flash a dialog
        var visible by remember(label) { mutableStateOf(false) }
        LaunchedEffect(label) {
            delay(350)
            visible = true
        }
        if (visible) BusyDialog(label, opener.progress, onCancel = opener::cancel)
    }
}

@Composable
private fun BusyDialog(label: String, progress: Float?, onCancel: () -> Unit) {
    val density = LocalDensity.current
    val statusBarTop = WindowInsets.statusBars.getTop(density)
    val topOffsetPx = statusBarTop + with(density) { 64.dp.roundToPx() }
    Popup(
        alignment = Alignment.TopCenter,
        offset = IntOffset(0, topOffsetPx),
        properties = PopupProperties(
            focusable = false,
            dismissOnBackPress = false,
            dismissOnClickOutside = false
        )
    ) {
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = dsGroupedCardColor(),
            shadowElevation = AgclioDesign.elevation.floating,
            tonalElevation = 2.dp,
            modifier = Modifier
                .padding(horizontal = 16.dp)
                .widthIn(min = 240.dp, max = 380.dp)
        ) {
            Row(
                modifier = Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                DsMorphingContent(
                    targetState = progress == null,
                    modifier = Modifier.weight(1f),
                    label = "busy_dialog_progress"
                ) { indeterminate ->
                    val p = progress
                    if (indeterminate || p == null) {
                        DsLoadingRow(label = label)
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                label,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.MiddleEllipsis
                            )
                            DsProgress(
                                progress = p,
                                label = stringResource(R.string.file_link_opener_copying_to_this_phone, ((p * 100).toInt()).toString())
                            )
                        }
                    }
                }
                DsButton(
                    text = stringResource(R.string.accounts_ui_cancel),
                    onClick = onCancel,
                    kind = DsButtonKind.TEXT
                )
            }
        }
    }
}
