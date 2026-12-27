package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsFullScreenDialog
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsTopBar
import ai.antigem.ui.designsystem.DsTopBarIconButton
import ai.antigem.ui.designsystem.DsTopBarSelector
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.print.PrintAttributes
import android.print.PrintManager
import android.provider.MediaStore
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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

data class OfficeSheetData(
    val name: String,
    val rows: List<List<String>>
)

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
        return runCatching {
            val printManager = context.getSystemService(Context.PRINT_SERVICE) as? PrintManager
                ?: error("PrintManager unavailable")
            val adapter = view.createPrintDocumentAdapter(jobTitle)
            printManager.print(jobTitle, adapter, PrintAttributes.Builder().build())
        }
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

internal enum class OfficeArtifactKind { EXCEL, WORD }

private val OFFICE_EXCEL_LANGUAGES = setOf("office-sheet", "excel", "xlsx", "xls", "csv", "tsv")
private val OFFICE_WORD_LANGUAGES = setOf("office-doc", "word", "docx", "doc")

internal fun detectOfficeArtifactKind(language: String): OfficeArtifactKind? {
    val normalized = language.trim().lowercase()
    return when {
        normalized in OFFICE_EXCEL_LANGUAGES -> OfficeArtifactKind.EXCEL
        normalized in OFFICE_WORD_LANGUAGES -> OfficeArtifactKind.WORD
        else -> null
    }
}

