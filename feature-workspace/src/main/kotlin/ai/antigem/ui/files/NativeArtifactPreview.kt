package ai.antigem.ui.files

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.content.pm.PackageManager
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import ai.antigem.ui.designsystem.DsModalDialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import ai.antigem.core.resources.R
import ai.antigem.data.files.FileKind
import ai.antigem.data.files.FileOpener
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.designsystem.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

internal data class NativeArtifactPreview(val file: File, val name: String, val kind: FileKind)

@Composable
internal fun NativeArtifactPreviewDialog(preview: NativeArtifactPreview, onDismiss: () -> Unit) {
    val context = LocalContext.current
    DsModalDialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        ai.antigem.theme.ApplyDialogSystemBars(MaterialTheme.colorScheme.background)
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().displayCutoutPadding().padding(12.dp)) {
                DsTopBar(title = preview.name, navigationIcon = DsIconKind.Close.vector,
                    navigationDescription = stringResource(R.string.accounts_ui_close), onNavigateBack = onDismiss)
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    if (preview.kind == FileKind.PDF) PdfArtifactContent(preview.file)
                    else ApkArtifactContent(preview.file)
                }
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
    }
}

private data class PdfPage(val bitmap: Bitmap, val count: Int)

@Composable
private fun PdfArtifactContent(file: File) {
    var page by remember(file) { mutableIntStateOf(0) }
    val result by produceState<Result<PdfPage>?>(null, file, page) {
        value = null
        value = withContext(Dispatchers.IO) {
            runCatching {
                val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                val renderer = try { PdfRenderer(descriptor) } catch (e: Exception) { descriptor.close(); throw e }
                renderer.use { pdf ->
                    pdf.openPage(page).use { p ->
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
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        val shown = result?.getOrNull()
        Box(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()), contentAlignment = Alignment.Center) {
            when {
                shown != null -> Image(shown.bitmap.asImageBitmap(), contentDescription = null, modifier = Modifier.fillMaxWidth())
                result == null -> DsActivityIndicator()
                else -> Text(stringResource(R.string.agclio_artifact_invalid_pdf))
            }
        }
        if (shown != null) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                DsButton(stringResource(R.string.agclio_artifact_previous), onClick = { page-- }, enabled = page > 0, kind = DsButtonKind.TEXT)
                Text(stringResource(R.string.agclio_artifact_page, page + 1, shown.count))
                DsButton(stringResource(R.string.agclio_artifact_next), onClick = { page++ }, enabled = page + 1 < shown.count, kind = DsButtonKind.TEXT)
            }
        }
    }
}

@Composable
private fun ApkArtifactContent(file: File) {
    val context = LocalContext.current
    var result by remember(file) { mutableStateOf<Result<android.content.pm.PackageInfo?>?>(null) }
    LaunchedEffect(file) {
        result = withContext(Dispatchers.IO) {
            runCatching { context.packageManager.getPackageArchiveInfo(file.absolutePath,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong())) }
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        val loaded = result
        val pkg = loaded?.getOrNull()
        if (loaded == null) {
            DsLoadingRow(label = stringResource(R.string.explorer_dialogs_reading))
        } else if (pkg == null) {
            Text(stringResource(R.string.agclio_artifact_invalid_apk))
        } else {
            DsGroupedCard {
                DsSettingsRow(title = stringResource(R.string.agclio_artifact_package), subtitle = pkg.packageName)
                DsSettingsRow(title = stringResource(R.string.agclio_artifact_version), subtitle = "${pkg.versionName.orEmpty()} (${pkg.longVersionCode})")
            }
            Text(stringResource(R.string.agclio_artifact_permissions), style = MaterialTheme.typography.titleMedium)
            pkg.requestedPermissions.orEmpty().forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
}
