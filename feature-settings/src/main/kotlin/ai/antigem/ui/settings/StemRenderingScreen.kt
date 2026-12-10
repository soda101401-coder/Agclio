package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.theme.AntiGemDesign

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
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
import ai.antigem.ui.designsystem.DsModalDialog
import androidx.compose.ui.window.DialogProperties
import ai.antigem.data.context.GlobalContext
import ai.antigem.data.render.A2UiRendererMode
import ai.antigem.data.render.RenderBundle
import ai.antigem.data.render.RenderComponent
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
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
    val a2uiMode by RenderBundle.a2uiRendererMode.collectAsState()
    var confirmRemove by remember { mutableStateOf(false) }
    var showGuide by remember { mutableStateOf(false) }
    var showPrompt by remember { mutableStateOf(false) }
    var showBundle by remember { mutableStateOf(false) }
    var cacheBytes by remember { mutableLongStateOf(0L) }
    var cacheTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(installed, cacheTick) { cacheBytes = withContext(Dispatchers.IO) { RenderBundle.cacheSizeBytes() } }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant

    Column(
        Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).navigationBarsPadding().padding(AntiGemDesign.spacing.screenHorizontal),
        verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.lg)
    ) {
        DsSettingsGroup(1) {
            Column {
                DsSettingsRow(
                    title = stringResource(R.string.agclio_chat_render_bundle),
                    subtitle = mb(RenderBundle.BUNDLE_SIZE) + " · " +
                        stringResource(if (installed) R.string.claude_settings_screen_installed else R.string.agclio_chat_not_installed),
                    icon = DsRoundedIcons.Download,
                    expanded = showBundle || status is RenderBundle.Status.Downloading ||
                        status == RenderBundle.Status.Extracting || status is RenderBundle.Status.Failed,
                    onClick = { showBundle = !showBundle }
                )
                DsExpandableContent(expanded = showBundle || status is RenderBundle.Status.Downloading ||
                    status == RenderBundle.Status.Extracting || status is RenderBundle.Status.Failed) {
                    Column(Modifier.padding(AntiGemDesign.spacing.md),
                        verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                        when (val st = status) {
                            is RenderBundle.Status.Downloading -> {
                                if (st.total > 0) {
                                    DsProgress(
                                        progress = (st.done.toFloat() / st.total).coerceIn(0f, 1f),
                                        label = stringResource(R.string.stem_rendering_screen_downloading_of, mb(st.done), mb(st.total)),
                                        showPercent = true
                                    )
                                } else {
                                    ai.antigem.ui.designsystem.DsIndeterminateProgress(stringResource(R.string.stem_rendering_screen_downloading_of, mb(st.done), mb(st.total)))
                                }
                                DsButton(text = stringResource(R.string.accounts_ui_cancel),
                                    onClick = { RenderBundle.cancel() }, kind = DsButtonKind.TEXT)
                            }
                            RenderBundle.Status.Extracting -> DsLoadingRow(label = stringResource(R.string.stem_rendering_screen_unpacking))
                            else -> {
                                if (st is RenderBundle.Status.Failed) DsHintBanner(text = st.message, tone = DsStatusTone.DANGER)
                                if (installed) {
                                    DsSettingsRow(title = stringResource(R.string.stem_rendering_screen_clear_tikz_cache, mb(cacheBytes)),
                                        enabled = cacheBytes > 0, onClick = { RenderBundle.clearCache(); cacheTick++ })
                                    DsSettingsRow(title = stringResource(R.string.browser_screen_remove), destructive = true,
                                        onClick = { confirmRemove = true })
                                } else {
                                    DsButton(text = if (st is RenderBundle.Status.Failed) stringResource(R.string.checkpoint_restore_sheet_try_again)
                                        else stringResource(R.string.stem_rendering_screen_download_bundle),
                                        onClick = { RenderBundle.download(context) }, kind = DsButtonKind.PRIMARY,
                                        modifier = Modifier.fillMaxWidth())
                                }
                            }
                        }
                    }
                }
            }
        }

        DsSectionHeader(stringResource(R.string.agclio_chat_render_types))
        DsSettingsGroup(RenderComponent.entries.size) { index ->
            val c = RenderComponent.entries[index]
            val available = !c.fromBundle || installed
            DsSettingsRow(
                title = stringResource(c.zhTitleRes),
                enabled = available,
                trailing = { DsSwitch(c in active, { RenderBundle.setEnabled(c, it) }, enabled = available) }
            )
        }
        if (RenderComponent.A2UI in active) {
            DsSectionHeader(stringResource(R.string.agclio_a2ui_renderer_title))
            DsSlidingSelector(
                options = listOf(
                    DsSegmentOption(A2UiRendererMode.NATIVE, stringResource(R.string.agclio_a2ui_renderer_native)),
                    DsSegmentOption(A2UiRendererMode.WEBUI, stringResource(R.string.agclio_a2ui_renderer_web)),
                ),
                selected = a2uiMode,
                onSelect = { RenderBundle.setA2UiRendererMode(it) },
                equalWidth = true,
                style = DsSlidingSelectorStyle.HighContrast,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (!installed) Text(stringResource(R.string.agclio_chat_render_requires_bundle),
            style = AntiGemDesign.typography.rowSubtitle, color = muted)
        if (active.any { it.library.contains("TikZ", ignoreCase = true) }) {
            Text(stringResource(R.string.agclio_chat_render_tikz_cost),
                style = AntiGemDesign.typography.rowSubtitle, color = muted)
        }

        DsSettingsGroup(2) { index ->
            if (index == 0) {
                DsSettingsRow(title = stringResource(R.string.agclio_chat_render_prompt),
                    trailing = { DsSwitch(tellAgents, { RenderBundle.setTellAgents(it) }) })
            } else {
                Column {
                    DsSettingsRow(title = stringResource(R.string.agclio_chat_view_prompt),
                        showChevron = true, onClick = { showPrompt = !showPrompt })
                    DsExpandableContent(expanded = showPrompt) {
                        val text = remember(active, tellAgents, installed) {
                            if (!tellAgents) ""
                            else RenderBundle.promptSection(canReadFiles = GlobalContext.canReadAppFiles).orEmpty()
                        }
                        SelectionContainer {
                            Text(text.ifBlank { stringResource(R.string.agclio_chat_no_prompt) },
                                fontFamily = FontFamily.Monospace, fontSize = 11.5.sp, lineHeight = 16.sp,
                                modifier = Modifier.fillMaxWidth().padding(AntiGemDesign.spacing.md))
                        }
                    }
                }
            }
        }
        DsSettingsGroup(1) {
            DsSettingsRow(
                title = stringResource(R.string.stem_rendering_screen_guide_syntax_and_live_examples),
                icon = DsRoundedIcons.Skills, showChevron = true,
                onClick = { showGuide = true }
            )
        }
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
    DsModalDialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().systemBarsPadding()) {
                Row(
                    Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    DsIconButton(
                        icon = DsRoundedIcons.Close,
                        label = stringResource(R.string.accounts_ui_close),
                        onClick = onDismiss
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.stem_rendering_screen_stem_diagrams_guide), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                }
                DsHairlineDivider()
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 10.dp, bottom = 10.dp + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding())) {
                    items(blocks) { block -> MarkdownBlockView(block = block) }
                }
            }
        }
    }
}

/** Resource-backed labels in Settings → STEM & diagrams. */
private val RenderComponent.zhTitleRes: Int
    get() = when (this) {
        RenderComponent.A2UI -> R.string.review_ui_stem_a2ui_title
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
        RenderComponent.A2UI -> R.string.review_ui_stem_a2ui_summary
        RenderComponent.CHEM -> R.string.review_ui_stem_chem_summary
        RenderComponent.SMILES -> R.string.review_ui_stem_smiles_summary
        RenderComponent.FUNCTION_PLOT -> R.string.review_ui_stem_function_plot_summary
        RenderComponent.JSXGRAPH -> R.string.review_ui_stem_jsxgraph_summary
        RenderComponent.MATTER -> R.string.review_ui_stem_matter_summary
        RenderComponent.TIKZ -> R.string.review_ui_stem_tikz_summary
        RenderComponent.MERMAID -> R.string.review_ui_stem_mermaid_summary
    }