@Composable
internal fun OfficeArtifactCard(
    content: String,
    language: String,
    kind: OfficeArtifactKind,
    modifier: Modifier = Modifier
) {
    var showStudio by remember(content, language) { mutableStateOf(false) }
    val defaultTitle = stringResource(R.string.office_studio_default_title)
    val title = remember(content, defaultTitle) {
        extractOfficeDocumentTitle(content, defaultTitle)
    }
    val sheets = remember(content, language) {
        if (kind == OfficeArtifactKind.EXCEL) extractOfficeSheets(content, language) else emptyList()
    }
    val sectionCount = remember(content, kind) {
        if (kind == OfficeArtifactKind.WORD) {
            content.lineSequence().count { line ->
                val t = line.trim()
                t.startsWith("## ") || t.startsWith("### ")
            }
        } else 0
    }
    val subtitle = when (kind) {
        OfficeArtifactKind.EXCEL -> {
            val first = sheets.firstOrNull()
            val rowCount = first?.rows?.size ?: 0
            val colCount = first?.rows?.firstOrNull()?.size ?: 0
            if (rowCount > 0 && colCount > 0) {
                stringResource(R.string.office_studio_card_excel_size, rowCount, colCount)
            } else {
                stringResource(R.string.office_studio_card_excel)
            }
        }
        OfficeArtifactKind.WORD -> {
            if (sectionCount > 0) {
                stringResource(R.string.office_studio_card_word_sections, sectionCount)
            } else {
                stringResource(R.string.office_studio_card_word)
            }
        }
    }

    val isDark = isAppInDarkTheme()
    val accentColor = if (kind == OfficeArtifactKind.EXCEL) {
        if (isDark) Color(0xFF4ADE80) else Color(0xFF16A34A)
    } else {
        if (isDark) Color(0xFF60A5FA) else Color(0xFF2563EB)
    }
    val frontSheetColor = if (isDark) MaterialTheme.colorScheme.surfaceContainerHigh else Color.White
    val arrowBg = MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.08f else 0.055f)

    DsGroupedCard(
        tactile = true,
        modifier = modifier.padding(vertical = AgclioDesign.spacing.xs)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.radialGradient(
                        colors = listOf(accentColor.copy(alpha = if (isDark) 0.14f else 0.10f), Color.Transparent),
                        center = Offset(72f, 84f),
                        radius = 280f
                    )
                )
                .clickable { showStudio = true }
                .padding(horizontal = 14.dp, vertical = 12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(13.dp)
            ) {
                Box(
                    modifier = Modifier.size(width = 44.dp, height = 48.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size(width = 34.dp, height = 42.dp)
                            .rotate(-7f)
                            .clip(RoundedCornerShape(9.dp))
                            .background(accentColor.copy(alpha = if (isDark) 0.24f else 0.18f))
                    )
                    Column(
                        modifier = Modifier
                            .size(width = 36.dp, height = 44.dp)
                            .rotate(2f)
                            .shadow(2.dp, RoundedCornerShape(9.dp), clip = false)
                            .clip(RoundedCornerShape(9.dp))
                            .background(frontSheetColor)
                            .padding(horizontal = 6.dp, vertical = 6.dp),
                        verticalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = if (kind == OfficeArtifactKind.EXCEL) "XLS" else "DOC",
                            fontSize = 8.sp,
                            lineHeight = 9.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = accentColor,
                            maxLines = 1
                        )
                        if (kind == OfficeArtifactKind.EXCEL) {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                repeat(3) { rowIdx ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                                    ) {
                                        repeat(3) {
                                            Box(
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .height(3.5.dp)
                                                    .clip(RoundedCornerShape(1.5.dp))
                                                    .background(accentColor.copy(alpha = if (rowIdx == 0) 0.45f else 0.18f))
                                            )
                                        }
                                    }
                                }
                            }
                        } else {
                            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth(0.75f)
                                        .height(2.5.dp)
                                        .clip(RoundedCornerShape(2.dp))
                                        .background(accentColor.copy(alpha = 0.52f))
                                )
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(2.5.dp)
                                        .clip(RoundedCornerShape(2.dp))
                                        .background(accentColor.copy(alpha = 0.22f))
                                )
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth(0.58f)
                                        .height(2.5.dp)
                                        .clip(RoundedCornerShape(2.dp))
                                        .background(accentColor.copy(alpha = 0.22f))
                                )
                            }
                        }
                    }
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(arrowBg),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = DsRoundedIcons.Right,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
    }

    if (showStudio) {
        OfficeStudioDialog(
            markdown = content,
            title = title,
            initialModeOverride = if (kind == OfficeArtifactKind.EXCEL) 0 else 1,
            sourceLanguage = language,
            onDismiss = { showStudio = false }
        )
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
                AndroidView(
                    factory = { ctx ->
                        ChatWebViewCache.ensureWholeDocumentDrawEnabled()
                        WebView(ctx).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                            setBackgroundColor(android.graphics.Color.TRANSPARENT)
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.loadWithOverviewMode = true
                            settings.useWideViewPort = true
                            controller.attach(this)
                            webViewClient = object : WebViewClient() {
                                override fun onPageFinished(view: WebView?, url: String?) {
                                    super.onPageFinished(view, url)
                                    controller.setMode(if (selectedMode == 0) "excel" else "word")
                                }

                                override fun onRenderProcessGone(
                                    view: WebView?,
                                    detail: RenderProcessGoneDetail?
                                ): Boolean {
                                    if (view != null) controller.detach(view)
                                    return true
                                }
                            }
                            tag = studioHtml
                            loadDataWithBaseURL("https://localhost", studioHtml, "text/html", "UTF-8", null)
                        }
                    },
                    update = { webView ->
                        controller.attach(webView)
                        if (webView.tag != studioHtml) {
                            webView.tag = studioHtml
                            webView.loadDataWithBaseURL("https://localhost", studioHtml, "text/html", "UTF-8", null)
                        }
                    },
                    onRelease = { webView ->
                        controller.detach(webView)
                        webView.stopLoading()
                        webView.destroy()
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

internal fun extractOfficeDocumentTitle(markdown: String, fallback: String): String {
    val heading = markdown.lineSequence()
        .map { it.trim() }
        .firstOrNull { it.startsWith("#") }
        ?.trimStart('#')
        ?.trim()
    if (!heading.isNullOrBlank()) return heading.take(36)
    val firstLine = markdown.lineSequence()
        .map { it.trim() }
        .firstOrNull { it.isNotBlank() && !it.startsWith("|") && !it.startsWith("```") }
        ?.replace(Regex("[*_`~\\[\\]]"), "")
        ?.trim()
    return firstLine?.take(32)?.ifBlank { fallback } ?: fallback
}

internal fun extractOfficeSheets(raw: String, language: String = ""): List<OfficeSheetData> {
    val markdownSheets = extractMarkdownTables(raw)
    if (markdownSheets.isNotEmpty()) return markdownSheets
    val normalizedLang = language.trim().lowercase()
    val delimiter = when (normalizedLang) {
        "tsv" -> '\t'
        "csv" -> ','
        else -> {
            val sample = raw.lineSequence().firstOrNull { it.isNotBlank() && !it.trim().startsWith("#") }.orEmpty()
            when {
                sample.contains('\t') -> '\t'
                sample.contains(',') -> ','
                else -> return emptyList()
            }
        }
    }
    val rows = raw.lineSequence()
        .map { it.trim() }
        .filter { it.isNotBlank() && !it.startsWith("#") && !it.startsWith("```") }
        .map { parseDelimitedRow(it, delimiter) }
        .filter { it.size >= 2 }
        .toList()
    if (rows.size < 2) return emptyList()
    val maxCols = rows.maxOf { it.size }
    val normalized = rows.map { row ->
        if (row.size < maxCols) row + List(maxCols - row.size) { "" } else row.take(maxCols)
    }
    val sheetTitle = extractOfficeDocumentTitle(raw, "Sheet1").take(20)
    return listOf(OfficeSheetData(name = sheetTitle, rows = normalized))
}

private fun parseDelimitedRow(line: String, delimiter: Char): List<String> {
    val cells = mutableListOf<String>()
    val current = StringBuilder()
    var inQuotes = false
    var i = 0
    while (i < line.length) {
        val ch = line[i]
        when {
            ch == '"' -> {
                if (inQuotes && i + 1 < line.length && line[i + 1] == '"') {
                    current.append('"')
                    i++
                } else {
                    inQuotes = !inQuotes
                }
            }
            ch == delimiter && !inQuotes -> {
                cells.add(current.toString().trim())
                current.setLength(0)
            }
            else -> current.append(ch)
        }
        i++
    }
    cells.add(current.toString().trim())
    return cells
}

private val TABLE_SEPARATOR_REGEX = Regex("^\|?\s*:?-{2,}:?\s*(\|\s*:?-{2,}:?\s*)+\|?$")

internal fun extractMarkdownTables(markdown: String): List<OfficeSheetData> {
    val lines = markdown.lines()
    val result = mutableListOf<OfficeSheetData>()
    var lastHeading: String? = null
    var inCodeBlock = false
    var i = 0

    while (i < lines.size) {
        val trimmed = lines[i].trim()
        if (trimmed.startsWith("```")) {
            inCodeBlock = !inCodeBlock
            i++
            continue
        }
        if (inCodeBlock) {
            i++
            continue
        }
        if (trimmed.startsWith("#")) {
            lastHeading = trimmed.trimStart('#').trim().take(20).ifBlank { null }
            i++
            continue
        }
        if (i + 1 < lines.size &&
            trimmed.contains("|") &&
            TABLE_SEPARATOR_REGEX.matches(lines[i + 1].trim())
        ) {
            val header = splitMarkdownRow(trimmed)
            val rows = mutableListOf<List<String>>()
            rows.add(header)
            i += 2
            while (i < lines.size) {
                val rowLine = lines[i].trim()
                if (!rowLine.contains("|") || rowLine.isBlank()) break
                val cells = splitMarkdownRow(rowLine)
                if (cells.isEmpty()) break
                rows.add(cells)
                i++
            }
            val maxCols = rows.maxOfOrNull { it.size } ?: 0
            if (maxCols > 0 && rows.size >= 2) {
                val normalized = rows.map { row ->
                    if (row.size < maxCols) row + List(maxCols - row.size) { "" } else row
                }
                val sheetName = lastHeading ?: "工作表 ${result.size + 1}"
                result.add(OfficeSheetData(name = sheetName, rows = normalized))
                lastHeading = null
            }
            continue
        }
        i++
    }
    return result
}

private fun splitMarkdownRow(line: String): List<String> {
    val stripped = line.trim().removePrefix("|").removeSuffix("|")
    return stripped.split("|").map { cell ->
        cell.trim()
            .replace(Regex("\\*\\*(.*?)\\*\\*"), "$1")
            .replace(Regex("`([^`]*)`"), "$1")
    }
}

private fun defaultStarterSheets(): List<OfficeSheetData> = listOf(
    OfficeSheetData(
        name = "工作表 1",
        rows = listOf(
            listOf("项目", "数量", "单价", "小计"),
            listOf("条目 1", "1", "100", "=B2*C2"),
            listOf("条目 2", "2", "150", "=B3*C3"),
            listOf("合计", "=SUM(B2:B3)", "", "=SUM(D2:D3)")
        )
    )
)

internal fun renderMarkdownToWordHtml(markdown: String): String {
    val lines = markdown.lines()
    val sb = StringBuilder()
    var inList = false
    var inCode = false
    var i = 0

    fun closeList() {
        if (inList) {
            sb.append("</ul>")
            inList = false
        }
    }

    while (i < lines.size) {
        val raw = lines[i]
        val trimmed = raw.trim()
        if (trimmed.startsWith("```")) {
            closeList()
            if (!inCode) {
                sb.append("<pre><code>")
                inCode = true
            } else {
                sb.append("</code></pre>")
                inCode = false
            }
            i++
            continue
        }
        if (inCode) {
            sb.append(escapeXml(raw)).append("\n")
            i++
            continue
        }
        if (trimmed.isEmpty()) {
            closeList()
            i++
            continue
        }
        if (i + 1 < lines.size && trimmed.contains("|") && TABLE_SEPARATOR_REGEX.matches(lines[i + 1].trim())) {
            closeList()
            val header = splitMarkdownRow(trimmed)
            sb.append("<table><thead><tr>")
            header.forEach { cell -> sb.append("<th>").append(formatInlineHtml(cell)).append("</th>") }
            sb.append("</tr></thead><tbody>")
            i += 2
            while (i < lines.size) {
                val r = lines[i].trim()
                if (!r.contains("|") || r.isBlank()) break
                val cells = splitMarkdownRow(r)
                sb.append("<tr>")
                cells.forEach { cell ->
                    sb.append("<td contenteditable=\"true\">").append(formatInlineHtml(cell)).append("</td>")
                }
                sb.append("</tr>")
                i++
            }
            sb.append("</tbody></table>")
            continue
        }
        when {
            trimmed.startsWith("### ") -> {
                closeList()
                sb.append("<h3 contenteditable=\"true\">").append(formatInlineHtml(trimmed.drop(4))).append("</h3>")
            }
            trimmed.startsWith("## ") -> {
                closeList()
                sb.append("<h3 contenteditable=\"true\">").append(formatInlineHtml(trimmed.drop(3))).append("</h3>")
            }
            trimmed.startsWith("# ") -> {
                closeList()
                sb.append("<h2 contenteditable=\"true\">").append(formatInlineHtml(trimmed.drop(2))).append("</h2>")
            }
            trimmed.startsWith("- ") || trimmed.startsWith("* ") -> {
                if (!inList) {
                    sb.append("<ul>")
                    inList = true
                }
                sb.append("<li contenteditable=\"true\">").append(formatInlineHtml(trimmed.drop(2))).append("</li>")
            }
            else -> {
                closeList()
                sb.append("<p contenteditable=\"true\">").append(formatInlineHtml(trimmed)).append("</p>")
            }
        }
        i++
    }
    closeList()
    if (inCode) sb.append("</code></pre>")
    return sb.toString()
}

private fun formatInlineHtml(text: String): String {
    var s = escapeXml(text)
    s = s.replace(Regex("\\*\\*(.+?)\\*\\*"), "<strong>$1</strong>")
    s = s.replace(Regex("`([^`]+)`"), "<code>$1</code>")
    return s
}

internal fun buildExcelSpreadsheetXml(sheet: OfficeSheetData): String {
    val rowsXml = buildString {
        for (row in sheet.rows) {
            append("<Row>")
            for (cell in row) {
                val trimmed = cell.trim()
                val num = trimmed.toDoubleOrNull()
                if (num != null && trimmed.isNotEmpty()) {
                    append("<Cell><Data ss:Type=\"Number\">").append(escapeXml(trimmed)).append("</Data></Cell>")
                } else {
                    append("<Cell><Data ss:Type=\"String\">").append(escapeXml(trimmed)).append("</Data></Cell>")
                }
            }
            append("</Row>\n")
        }
    }
    val safeName = escapeXml(sheet.name.take(31).ifBlank { "Sheet1" })
    return """<?xml version="1.0" encoding="UTF-8"?>
<Workbook xmlns="urn:schemas-microsoft-com:office:spreadsheet" xmlns:ss="urn:schemas-microsoft-com:office:spreadsheet">
  <Worksheet ss:Name="$safeName">
    <Table>
$rowsXml    </Table>
  </Worksheet>
</Workbook>"""
}

internal fun buildCsvContent(sheet: OfficeSheetData): String {
    val body = sheet.rows.joinToString("\n") { row ->
        row.joinToString(",") { cell ->
            if (cell.contains(',') || cell.contains('"') || cell.contains('\n')) {
                "\"${cell.replace("\"", "\"\"")}\""
            } else {
                cell
            }
        }
    }
    return "\uFEFF$body"
}

