package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsDangerRow
import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.theme.AgclioDesign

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
import ai.antigem.ui.designsystem.DsFullScreenDialog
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
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.ui.designsystem.DsTopBar
import ai.antigem.ui.designsystem.LocalPageHeaderHeight
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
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
    var showBundle by remember { mutableStateOf(false) }
    var cacheBytes by remember { mutableLongStateOf(0L) }
    var cacheTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(installed, cacheTick) { cacheBytes = withContext(Dispatchers.IO) { RenderBundle.cacheSizeBytes() } }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant

    val generalComponents = remember {
        listOf(
            RenderComponent.A2UI,
            RenderComponent.MERMAID,
            RenderComponent.INTERACTIVE_UI
        )
    }
    val stemComponents = remember {
        listOf(
            RenderComponent.CHEM,
            RenderComponent.SMILES,
            RenderComponent.FUNCTION_PLOT,
            RenderComponent.JSXGRAPH,
            RenderComponent.MATTER,
            RenderComponent.TIKZ
        )
    }

    SettingsPageBody {
        // Master toggle + live injected prompt preview
        DsSettingsGroup(2) { index ->
            if (index == 0) {
                DsSettingsRow(
                    title = stringResource(R.string.agclio_chat_render_prompt),
                    trailing = { DsSwitch(tellAgents, { RenderBundle.setTellAgents(it) }) }
                )
            } else {
                Column {
                    DsSettingsRow(
                        title = stringResource(R.string.agclio_chat_view_prompt),
                        showChevron = true,
                        onClick = { showPrompt = !showPrompt }
                    )
                    DsExpandableContent(expanded = showPrompt) {
                        val text = remember(active, tellAgents, installed) {
                            if (!tellAgents) ""
                            else RenderBundle.promptSection(canReadFiles = GlobalContext.canReadAppFiles).orEmpty()
                        }
                        SelectionContainer {
                            Text(
                                text.ifBlank { stringResource(R.string.agclio_chat_no_prompt) },
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.5.sp,
                                lineHeight = 16.sp,
                                modifier = Modifier.fillMaxWidth().padding(AgclioDesign.spacing.md)
                            )
                        }
                    }
                }
            }
        }

        // Built-in general visual renderers: A2UI, Mermaid, HTML interactive UI
        DsSectionHeader(stringResource(R.string.render_section_general))
        DsSettingsGroup(generalComponents.size) { index ->
            val c = generalComponents[index]
            val subtitle = if (c == RenderComponent.MERMAID && installed) {
                stringResource(R.string.render_mermaid_offline_ready)
            } else {
                null
            }
            DsSettingsRow(
                title = stringResource(c.zhTitleRes),
                subtitle = subtitle,
                enabled = tellAgents,
                trailing = {
                    DsSwitch(
                        checked = c in active,
                        onCheckedChange = { RenderBundle.setEnabled(c, it) },
                        enabled = tellAgents
                    )
                }
            )
        }

        // Optional STEM rendering & offline bundle
        DsSectionHeader(stringResource(R.string.render_section_stem))
        DsSettingsGroup(2) { index ->
            if (index == 0) {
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
                        when (val st = status) {
                            is RenderBundle.Status.Downloading -> {
                                Column(Modifier.padding(AgclioDesign.spacing.md), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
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
                            }
                            RenderBundle.Status.Extracting -> {
                                Box(Modifier.padding(AgclioDesign.spacing.md)) {
                                    DsLoadingRow(label = stringResource(R.string.stem_rendering_screen_unpacking))
                                }
                            }
                            else -> {
                                if (installed) {
                                    Column(Modifier.fillMaxWidth()) {
                                        if (st is RenderBundle.Status.Failed) {
                                            Box(Modifier.padding(AgclioDesign.spacing.md)) {
                                                DsHintBanner(text = st.message, tone = DsStatusTone.DANGER)
                                            }
                                        }
                                        DsHairlineDivider()
                                        DsSettingsRow(title = stringResource(R.string.stem_rendering_screen_clear_tikz_cache, mb(cacheBytes)),
                                            enabled = cacheBytes > 0, onClick = { RenderBundle.clearCache(); cacheTick++ })
                                        DsInsetDivider()
                                        DsDangerRow(label = stringResource(R.string.browser_screen_remove),
                                            detail = "需确认", standalone = false,
                                            onClick = { confirmRemove = true })
                                    }
                                } else {
                                    Column(Modifier.padding(AgclioDesign.spacing.md), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                                        if (st is RenderBundle.Status.Failed) DsHintBanner(text = st.message, tone = DsStatusTone.DANGER)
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
            } else {
                DsSettingsRow(
                    title = stringResource(R.string.stem_rendering_screen_guide_syntax_and_live_examples),
                    icon = DsRoundedIcons.Skills,
                    showChevron = true,
                    onClick = { showGuide = true }
                )
            }
        }

        DsSettingsGroup(stemComponents.size) { index ->
            val c = stemComponents[index]
            val available = tellAgents && (!c.fromBundle || installed)
            DsSettingsRow(
                title = stringResource(c.zhTitleRes),
                enabled = available,
                trailing = { DsSwitch(c in active, { RenderBundle.setEnabled(c, it) }, enabled = available) }
            )
        }
        if (!installed) Text(stringResource(R.string.agclio_chat_render_requires_bundle),
            style = AgclioDesign.typography.rowSubtitle, color = muted)
        if (active.any { it.library.contains("TikZ", ignoreCase = true) }) {
            Text(stringResource(R.string.agclio_chat_render_tikz_cost),
                style = AgclioDesign.typography.rowSubtitle, color = muted)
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
    val background = dsGroupedCanvasColor()
    DsFullScreenDialog(
        onDismissRequest = onDismiss,
        systemBarSurfaceColor = background
    ) {
        DsPageFrame(
            overlayHeader = true,
            containerColor = background,
            header = {
                DsTopBar(
                    title = stringResource(R.string.stem_rendering_screen_stem_diagrams_guide),
                    navigationIcon = DsIconKind.Close.vector,
                    navigationDescription = stringResource(R.string.accounts_ui_close),
                    onNavigateBack = onDismiss
                )
            }
        ) {
            LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = 14.dp,
                    end = 14.dp,
                    top = LocalPageHeaderHeight.current + 12.dp,
                    bottom = 10.dp
                )
            ) {
                items(blocks) { block -> MarkdownBlockView(block = block) }
            }
        }
    }
}

/** Resource-backed labels in Settings → STEM & diagrams. */
private val RenderComponent.zhTitleRes: Int
    get() = when (this) {
        RenderComponent.A2UI -> R.string.review_ui_stem_a2ui_title
        RenderComponent.INTERACTIVE_UI -> R.string.review_ui_stem_interactive_ui_title
        RenderComponent.CHEM -> R.string.review_ui_stem_chem_title
        RenderComponent.SMILES -> R.string.review_ui_stem_smiles_title
        RenderComponent.FUNCTION_PLOT -> R.string.review_ui_stem_function_plot_title
        RenderComponent.JSXGRAPH -> R.string.review_ui_stem_jsxgraph_title
        RenderComponent.MATTER -> R.string.review_ui_stem_matter_title
        RenderComponent.TIKZ -> R.string.review_ui_stem_tikz_title
        RenderComponent.MERMAID -> R.string.review_ui_stem_mermaid_title
    }
