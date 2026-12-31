package com.agclio.ui.components

import com.agclio.core.resources.R
import com.agclio.theme.AgclioDesign
import com.agclio.theme.isAppInDarkTheme
import com.agclio.ui.designsystem.DsBottomSheet
import com.agclio.ui.designsystem.DsFullScreenDialog
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsPageFrame
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsTopBar
import com.agclio.ui.designsystem.DsTopBarIconButton
import com.agclio.ui.designsystem.DsTopBarSelector
import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.webkit.WebView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.viewinterop.AndroidView
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

@Stable
internal class OfficeStudioController {
    private var webView: WebView? = null

    fun attach(view: WebView) {
        webView = view
    }

    fun detach(view: WebView) {
        if (webView === view) webView = null
    }

    fun setMode(mode: String) {
        val view = webView ?: return
        view.post {
            view.evaluateJavascript(
                "window.__agclioOffice && window.__agclioOffice.setMode(${JSONObject.quote(mode)});",
                null
            )
        }
    }

    suspend fun extractActiveSheet(): OfficeSheetData? {
        val raw = evalJson("(function(){return window.__agclioOffice ? window.__agclioOffice.exportSheetJson() : null;})()")
            ?: return null
        return runCatching {
            val obj = JSONObject(raw)
            val name = obj.optString("name", "Sheet1").ifBlank { "Sheet1" }
            val rowsArr = obj.optJSONArray("rows") ?: JSONArray()
            val rows = buildList(rowsArr.length()) {
                for (r in 0 until rowsArr.length()) {
                    val rowArr = rowsArr.optJSONArray(r) ?: continue
                    add(buildList(rowArr.length()) {
                        for (c in 0 until rowArr.length()) {
                            add(rowArr.optString(c, ""))
                        }
                    })
                }
            }
            OfficeSheetData(name = name, rows = rows)
        }.getOrNull()
    }

    suspend fun extractWordHtml(): String? =
        evalJson("(function(){return window.__agclioOffice ? window.__agclioOffice.exportWordHtml() : null;})()")

    fun printToPdf(context: Context, jobTitle: String): Result<Unit> {
        val view = webView ?: return Result.failure(IllegalStateException("WebView unavailable"))
        return printPreviewWebViewToPdf(context, view, jobTitle)
    }