private fun buildWordCompatibleHtml(title: String, bodyHtml: String): String = """<!DOCTYPE html>
<html xmlns:o="urn:schemas-microsoft-com:office:office" xmlns:w="urn:schemas-microsoft-com:office:word">
<head>
<meta charset="utf-8">
<title>${escapeXml(title)}</title>
<style>
  body { font-family: "PingFang SC", "Microsoft YaHei", sans-serif; line-height: 1.65; color: #111827; }
  h2 { font-size: 18pt; margin-bottom: 10pt; }
  h3 { font-size: 13pt; margin-top: 14pt; margin-bottom: 6pt; }
  table { border-collapse: collapse; width: 100%; margin: 10pt 0; }
  th, td { border: 1px solid #D1D5DB; padding: 6pt 8pt; text-align: left; }
  th { background: #F3F4F6; }
</style>
</head>
<body>
$bodyHtml
</body>
</html>"""

private fun escapeXml(input: String): String =
    input.replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")

private fun sanitizeExportStem(raw: String): String =
    raw.replace(Regex("[\\\\/:*?\"<>|\\s]+"), "_")
        .trim('_')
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
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/Agclio")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("MediaStore Downloads insert failed")
            try {
                resolver.openOutputStream(uri)?.use { it.write(bytes) }
                    ?: error("OutputStream unavailable")
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                fileName
            } catch (failure: Exception) {
                resolver.delete(uri, null, null)
                throw failure
            }
        } else {
            val dir = File(context.cacheDir, "agclio-exports").apply { mkdirs() }
            val file = File(dir, fileName)
            file.writeBytes(bytes)
            file.name
        }
    }
}

