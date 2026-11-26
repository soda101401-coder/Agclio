package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import ai.antigem.data.context.GlobalContext
import ai.antigem.data.render.RenderBundle
import ai.antigem.data.render.RenderComponent
import ai.antigem.theme.QuotaGreen
import ai.antigem.ui.components.MarkdownBlockView
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.components.parseMarkdownBlocks
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsProgress
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Settings → STEM & diagrams: download the render bundle (one zip from the app's GitHub release), switch each kind
 * of block on or off, tell agents about them, and read the guide (its examples render live).
 */
@Composable
fun StemRenderingScreen() {
    val context = LocalContext.current
    remember { RenderBundle.init(context) }
    val installed by RenderBundle.installed.collectAsState()
    val status by RenderBundle.status.collectAsState()
    val active by RenderBundle.active.collectAsState()
    val tellAgents by RenderBundle.tellAgents.collectAsState()
    var confirmRemove by remember { mutableStateOf(false) }
    var showGuide by remember { mutableStateOf(false) }
    var showPrompt by remember { mutableStateOf(false) }
    var cacheBytes by remember { mutableLongStateOf(0L) }
    var cacheTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(installed, cacheTick) { cacheBytes = withContext(Dispatchers.IO) { RenderBundle.cacheSizeBytes() } }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant

    Column(Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).padding(16.dp)) {
        // ----- the bundle -----
        DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.stem_rendering_screen_offline_bundle), fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        Text(
                            "${RenderBundle.BUNDLE_TAG} · ${mb(RenderBundle.BUNDLE_SIZE)}" + if (installed) " · 已安装" else "",
                            fontSize = 12.sp, color = if (installed) QuotaGreen else muted
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                DsHintBanner(
                    text = "每个图表块在独立 WebView 中运行，TikZ 首次渲染较慢且占内存，不用的项可在下方关闭。",
                    icon = Icons.Outlined.Warning,
                    tone = DsStatusTone.WARNING
                )
                Spacer(Modifier.height(10.dp))
                when (val s = status) {
                    is RenderBundle.Status.Downloading -> {
                        val fraction = if (s.total > 0) (s.done.toFloat() / s.total).coerceIn(0f, 1f) else 0f
                        DsProgress(
                            progress = fraction,
                            label = stringResource(R.string.stem_rendering_screen_downloading_of, (mb(s.done)).toString(), (mb(s.total)).toString())
                        )
                        Spacer(Modifier.height(6.dp))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            DsButton(
                                text = stringResource(R.string.accounts_ui_cancel),
                                onClick = { RenderBundle.cancel() },
                                kind = DsButtonKind.TEXT,
                                minHeight = 36.dp
                            )
                        }
                    }
                    RenderBundle.Status.Extracting -> {
                        DsLoadingRow(label = stringResource(R.string.stem_rendering_screen_unpacking))
                    }
                    else -> {
                        if (s is RenderBundle.Status.Failed) {
                            DsHintBanner(text = s.message, tone = DsStatusTone.DANGER)
                            Spacer(Modifier.height(6.dp))
                        }
                        if (installed) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                DsButton(
                                    text = stringResource(R.string.browser_screen_remove),
                                    onClick = { confirmRemove = true },
                                    kind = DsButtonKind.OUTLINE,
                                    minHeight = 36.dp
                                )
                                DsButton(
                                    text = stringResource(R.string.stem_rendering_screen_clear_tikz_cache, (mb(cacheBytes)).toString()),
                                    onClick = { RenderBundle.clearCache(); cacheTick++ },
                                    kind = DsButtonKind.TEXT,
                                    enabled = cacheBytes > 0,
                                    minHeight = 36.dp
                                )
                            }
                        } else {
                            DsButton(
                                text = if (s is RenderBundle.Status.Failed) stringResource(R.string.checkpoint_restore_sheet_try_again) else stringResource(R.string.stem_rendering_screen_download_bundle),
                                onClick = { RenderBundle.download(context) },
                                kind = DsButtonKind.PRIMARY,
                                leadingIcon = Icons.Outlined.CloudDownload
                            )
                        }
                    }
                }
            }
        }

        // ----- what to use -----
        Spacer(Modifier.height(22.dp))
        SettingsSectionTitle(stringResource(R.string.stem_rendering_screen_what_to_use))
        Spacer(Modifier.height(8.dp))
        DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(vertical = 6.dp)) {
                RenderComponent.entries.forEachIndexed { i, c ->
                    if (i > 0) DsHairlineDivider(Modifier.padding(horizontal = 14.dp))
                    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(c.zhTitleRes), fontSize = 14.sp, fontWeight = FontWeight.Medium)
                            val note = when {
                                !c.fromBundle -> "${c.library} · 内置"
                                !installed -> "${c.library} ${c.version} · 需要离线包"
                                else -> "${c.library} ${c.version}"
                            }
                            Text(note, fontSize = 11.5.sp, color = if (c in active) QuotaGreen else muted)
                        }
                        Spacer(Modifier.width(10.dp))
                        // bundle parts can be switched on only once the bundle is downloaded
                        SettingsSwitch(
                            checked = c in active,
                            onCheckedChange = { RenderBundle.setEnabled(c, it) },
                            enabled = !c.fromBundle || installed
                        )
                    }
                }
            }
        }

        // ----- agents -----
        Spacer(Modifier.height(22.dp))
        DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.stem_rendering_screen_tell_agents_about_these_blocks), fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        Text(stringResource(R.string.stem_rendering_screen_global_context_first_message_of_each_chat), fontSize = 12.sp, color = muted)
                    }
                    SettingsSwitch(checked = tellAgents, onCheckedChange = { RenderBundle.setTellAgents(it) })
                }
                Spacer(Modifier.height(6.dp))
                DsDisclosureHeader(
                    title = if (showPrompt) stringResource(R.string.global_context_screen_hide_the_text) else stringResource(R.string.global_context_screen_show_exactly_what_is_sent),
                    expanded = showPrompt,
                    onToggle = { showPrompt = !showPrompt },
                    compact = true
                )
                DsExpandableContent(expanded = showPrompt) {
                    val text = remember(active, tellAgents, installed) {
                        if (!tellAgents) "(off: nothing is sent)"
                        else RenderBundle.promptSection(canReadFiles = GlobalContext.canReadAppFiles) ?: "(nothing switched on)"
                    }
                    SelectionContainer {
                        Text(
                            text,
                            fontFamily = FontFamily.Monospace, fontSize = 11.5.sp, lineHeight = 16.sp,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(dsSoftSelectedFill())
                                .padding(10.dp)
                        )
                    }
                }
            }
        }

        // ----- guide -----
        Spacer(Modifier.height(16.dp))
        DsButton(
            text = stringResource(R.string.stem_rendering_screen_guide_syntax_and_live_examples),
            onClick = { showGuide = true },
            modifier = Modifier.fillMaxWidth(),
            kind = DsButtonKind.SECONDARY,
            leadingIcon = Icons.AutoMirrored.Outlined.MenuBook
        )
        Spacer(Modifier.height(24.dp))
    }

    if (confirmRemove) {
        DsConfirmDialog(
            title = stringResource(R.string.stem_rendering_screen_remove_the_bundle),
            message = stringResource(R.string.stem_rendering_screen_blocks_that_need_it_show_as_code),
            confirmLabel = stringResource(R.string.browser_screen_remove),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = { RenderBundle.remove(); confirmRemove = false; cacheTick++ },
            onDismiss = { confirmRemove = false },
            destructive = true
        )
    }
    if (showGuide) StemGuideDialog(onDismiss = { showGuide = false })
}