    private suspend fun evalJson(script: String): String? {
        val view = webView ?: return null
        val raw = withTimeoutOrNull(3_000L) {
            suspendCancellableCoroutine<String?> { cont ->
                view.post {
                    view.evaluateJavascript(script) { result ->
                        if (cont.isActive) cont.resume(result)
                    }
                }
            }
        }
        return unescapeJsEvalString(raw)?.takeIf { it.isNotBlank() }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun OfficeStudioDialog(
    markdown: String,
    title: String,
    onDismiss: () -> Unit,
    initialModeOverride: Int? = null,
    sourceLanguage: String = ""
) {
    val context = LocalContext.current
    val isDark = isAppInDarkTheme()
    val scope = rememberCoroutineScope()
    val controller = remember { OfficeStudioController() }

    val extractedSheets = remember(markdown, sourceLanguage) { extractOfficeSheets(markdown, sourceLanguage) }
    val initialMode = remember(extractedSheets, initialModeOverride) {
        initialModeOverride ?: if (extractedSheets.isNotEmpty()) 0 else 1
    }
    var selectedMode by remember(initialMode) { mutableIntStateOf(initialMode) }
    var showExportSheet by remember { mutableStateOf(false) }

    val studioHtml = remember(markdown, title, isDark, extractedSheets) {
        buildOfficeStudioHtml(
            title = title,
            markdown = markdown,
            sheets = extractedSheets.ifEmpty { defaultStarterSheets() },
            initialMode = if (initialMode == 0) "excel" else "word",
            isDark = isDark
        )
    }

    LaunchedEffect(selectedMode) {
        controller.setMode(if (selectedMode == 0) "excel" else "word")
    }

    val modeOptions = listOf(
        DsSegmentOption(0, stringResource(R.string.office_studio_tab_excel)),
        DsSegmentOption(1, stringResource(R.string.office_studio_tab_word))
    )

    DsFullScreenDialog(onDismissRequest = onDismiss) {
        // ui-native: WebView cannot be wrapped in DsPageFrame's offscreen dsMaterialSource layer
        DsPageFrame(
            containerColor = MaterialTheme.colorScheme.background,
            overlayHeader = false,
            header = {
                DsTopBar(
                    title = title,
                    navigationIcon = DsRoundedIcons.Close,
                    navigationDescription = stringResource(R.string.accounts_ui_close),
                    onNavigateBack = onDismiss,
                    centerContent = {
                        DsTopBarSelector(
                            options = modeOptions,
                            selected = selectedMode,
                            onSelect = { selectedMode = it }
                        )
                    },
                    containerColor = MaterialTheme.colorScheme.background,
                    actions = {
                        DsTopBarIconButton(
                            icon = DsRoundedIcons.Upload,
                            contentDescription = stringResource(R.string.office_studio_export_action),
                            onClick = { showExportSheet = true }
                        )
                    }
                )
            }
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.surface)
            ) {
                val documentKey = remember(studioHtml) { "office_studio:${studioHtml.hashCode()}" }
                AndroidView(
                    factory = { ctx ->
                        PreviewWebViewHost(ctx, PreviewWebView(ctx).apply {
                            settings.loadWithOverviewMode = true
                            controller.attach(this)
                            onNavigationFinished = {
                                controller.setMode(if (selectedMode == 0) "excel" else "word")
                            }
                            onRendererExit = { controller.detach(this) }
                            loadDocument(documentKey, "https://localhost", studioHtml)
                        })
                    },
                    update = updatePreview@{ host ->
                        val webView = host.mountedWebView() as? PreviewWebView ?: return@updatePreview
                        controller.attach(webView)
                        webView.onNavigationFinished = {
                            controller.setMode(if (selectedMode == 0) "excel" else "word")
                        }
                        webView.loadDocument(documentKey, "https://localhost", studioHtml)
                    },
                    onRelease = release@{ host ->
                        val webView = host.releaseWebView() ?: return@release
                        controller.detach(webView)
                        ChatWebViewCache.destroyView(webView)
                    },
                    modifier = Modifier.fillMaxSize()
                )
            }

            if (showExportSheet) {
                OfficeStudioExportSheet(
                    isExcelMode = selectedMode == 0,
                    onDismiss = { showExportSheet = false },
                    onExportExcel = {
                        showExportSheet = false
                        scope.launch {
                            val sheet = controller.extractActiveSheet()
                                ?: extractedSheets.firstOrNull()
                                ?: defaultStarterSheets().first()
                            val xml = buildExcelSpreadsheetXml(sheet)
                            saveOfficeExportFile(
                                context = context,
                                stem = sanitizeExportStem(sheet.name.ifBlank { title }),
                                ext = "xls",
                                mimeType = "application/vnd.ms-excel",
                                content = xml
                            ).fold(
                                onSuccess = { fileName ->
                                    AppToastHelper.showToast(
                                        context.getString(R.string.office_studio_saved_toast, fileName),
                                        ChatToastType.SUCCESS
                                    )
                                },
                                onFailure = {
                                    AppToastHelper.showToast(
                                        context.getString(R.string.office_studio_export_failed),
                                        ChatToastType.ERROR
                                    )
                                }
                            )
                        }
                    },
                    onExportCsv = {
                        showExportSheet = false
                        scope.launch {
                            val sheet = controller.extractActiveSheet()
                                ?: extractedSheets.firstOrNull()
                                ?: defaultStarterSheets().first()
                            val csv = buildCsvContent(sheet)
                            saveOfficeExportFile(
                                context = context,
                                stem = sanitizeExportStem(sheet.name.ifBlank { title }),
                                ext = "csv",
                                mimeType = "text/csv",
                                content = csv
                            ).fold(
                                onSuccess = { fileName ->
                                    AppToastHelper.showToast(
                                        context.getString(R.string.office_studio_saved_toast, fileName),
                                        ChatToastType.SUCCESS
                                    )
                                },
                                onFailure = {
                                    AppToastHelper.showToast(
                                        context.getString(R.string.office_studio_export_failed),
                                        ChatToastType.ERROR
                                    )
                                }
                            )
                        }
                    },
                    onExportWord = {
                        showExportSheet = false
                        scope.launch {
                            val bodyHtml = controller.extractWordHtml() ?: renderMarkdownToWordHtml(markdown)
                            val docHtml = buildWordCompatibleHtml(title, bodyHtml)
                            saveOfficeExportFile(
                                context = context,
                                stem = sanitizeExportStem(title),
                                ext = "doc",
                                mimeType = "application/msword",
                                content = docHtml
                            ).fold(
                                onSuccess = { fileName ->
                                    AppToastHelper.showToast(
                                        context.getString(R.string.office_studio_saved_toast, fileName),
                                        ChatToastType.SUCCESS
                                    )
                                },
                                onFailure = {
                                    AppToastHelper.showToast(
                                        context.getString(R.string.office_studio_export_failed),
                                        ChatToastType.ERROR
                                    )
                                }
                            )
                        }
                    },
                    onExportMarkdown = {
                        showExportSheet = false
                        scope.launch {
                            saveOfficeExportFile(
                                context = context,
                                stem = sanitizeExportStem(title),
                                ext = "md",
                                mimeType = "text/markdown",
                                content = markdown
                            ).fold(
                                onSuccess = { fileName ->
                                    AppToastHelper.showToast(
                                        context.getString(R.string.office_studio_saved_toast, fileName),
                                        ChatToastType.SUCCESS
                                    )
                                },
                                onFailure = {
                                    AppToastHelper.showToast(
                                        context.getString(R.string.office_studio_export_failed),
                                        ChatToastType.ERROR
                                    )
                                }
                            )
                        }
                    },
                    onPrintPdf = {
                        showExportSheet = false
                        controller.printToPdf(context, title).onFailure {
                            AppToastHelper.showToast(
                                context.getString(R.string.code_block_studio_pdf_failed),
                                ChatToastType.ERROR
                            )
                        }
                    }
                )
            }
        }
    }
}