private fun buildOfficeStudioHtml(
    title: String,
    markdown: String,
    sheets: List<OfficeSheetData>,
    initialMode: String,
    isDark: Boolean
): String {
    val sheetsJson = JSONArray().apply {
        sheets.forEach { sheet ->
            put(JSONObject().apply {
                put("name", sheet.name)
                put("rows", JSONArray().apply {
                    sheet.rows.forEach { row ->
                        put(JSONArray().apply { row.forEach { put(it) } })
                    }
                })
            })
        }
    }.toString()
    val wordHtml = renderMarkdownToWordHtml(markdown)
    val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
    val themeAttr = if (isDark) "dark" else "light"

    return """<!DOCTYPE html>
<html lang="zh-CN" data-theme="$themeAttr">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=2.0, user-scalable=yes">
<style>
  :root {
    --bg: #F5F6F8; --surface: #FFFFFF; --surface-grouped: #F2F3F6; --pill: rgba(15,23,42,0.06);
    --fg: #111827; --fg-muted: #6B7280; --accent: #2563EB; --accent-soft: rgba(37,99,235,0.12);
    --green: #16A34A; --green-soft: rgba(22,163,74,0.12);
    --grid: #E5E7EB; --hdr: #F8FAFC; --hdr-active: #DBEAFE; --border: rgba(17,24,39,0.09);
  }
  html[data-theme="dark"] {
    --bg: #0E1014; --surface: #171A21; --surface-grouped: #1C2028; --pill: rgba(255,255,255,0.08);
    --fg: #F3F4F6; --fg-muted: #9CA3AF; --accent: #60A5FA; --accent-soft: rgba(96,165,250,0.18);
    --green: #4ADE80; --green-soft: rgba(74,222,128,0.16);
    --grid: rgba(255,255,255,0.09); --hdr: #1C2028; --hdr-active: rgba(96,165,250,0.22); --border: rgba(255,255,255,0.10);
  }
  * { box-sizing: border-box; -webkit-tap-highlight-color: transparent; }
  html, body { margin: 0; padding: 0; height: 100%; background: var(--bg); color: var(--fg); font-family: -apple-system, BlinkMacSystemFont, "PingFang SC", "Roboto", sans-serif; }
  .pane { display: none; flex-direction: column; height: 100%; overflow: hidden; }
  .pane.active { display: flex; }
  .formula-bar { display: flex; align-items: center; gap: 8px; padding: 8px 12px; background: var(--surface); border-bottom: 1px solid var(--border); }
  .ref-badge { min-width: 44px; height: 28px; padding: 0 8px; border-radius: 8px; background: var(--surface-grouped); border: 1px solid var(--border); font-size: 12px; font-weight: 600; display: inline-flex; align-items: center; justify-content: center; }
  .fx { font-family: Georgia, serif; font-style: italic; font-size: 13px; color: var(--fg-muted); }
  .fx-input { flex: 1; min-width: 0; height: 30px; border: 1px solid transparent; border-radius: 8px; background: var(--surface-grouped); color: var(--fg); padding: 0 10px; font-size: 13px; font-family: monospace; outline: none; }
  .fx-input:focus { border-color: var(--accent); background: var(--surface); }
  .toolbar { display: flex; align-items: center; gap: 6px; padding: 6px 12px; background: var(--bg); border-bottom: 1px solid var(--border); overflow-x: auto; }
  .chip { border: 1px solid var(--border); background: var(--surface); color: var(--fg); font-size: 12px; font-weight: 500; padding: 5px 11px; border-radius: 999px; white-space: nowrap; }
  .chip.active { background: var(--accent-soft); color: var(--accent); border-color: transparent; }
  .grid-scroll { flex: 1; overflow: auto; background: var(--surface); }
  table.grid { border-collapse: separate; border-spacing: 0; width: max-content; min-width: 100%; font-size: 13px; font-variant-numeric: tabular-nums; }
  table.grid th { position: sticky; top: 0; z-index: 3; background: var(--hdr); color: var(--fg-muted); font-weight: 600; font-size: 11.5px; height: 28px; padding: 0 8px; border-right: 1px solid var(--grid); border-bottom: 1px solid var(--grid); text-align: center; }
  table.grid th.col-active { background: var(--hdr-active); color: var(--accent); }
  table.grid th.corner { left: 0; z-index: 5; width: 34px; min-width: 34px; }
  table.grid td.rnum { position: sticky; left: 0; z-index: 2; width: 34px; min-width: 34px; background: var(--hdr); color: var(--fg-muted); font-size: 11px; font-weight: 600; text-align: center; border-right: 1px solid var(--grid); border-bottom: 1px solid var(--grid); }
  table.grid td.rnum.row-active { background: var(--hdr-active); color: var(--accent); }
  table.grid td.cell { min-width: 96px; max-width: 220px; height: 36px; padding: 0 9px; border-right: 1px solid var(--grid); border-bottom: 1px solid var(--grid); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
  table.grid tr.hdr-row td.cell { font-weight: 600; background: var(--surface-grouped); }
  table.grid tr.tot-row td.cell { font-weight: 600; background: var(--green-soft); }
  table.grid td.num { text-align: right; }
  table.grid td.formula { color: var(--accent); }
  table.grid td.sel { outline: 2px solid var(--accent); outline-offset: -2px; }
  .status { display: flex; justify-content: space-between; padding: 6px 12px; background: var(--surface-grouped); border-top: 1px solid var(--border); font-size: 11.5px; color: var(--fg-muted); }
  .tabs { display: flex; align-items: center; gap: 6px; padding: 8px 12px 12px; background: var(--surface); border-top: 1px solid var(--border); overflow-x: auto; }
  .tab { border: 1px solid var(--border); background: var(--surface-grouped); color: var(--fg-muted); font-size: 12px; font-weight: 500; padding: 6px 12px; border-radius: 999px; white-space: nowrap; }
  .tab.active { background: var(--green-soft); color: var(--green); border-color: transparent; }
  .paper-stage { flex: 1; overflow-y: auto; padding: 14px 12px 24px; background: var(--surface-grouped); }
  .paper { width: 100%; background: #FFFFFF; color: #111827; border-radius: 6px; padding: 22px 20px 18px; min-height: 520px; display: flex; flex-direction: column; box-shadow: 0 4px 18px rgba(0,0,0,0.08); }
  .paper-hdr { display: flex; justify-content: space-between; font-size: 10px; color: #6B7280; padding-bottom: 8px; margin-bottom: 12px; border-bottom: 1px solid #E5E7EB; }
  .paper-ftr { margin-top: auto; padding-top: 12px; border-top: 1px solid #E5E7EB; display: flex; justify-content: space-between; font-size: 10px; color: #9CA3AF; }
  .doc-body { font-size: 13px; line-height: 1.65; color: #1F2937; }
  .doc-body h2 { font-size: 17px; margin: 0 0 8px; color: #111827; }
  .doc-body h3 { font-size: 14px; margin: 14px 0 6px; color: #111827; }
  .doc-body p { margin: 0 0 8px; }
  .doc-body ul { margin: 4px 0 10px; padding-left: 18px; }
  .doc-body table { width: 100%; border-collapse: collapse; margin: 10px 0; font-size: 11.5px; }
  .doc-body th, .doc-body td { border: 1px solid #E5E7EB; padding: 6px 8px; text-align: left; }
  .doc-body th { background: #EFF6FF; color: #1E3A8A; font-weight: 600; }
  .paper[data-preset="business"] .doc-body h2 { border-left: 3.5px solid #2563EB; padding-left: 9px; }
  .paper[data-preset="minimal"] .doc-body h2 { border-bottom: 1.5px solid #111827; padding-bottom: 5px; }
  .paper[data-preset="minimal"] .doc-body th { background: #F9FAFB; color: #111827; }
  .paper[data-preset="academic"] { font-family: "Songti SC", "Noto Serif SC", Georgia, serif; }
  .paper[data-preset="academic"] .doc-body h2 { text-align: center; }
  .paper[data-preset="academic"] .doc-body table { border-top: 2px solid #111827; border-bottom: 2px solid #111827; }
  .paper[data-preset="academic"] .doc-body th, .paper[data-preset="academic"] .doc-body td { border-left: 0; border-right: 0; }
  .paper[data-preset="academic"] .doc-body th { background: transparent; color: #111827; border-bottom: 1px solid #111827; }
  @media print {
    .formula-bar, .toolbar, .status, .tabs { display: none !important; }
    .paper-stage { padding: 0; background: #FFF; }
    .paper { box-shadow: none; padding: 0; }
  }
</style>
</head>
<body>
  <section class="pane${if (initialMode == "excel") " active" else ""}" id="excelPane">
    <div class="formula-bar">
      <div class="ref-badge" id="refBadge">A1</div>
      <span class="fx">fx</span>
      <input class="fx-input" id="fxInput" type="text" placeholder="输入数值、文本或公式，如 =SUM(B2:B5)">
    </div>
    <div class="toolbar">
      <button class="chip" type="button" id="btnAddRow">+ 新增行</button>
      <button class="chip" type="button" id="btnAddCol">+ 新增列</button>
      <button class="chip" type="button" id="btnSum">Σ 自动求和</button>
    </div>
    <div class="grid-scroll"><table class="grid" id="gridTable"></table></div>
    <div class="status"><span id="stSel">A1</span><span id="stStats"></span></div>
    <div class="tabs" id="sheetTabs"></div>
  </section>

  <section class="pane${if (initialMode != "excel") " active" else ""}" id="wordPane">
    <div class="toolbar" id="docToolbar">
      <button class="chip active" type="button" data-preset="business">商务报告</button>
      <button class="chip" type="button" data-preset="minimal">极简公文</button>
      <button class="chip" type="button" data-preset="academic">学术版式</button>
      <button class="chip active" type="button" id="btnToggleHf">页眉页码</button>
    </div>
    <div class="paper-stage">
      <div class="paper" id="paper" data-preset="business">
        <div class="paper-hdr" id="paperHdr"><span>${escapeXml(title)}</span><span>$today</span></div>
        <div class="doc-body" id="wordBody">$wordHtml</div>
        <div class="paper-ftr" id="paperFtr"><span>Agclio</span><span>1 / 1</span></div>
      </div>
    </div>
  </section>

<script>
(function() {
  var wb = { active: 0, sheets: $sheetsJson };
  var st = { mode: '$initialMode', r: 1, c: 0, showHf: true };

  function colName(idx) {
    var s = '', n = idx;
    while (n >= 0) { s = String.fromCharCode((n % 26) + 65) + s; n = Math.floor(n / 26) - 1; }
    return s;
  }
  function parseRef(ref) {
    var m = /^([A-Z]+)(\d+)$/i.exec(ref.trim());
    if (!m) return null;
    var col = 0, L = m[1].toUpperCase();
    for (var i = 0; i < L.length; i++) col = col * 26 + (L.charCodeAt(i) - 64);
    return { r: parseInt(m[2], 10) - 1, c: col - 1 };
  }
  function evalCell(sheet, r, c, depth) {
    depth = depth || 0;
    if (depth > 8) return '#REF!';
    var raw = (sheet.rows[r] && sheet.rows[r][c] !== undefined) ? String(sheet.rows[r][c]).trim() : '';
    if (raw.charAt(0) !== '=') return raw;
    var expr = raw.slice(1).trim();
    var fnM = /^(SUM|AVG|AVERAGE)\(([A-Z]+\d+):([A-Z]+\d+)\)$/i.exec(expr);
    if (fnM) {
      var fn = fnM[1].toUpperCase(), a = parseRef(fnM[2]), b = parseRef(fnM[3]);
      if (!a || !b) return '#ERR';
      var vals = [];
      for (var rr = Math.min(a.r, b.r); rr <= Math.max(a.r, b.r); rr++) {
        for (var cc = Math.min(a.c, b.c); cc <= Math.max(a.c, b.c); cc++) {
          var v = Number(evalCell(sheet, rr, cc, depth + 1));
          if (!isNaN(v)) vals.push(v);
        }
      }
      if (!vals.length) return '0';
      var sum = vals.reduce(function(x, y) { return x + y; }, 0);
      var out = fn === 'SUM' ? sum : sum / vals.length;
      return Math.round(out) === out ? String(out) : out.toFixed(1);
    }
    var rep = expr.replace(/\b([A-Z]+\d+)\b/gi, function(_, ref) {
      var p = parseRef(ref);
      if (!p) return '0';
      var v = Number(evalCell(sheet, p.r, p.c, depth + 1));
      return isNaN(v) ? '0' : String(v);
    });
    if (!/^[0-9+\-*/().\s]+$/.test(rep)) return '#ERR';
    try {
      var res = Function('"use strict";return(' + rep + ')')();
      if (typeof res !== 'number' || !isFinite(res)) return '#ERR';
      return Math.round(res) === res ? String(res) : res.toFixed(1);
    } catch (_) { return '#ERR'; }
  }
  function esc(s) {
    return String(s).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;').replace(/"/g,'&quot;');
  }
  function cur() { return wb.sheets[wb.active]; }

  function renderExcel() {
    var sheet = cur();
    var R = sheet.rows.length, C = Math.max.apply(null, sheet.rows.map(function(x){return x.length;}));
    if (st.r >= R) st.r = R - 1;
    if (st.c >= C) st.c = C - 1;
    var h = '<thead><tr><th class="corner"></th>';
    for (var c = 0; c < C; c++) h += '<th class="' + (c === st.c ? 'col-active' : '') + '">' + colName(c) + '</th>';
    h += '</tr></thead><tbody>';
    for (var r = 0; r < R; r++) {
      var f0 = String(sheet.rows[r][0] || '');
      var cls = r === 0 ? 'hdr-row' : ((f0.indexOf('合计') >= 0 || f0.indexOf('总计') >= 0) ? 'tot-row' : '');
      h += '<tr class="' + cls + '"><td class="rnum' + (r === st.r ? ' row-active' : '') + '">' + (r + 1) + '</td>';
      for (var c2 = 0; c2 < C; c2++) {
        var raw = sheet.rows[r][c2] !== undefined ? String(sheet.rows[r][c2]) : '';
        var val = evalCell(sheet, r, c2, 0);
        var cc = ['cell'];
        if (val !== '' && !isNaN(Number(val))) cc.push('num');
        if (raw.charAt(0) === '=') cc.push('formula');
        if (r === st.r && c2 === st.c) cc.push('sel');
        h += '<td class="' + cc.join(' ') + '" data-r="' + r + '" data-c="' + c2 + '">' + esc(val) + '</td>';
      }
      h += '</tr>';
    }
    h += '</tbody>';
    document.getElementById('gridTable').innerHTML = h;
    var ref = colName(st.c) + (st.r + 1);
    document.getElementById('refBadge').textContent = ref;
    document.getElementById('fxInput').value = sheet.rows[st.r][st.c] || '';
    var nums = [];
    for (var r2 = 1; r2 < R; r2++) {
      var fv = String(sheet.rows[r2][0] || '');
      if (fv.indexOf('合计') >= 0 || fv.indexOf('总计') >= 0) continue;
      var ev = evalCell(sheet, r2, st.c, 0);
      var nv = Number(ev);
      if (ev !== '' && !isNaN(nv)) nums.push(nv);
    }
    document.getElementById('stSel').textContent = ref + ' · ' + sheet.name;
    if (nums.length) {
      var s = nums.reduce(function(a,b){return a+b;}, 0);
      document.getElementById('stStats').textContent = '计数 ' + nums.length + ' · 求和 ' + (Math.round(s) === s ? s : s.toFixed(1));
    } else {
      document.getElementById('stStats').textContent = R + ' 行 × ' + C + ' 列';
    }
    var th = '';
    wb.sheets.forEach(function(sh, idx) {
      th += '<button class="tab' + (idx === wb.active ? ' active' : '') + '" type="button" data-sh="' + idx + '">' + esc(sh.name) + '</button>';
    });
    th += '<button class="tab" type="button" id="btnAddSh">+ 工作表</button>';
    document.getElementById('sheetTabs').innerHTML = th;
  }

  function applyMode(mode) {
    st.mode = mode === 'word' ? 'word' : 'excel';
    document.getElementById('excelPane').classList.toggle('active', st.mode === 'excel');
    document.getElementById('wordPane').classList.toggle('active', st.mode === 'word');
  }

  document.getElementById('gridTable').addEventListener('click', function(e) {
    var td = e.target.closest('td.cell');
    if (!td) return;
    st.r = Number(td.dataset.r); st.c = Number(td.dataset.c);
    renderExcel();
  });
  document.getElementById('fxInput').addEventListener('input', function(e) {
    cur().rows[st.r][st.c] = e.target.value;
    renderExcel();
  });
  document.getElementById('btnAddRow').addEventListener('click', function() {
    var sh = cur(), cols = sh.rows[0].length, at = Math.max(1, sh.rows.length - 1);
    sh.rows.splice(at, 0, Array(cols).fill(''));
    st.r = at; st.c = 0; renderExcel();
  });
  document.getElementById('btnAddCol').addEventListener('click', function() {
    var sh = cur();
    sh.rows.forEach(function(r, i){ r.push(i === 0 ? ('列 ' + (r.length + 1)) : ''); });
    st.c = sh.rows[0].length - 1; st.r = 0; renderExcel();
  });
  document.getElementById('btnSum').addEventListener('click', function() {
    var sh = cur(), col = colName(st.c), endR = Math.max(2, st.r);
    sh.rows[st.r][st.c] = '=SUM(' + col + '2:' + col + endR + ')';
    renderExcel();
  });
  document.getElementById('sheetTabs').addEventListener('click', function(e) {
    var t = e.target.closest('[data-sh]');
    if (t) { wb.active = Number(t.dataset.sh); st.r = 1; st.c = 0; renderExcel(); return; }
    if (e.target.closest('#btnAddSh')) {
      var n = wb.sheets.length + 1;
      wb.sheets.push({ name: '工作表 ' + n, rows: [['项目','数值 A','数值 B','合计'],['示例 1','100','200','=B2+C2'],['合计','=SUM(B2:B2)','=SUM(C2:C2)','=SUM(D2:D2)']] });
      wb.active = wb.sheets.length - 1; st.r = 1; st.c = 3; renderExcel();
    }
  });
  document.getElementById('docToolbar').addEventListener('click', function(e) {
    var p = e.target.closest('[data-preset]');
    if (p) {
      document.getElementById('paper').setAttribute('data-preset', p.dataset.preset);
      document.querySelectorAll('#docToolbar [data-preset]').forEach(function(b){ b.classList.toggle('active', b === p); });
      return;
    }
    if (e.target.closest('#btnToggleHf')) {
      st.showHf = !st.showHf;
      e.target.classList.toggle('active', st.showHf);
      document.getElementById('paperHdr').style.display = st.showHf ? 'flex' : 'none';
      document.getElementById('paperFtr').style.display = st.showHf ? 'flex' : 'none';
    }
  });

  window.__agclioOffice = {
    setMode: applyMode,
    exportSheetJson: function() {
      var sh = cur();
      var evaluated = sh.rows.map(function(row, r) {
        return row.map(function(_, c) { return evalCell(sh, r, c, 0); });
      });
      return JSON.stringify({ name: sh.name, rows: evaluated });
    },
    exportWordHtml: function() {
      var clone = document.getElementById('wordBody').cloneNode(true);
      clone.querySelectorAll('[contenteditable]').forEach(function(n){ n.removeAttribute('contenteditable'); });
      return clone.innerHTML;
    }
  };

  renderExcel();
  applyMode(st.mode);
})();
</script>
</body>
</html>"""
}