private fun mb(bytes: Long): String = if (bytes <= 0) "0 MB" else "%.1f MB".format(bytes / 1_048_576.0)

/** The guide, drawn by the chat's own renderer: every example shows as it will in a chat. */
@Composable
private fun StemGuideDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val blocks = remember { parseMarkdownBlocks(RenderBundle.guideText(context), emptyList()) }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().systemBarsPadding()) {
                Row(
                    Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    DsIconButton(
                        icon = Icons.Default.Close,
                        label = stringResource(R.string.accounts_ui_close),
                        onClick = onDismiss,
                        modifier = Modifier.size(36.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.stem_rendering_screen_stem_diagrams_guide), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                }
                DsHairlineDivider()
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)) {
                    items(blocks) { block -> MarkdownBlockView(block = block) }
                }
            }
        }
    }
}

/** Resource-backed labels in Settings → STEM & diagrams. */
private val RenderComponent.zhTitleRes: Int
    get() = when (this) {
        RenderComponent.CHEM -> R.string.review_ui_stem_chem_title
        RenderComponent.SMILES -> R.string.review_ui_stem_smiles_title
        RenderComponent.FUNCTION_PLOT -> R.string.review_ui_stem_function_plot_title
        RenderComponent.JSXGRAPH -> R.string.review_ui_stem_jsxgraph_title
        RenderComponent.MATTER -> R.string.review_ui_stem_matter_title
        RenderComponent.TIKZ -> R.string.review_ui_stem_tikz_title
        RenderComponent.MERMAID -> R.string.review_ui_stem_mermaid_title
    }

private val RenderComponent.zhSummaryRes: Int
    get() = when (this) {
        RenderComponent.CHEM -> R.string.review_ui_stem_chem_summary
        RenderComponent.SMILES -> R.string.review_ui_stem_smiles_summary
        RenderComponent.FUNCTION_PLOT -> R.string.review_ui_stem_function_plot_summary
        RenderComponent.JSXGRAPH -> R.string.review_ui_stem_jsxgraph_summary
        RenderComponent.MATTER -> R.string.review_ui_stem_matter_summary
        RenderComponent.TIKZ -> R.string.review_ui_stem_tikz_summary
        RenderComponent.MERMAID -> R.string.review_ui_stem_mermaid_summary
    }
