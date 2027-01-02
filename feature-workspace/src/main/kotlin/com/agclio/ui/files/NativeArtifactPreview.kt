package com.agclio.ui.files

import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppMotion
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.agclio.core.resources.R
import com.agclio.data.files.FileKind
import com.agclio.data.files.FileOpener
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.components.ChatToastType
import com.agclio.ui.designsystem.*
import com.agclio.ui.designsystem.rememberDsFocusOverlayState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

internal data class NativeArtifactPreview(val file: File, val name: String, val kind: FileKind)

@Composable
internal fun NativeArtifactPreviewDialog(preview: NativeArtifactPreview, onDismiss: () -> Unit) {
    val context = LocalContext.current

    val focusMotion = rememberDsFocusOverlayState(preview.name)
    val latestDismiss by rememberUpdatedState(onDismiss)
    val dismissWithMotion = { focusMotion.dismiss { latestDismiss() } }

    DsFullScreenDialog(
        onDismissRequest = { latestDismiss() },
        focusOverlayMotion = focusMotion,
    ) {
        DsPageFrame(
            focusOverlayMotion = focusMotion,
            containerColor = MaterialTheme.colorScheme.background,
            overlayHeader = true,
            header = {
                DsTopBar(
                    title = preview.name,
                    navigationIcon = DsIconKind.Close.vector,
                    navigationDescription = stringResource(R.string.accounts_ui_close),
                    onNavigateBack = dismissWithMotion,
                    containerColor = MaterialTheme.colorScheme.background
                )
            },
            footer = {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .dsEdgeMaterial(
                            base = MaterialTheme.colorScheme.background,
                            edge = DsEdge.Bottom,
                            backdrop = true,
                            solidFraction = 0.24f
                        )
                        .padding(horizontal = 12.dp, vertical = 12.dp)
                ) {
                    DsActionPair(
                        secondaryLabel = stringResource(R.string.workspace_file_share),
                        primaryLabel = stringResource(if (preview.kind == FileKind.APK) R.string.workspace_file_install_app else R.string.file_link_handler_open_with),
                        onSecondary = {
                            runCatching { FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", preview.file) }
                                .onSuccess { FileOpener.share(context, listOf(it to preview.name))?.let { msg -> AppToastHelper.showToast(msg, ChatToastType.ERROR) } }
                                .onFailure { AppToastHelper.showToast(it.message.orEmpty(), ChatToastType.ERROR) }
                        },
                        onPrimary = {
                            runCatching { FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", preview.file) }
                                .onSuccess { FileOpener.view(context, it, preview.name)?.let { msg -> AppToastHelper.showToast(msg, ChatToastType.ERROR) } }
                                .onFailure { AppToastHelper.showToast(it.message.orEmpty(), ChatToastType.ERROR) }
                        }
                    )
                }
            }
        ) {
            val headerHeight = LocalPageHeaderHeight.current
            val footerHeight = LocalPageFooterHeight.current
            if (preview.kind == FileKind.PDF) {
                PdfArtifactContent(
                    file = preview.file,
                    topPadding = headerHeight,
                    bottomPadding = footerHeight
                )
            } else {
                ApkArtifactContent(
                    file = preview.file,
                    topPadding = headerHeight,
                    bottomPadding = footerHeight
                )
            }
        }
    }
}

private data class PdfPage(val bitmap: Bitmap, val count: Int)

@Composable
private fun PdfArtifactContent(file: File, topPadding: Dp, bottomPadding: Dp) {
    var page by remember(file) { mutableIntStateOf(0) }
    var previousPage by remember(file) { mutableIntStateOf(0) }
    val pageDirection = if (page >= previousPage) 1 else -1
    SideEffect { previousPage = page }
    val requestedPage = page
    val result by key(file, requestedPage) {
        produceState<Result<PdfPage>?>(null) {
            value = withContext(Dispatchers.IO) {
                runCatching {
                    val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                    val renderer = try { PdfRenderer(descriptor) } catch (e: Exception) { descriptor.close(); throw e }
                    renderer.use { pdf ->
                        pdf.openPage(requestedPage).use { p ->
                            val scale = minOf(1600f / p.width.coerceAtLeast(1), 2200f / p.height.coerceAtLeast(1), 2f)
                            val bitmap = Bitmap.createBitmap((p.width * scale).toInt().coerceAtLeast(1), (p.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                            bitmap.eraseColor(android.graphics.Color.WHITE)
                            p.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            PdfPage(bitmap, pdf.pageCount)
                        }
                    }
                }
            }
        }
    }
    var knownPageCount by remember(file) { mutableIntStateOf(0) }
    val shown = result?.getOrNull()
    if (shown != null && shown.count > 0) {
        knownPageCount = shown.count
    }
    Column(
        Modifier
            .fillMaxSize()
            .padding(bottom = bottomPadding),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = 12.dp, end = 12.dp, top = topPadding + 8.dp, bottom = 8.dp),
            contentAlignment = Alignment.Center
        ) {
            DsMorphingContent(
                targetState = requestedPage to result,
                direction = { from, to -> to.first.compareTo(from.first) },
                contentAlignment = Alignment.Center,
                modifier = Modifier.fillMaxWidth(),
                label = "pdf_artifact_page"
            ) { (_, response) ->
                val rendered = response?.getOrNull()
                when {
                    rendered != null -> Image(
                        rendered.bitmap.asImageBitmap(),
                        contentDescription = null,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    response == null -> DsActivityIndicator()
                    else -> Text(stringResource(R.string.agclio_artifact_invalid_pdf))
                }
            }
        }
        DsExpandableContent(expanded = knownPageCount > 0, modifier = Modifier.fillMaxWidth()) {
            val totalPages = knownPageCount.coerceAtLeast(1)
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                DsButton(stringResource(R.string.agclio_artifact_previous), onClick = { page-- }, enabled = page > 0, kind = DsButtonKind.TEXT)
                DsRollingText(
                    text = stringResource(R.string.agclio_artifact_page, page + 1, totalPages),
                    direction = pageDirection,
                )
                DsButton(stringResource(R.string.agclio_artifact_next), onClick = { page++ }, enabled = page + 1 < totalPages, kind = DsButtonKind.TEXT)
            }
        }
    }
}

@Composable
private fun ApkArtifactContent(file: File, topPadding: Dp, bottomPadding: Dp) {
    val context = LocalContext.current
    var result by remember(file) { mutableStateOf<Result<android.content.pm.PackageInfo?>?>(null) }
    LaunchedEffect(file) {
        result = withContext(Dispatchers.IO) {
            runCatching { context.packageManager.getPackageArchiveInfo(file.absolutePath,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong())) }
        }
    }
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(
                start = 12.dp,
                end = 12.dp,
                top = topPadding + 8.dp,
                bottom = bottomPadding + 8.dp
            ),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        val loaded = result
        val pkg = loaded?.getOrNull()
        val apkState = when {
            loaded == null -> 0
            pkg == null -> 1
            else -> 2
        }
        DsMorphingContent(
            targetState = apkState,
            modifier = Modifier.fillMaxWidth(),
            label = "apk_artifact_content"
        ) { state ->
            when (state) {
                0 -> DsLoadingRow(label = stringResource(R.string.explorer_dialogs_reading))
                1 -> Text(stringResource(R.string.agclio_artifact_invalid_apk))
                else -> {
                    val info = pkg ?: return@DsMorphingContent
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        DsGroupedCard {
                            DsSettingsRow(title = stringResource(R.string.agclio_artifact_package), subtitle = info.packageName)
                            DsSettingsRow(title = stringResource(R.string.agclio_artifact_version), subtitle = "${info.versionName.orEmpty()} (${info.longVersionCode})")
                        }
                        Text(stringResource(R.string.agclio_artifact_permissions), style = MaterialTheme.typography.titleMedium)
                        info.requestedPermissions.orEmpty().forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                    }
                }
            }
        }
    }
}