@Composable
private fun OfficeStudioExportSheet(
    isExcelMode: Boolean,
    onDismiss: () -> Unit,
    onExportExcel: () -> Unit,
    onExportCsv: () -> Unit,
    onExportWord: () -> Unit,
    onExportMarkdown: () -> Unit,
    onPrintPdf: () -> Unit
) {
    DsBottomSheet(
        onDismiss = onDismiss,
        title = stringResource(
            if (isExcelMode) R.string.office_studio_export_excel_sheet_title
            else R.string.office_studio_export_word_sheet_title
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.md)
                .padding(bottom = AgclioDesign.spacing.lg)
        ) {
            DsGroupedCard {
                if (isExcelMode) {
                    DsSettingsRow(
                        title = stringResource(R.string.office_studio_export_xls_title),
                        subtitle = stringResource(R.string.office_studio_export_xls_subtitle),
                        icon = DsRoundedIcons.Grid,
                        onClick = onExportExcel
                    )
                    DsHairlineDivider()
                    DsSettingsRow(
                        title = stringResource(R.string.office_studio_export_csv_title),
                        subtitle = stringResource(R.string.office_studio_export_csv_subtitle),
                        icon = DsRoundedIcons.Download,
                        onClick = onExportCsv
                    )
                    DsHairlineDivider()
                    DsSettingsRow(
                        title = stringResource(R.string.code_block_studio_export_pdf_title),
                        subtitle = stringResource(R.string.office_studio_export_excel_pdf_subtitle),
                        icon = DsRoundedIcons.File,
                        onClick = onPrintPdf
                    )
                } else {
                    DsSettingsRow(
                        title = stringResource(R.string.code_block_studio_export_pdf_title),
                        subtitle = stringResource(R.string.office_studio_export_word_pdf_subtitle),
                        icon = DsRoundedIcons.File,
                        onClick = onPrintPdf
                    )
                    DsHairlineDivider()
                    DsSettingsRow(
                        title = stringResource(R.string.office_studio_export_doc_title),
                        subtitle = stringResource(R.string.office_studio_export_doc_subtitle),
                        icon = DsRoundedIcons.Edit,
                        onClick = onExportWord
                    )
                    DsHairlineDivider()
                    DsSettingsRow(
                        title = stringResource(R.string.office_studio_export_md_title),
                        subtitle = stringResource(R.string.office_studio_export_md_subtitle),
                        icon = DsRoundedIcons.Download,
                        onClick = onExportMarkdown
                    )
                }
            }
            Spacer(modifier = Modifier.height(AgclioDesign.spacing.xs))
        }
    }
}

private fun sanitizeExportStem(raw: String): String =
    safePublicDownloadName(raw)
        .replace(Regex("\\s+"), "_")
        .take(36)
        .ifBlank { "Agclio_Document" }

private suspend fun saveOfficeExportFile(
    context: Context,
    stem: String,
    ext: String,
    mimeType: String,
    content: String
): Result<String> = withContext(Dispatchers.IO) {
    runCatching {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "${stem}_$stamp.$ext"
        val bytes = content.toByteArray(Charsets.UTF_8)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val published = writePublicDownload(
                context = context,
                fileName = fileName,
                mimeType = mimeType,
                export = true,
            ) { out -> out.write(bytes) } ?: error("MediaStore Downloads insert failed")
            published.displayName
        } else {
            val dir = File(context.cacheDir, "agclio-exports").apply { mkdirs() }
            val file = File(dir, safePublicDownloadName(fileName))
            file.writeBytes(bytes)
            file.name
        }
    }
}
