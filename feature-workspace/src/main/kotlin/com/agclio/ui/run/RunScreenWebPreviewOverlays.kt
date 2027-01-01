package com.agclio.ui.run

import com.agclio.core.resources.R
import com.agclio.feature.workspace.R as WorkspaceR
import com.agclio.data.webpreview.AgentActionVisual
import com.agclio.data.webpreview.ElementAncestor
import com.agclio.data.webpreview.PickedElementInfo
import com.agclio.data.webpreview.WebPreviewBridge
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppColors
import com.agclio.theme.AppMotion
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.components.ChatToastType
import com.agclio.ui.designsystem.DsAdaptiveSlidingSelector
import com.agclio.ui.designsystem.DsBottomSheet
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsOptionRow
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSegmentedContent
import com.agclio.ui.designsystem.DsSlidingSelectorSize
import com.agclio.ui.designsystem.DsSheetHeader
import com.agclio.ui.designsystem.DsSheetScrollColumn
import com.agclio.ui.designsystem.DsTextField
import com.agclio.ui.designsystem.dsGroupedCardColor
import com.agclio.ui.designsystem.dsSoftSelectedFill
import android.app.Activity
import android.content.Intent
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

@Composable
internal fun PreviewActionChip(
    icon: ImageVector,
    label: String,
    selected: Boolean,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(AgclioDesign.radii.pill)
    val bg = when {
        danger -> AppColors.current.danger.copy(alpha = 0.14f)
        selected -> dsSoftSelectedFill()
        else -> dsGroupedCardColor()
    }
    val fg = when {
        danger -> AppColors.current.danger
        selected -> MaterialTheme.colorScheme.onSurface
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val borderColor = when {
        danger -> AppColors.current.danger.copy(alpha = 0.35f)
        selected -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.22f)
        else -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
    }
    Row(
        modifier = Modifier
            .clip(shape)
            .background(bg)
            .border(AgclioDesign.borders.hairline, borderColor, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(14.dp))
        Text(label, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = fg, maxLines = 1)
    }
}

/**
 * Native Compose overlay drawing an animated bounding ring + click ripple
 * for live agent actions with zero DOM mutation.
 */
@Composable
internal fun AgentActionCanvasOverlay(
    action: AgentActionVisual,
    modifier: Modifier = Modifier,
) {
    val progress = remember(action.ts) { Animatable(0f) }
    val reducedMotion = AgclioDesign.reducedMotion
    val ringColor = AppColors.current.info
    LaunchedEffect(action.ts, reducedMotion) {
        progress.snapTo(0f)
        progress.animateTo(1f, animationSpec = AppMotion.Optical.webPreviewActionRipple(reducedMotion))
    }
    Canvas(modifier = modifier.fillMaxSize()) {
        val sx = size.width / action.vw.coerceAtLeast(1f)
        val sy = size.height / action.vh.coerceAtLeast(1f)
        val left = (action.x * sx).coerceIn(0f, size.width)
        val top = (action.y * sy).coerceIn(0f, size.height)
        val rw = (action.w * sx).coerceAtLeast(18f).coerceAtMost(size.width - left)
        val rh = (action.h * sy).coerceAtLeast(18f).coerceAtMost(size.height - top)
        val alpha = (1f - progress.value * 0.45f).coerceIn(0.25f, 1f)
        drawRoundRect(
            color = ringColor.copy(alpha = 0.16f * alpha),
            topLeft = Offset(left, top),
            size = Size(rw, rh),
            cornerRadius = CornerRadius(10f, 10f),
        )
        drawRoundRect(
            color = ringColor.copy(alpha = alpha),
            topLeft = Offset(left, top),
            size = Size(rw, rh),
            cornerRadius = CornerRadius(10f, 10f),
            style = Stroke(width = 3.dp.toPx()),
        )
        val cx = left + rw / 2f
        val cy = top + rh / 2f
        val rippleRadius = (12.dp.toPx() + 34.dp.toPx() * progress.value)
        drawCircle(
            color = ringColor.copy(alpha = (1f - progress.value).coerceIn(0f, 0.85f)),
            radius = rippleRadius,
            center = Offset(cx, cy),
            style = Stroke(width = 2.dp.toPx()),
        )
    }
}

/** Floating status pill for active agent actions with 1-tap Pause / Resume gate. */
@Composable
internal fun AgentStatusPill(
    action: AgentActionVisual?,
    paused: Boolean,
    onTogglePause: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val visible = paused || action != null
    val reduced = AgclioDesign.reducedMotion
    AnimatedVisibility(
        visible = visible,
        enter = com.agclio.theme.AppMotion.Transitions.badgePopEnter(reduced),
        exit = com.agclio.theme.AppMotion.Transitions.badgePopExit(reduced),
        modifier = modifier,
    ) {
        val shape = RoundedCornerShape(AgclioDesign.radii.pill)
        val accent = if (paused) AppColors.current.warning else AppColors.current.info
        val text = when {
            paused -> stringResource(R.string.run_preview_agent_paused)
            action != null -> {
                val target = action.label.ifBlank { action.ref }
                stringResource(R.string.run_preview_agent_acting, action.op, target)
            }
            else -> ""
        }
        Row(
            modifier = Modifier
                .clip(shape)
                .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.94f))
                .border(AgclioDesign.borders.hairline, accent.copy(alpha = 0.55f), shape)
                .clickable(onClick = onTogglePause)
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(accent))
            Text(
                text = text,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Icon(
                imageVector = if (paused) DsRoundedIcons.Play else DsRoundedIcons.Pause,
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(14.dp),
            )
            Text(
                text = stringResource(if (paused) R.string.run_preview_agent_resume else R.string.run_preview_agent_pause),
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = accent,
            )
        }
    }
}

/** Transient HMR pulse indicator shown for ~2.2 seconds after a Vite/Next hot update. */
@Composable
internal fun HmrPulseChip(
    status: String,
    pulseTs: Long,
    modifier: Modifier = Modifier,
) {
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(pulseTs) {
        if (pulseTs > 0L && status.isNotBlank()) {
            visible = true
            delay(2200L)
            visible = false
        }
    }
    val reduced = AgclioDesign.reducedMotion
    AnimatedVisibility(
        visible = visible,
        enter = com.agclio.theme.AppMotion.Transitions.badgePopEnter(reduced),
        exit = com.agclio.theme.AppMotion.Transitions.badgePopExit(reduced),
        modifier = modifier,
    ) {
        val isErr = status == "error"
        val tint = if (isErr) AppColors.current.danger else AppColors.current.accentTeal
        val shape = RoundedCornerShape(AgclioDesign.radii.pill)
        Row(
            modifier = Modifier
                .clip(shape)
                .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.92f))
                .border(AgclioDesign.borders.hairline, tint.copy(alpha = 0.45f), shape)
                .padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(DsRoundedIcons.Bolt, contentDescription = null, tint = tint, modifier = Modifier.size(13.dp))
            Text(
                text = stringResource(
                    if (isErr) R.string.run_preview_hmr_error else R.string.run_preview_hmr_updated
                ),
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Medium,
                color = tint,
            )
        }
    }
}

/** Floating corner diagnostic health badge opening the native Diagnostic Peek sheet. */
@Composable
internal fun DiagnosticHealthBadge(
    errorCount: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(AgclioDesign.radii.pill)
    val hasErr = errorCount > 0
    val tint = if (hasErr) AppColors.current.danger else AppColors.current.accentTeal
    Row(
        modifier = modifier
            .clip(shape)
            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.94f))
            .border(AgclioDesign.borders.hairline, tint.copy(alpha = 0.45f), shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(
            imageVector = if (hasErr) DsRoundedIcons.Error else DsRoundedIcons.Check,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(14.dp),
        )
        Text(
            text = if (hasErr) {
                stringResource(R.string.run_preview_diag_issues_count, errorCount)
            } else {
                stringResource(R.string.run_preview_diag_ok)
            },
            fontSize = 11.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = tint,
        )
    }
}

/** Tappable DOM ancestor breadcrumb bar to step up/down without fat-finger misses. */
@Composable
internal fun DomBreadcrumbBar(
    ancestors: List<ElementAncestor>,
    activeSelector: String,
    onSelectAncestor: (String) -> Unit,
) {
    if (ancestors.size <= 1) return
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(dsGroupedCardColor().copy(alpha = 0.85f))
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        ancestors.forEachIndexed { idx, anc ->
            val selected = anc.selector == activeSelector || idx == ancestors.lastIndex
            val chipShape = RoundedCornerShape(AgclioDesign.radii.sm)
            Box(
                modifier = Modifier
                    .clip(chipShape)
                    .background(if (selected) dsSoftSelectedFill() else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
                    .clickable { onSelectAncestor(anc.selector) }
                    .padding(horizontal = 7.dp, vertical = 3.dp),
            ) {
                Text(
                    text = anc.label,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            if (idx < ancestors.lastIndex) {
                Text("›", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f))
            }
        }
    }
}

/** Per-pin annotation sheet with quick-intent chips and Android voice dictation. */
@Composable
internal fun PinAnnotationSheet(
    pin: PickedElementInfo,
    pinCount: Int,
    onDismiss: () -> Unit,
    onSave: (String, String?) -> Unit,
    onSendNow: (String, String?) -> Unit,
) {
    var note by remember(pin.selector) { mutableStateOf(pin.note) }
    var selectedIntent by remember(pin.selector) { mutableStateOf(pin.intent) }
    val voiceLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            val spoken = res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if (!spoken.isNullOrBlank()) {
                note = if (note.isBlank()) spoken else "$note $spoken"
            }
        }
    }
    val noIntent = stringResource(WorkspaceR.string.workspace_preview_intent_none)
    val intents: List<DsSegmentOption<String?>> = listOf(
        DsSegmentOption<String?>(null, noIntent),
        DsSegmentOption("Fix", stringResource(R.string.run_preview_intent_fix)),
        DsSegmentOption("Spacing", stringResource(R.string.run_preview_intent_spacing)),
        DsSegmentOption("Color", stringResource(R.string.run_preview_intent_color)),
        DsSegmentOption("Copy", stringResource(R.string.run_preview_intent_copy)),
    )
    val voiceUnavailable = stringResource(WorkspaceR.string.workspace_preview_voice_unavailable)
    val sendLabel = if (pinCount > 1) {
        stringResource(R.string.run_preview_send_elements, pinCount)
    } else stringResource(R.string.run_preview_send_element)

    DsBottomSheet(onDismiss = onDismiss, imePadding = true) {
        Column(
            modifier = Modifier.fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.lg)
                .padding(bottom = AgclioDesign.spacing.lg),
        ) {
            DsSheetHeader(
                title = stringResource(R.string.run_preview_annotate_title),
                subtitle = pin.sourceHeadline() ?: pin.selector,
                actions = {
                    DsIconButton(
                        icon = DsRoundedIcons.Check,
                        label = stringResource(R.string.run_preview_annotate_save),
                        onClick = { onSave(note, selectedIntent) },
                    )
                    DsIconButton(
                        icon = DsRoundedIcons.Send,
                        label = sendLabel,
                        tint = MaterialTheme.colorScheme.primary,
                        onClick = { onSendNow(note, selectedIntent) },
                    )
                },
            )
            DsSheetScrollColumn(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                DsOptionRow(
                    title = stringResource(WorkspaceR.string.workspace_preview_intent_label),
                    options = intents,
                    selected = selectedIntent,
                    selectedLabel = intents.firstOrNull { it.value == selectedIntent }?.label ?: selectedIntent ?: noIntent,
                    onSelect = { selectedIntent = it },
                )
                DsTextField(
                    value = note,
                    onValueChange = { note = it },
                    label = stringResource(R.string.run_preview_annotate_btn),
                    placeholder = stringResource(R.string.run_preview_annotate_hint),
                    singleLine = false,
                    minLines = 2,
                    maxLines = 5,
                    trailingIcon = {
                        DsIconButton(
                            icon = DsRoundedIcons.Mic,
                            label = stringResource(R.string.run_preview_voice_input),
                            onClick = {
                                runCatching {
                                    val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                                        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                                    }
                                    voiceLauncher.launch(intent)
                                }.onFailure {
                                    AppToastHelper.showToast(it.message ?: voiceUnavailable, ChatToastType.ERROR)
                                }
                            },
                        )
                    },
                )
            }
        }
    }
}

/** Native 3-tab Diagnostic Peek sheet (Issues / Console / Network) without loading Eruda. */
@Composable
internal fun DiagnosticPeekSheet(
    url: String,
    onDismiss: () -> Unit,
    onHighlightSelector: (String) -> Unit,
    onFixInChat: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var tab by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var auditJson by remember { mutableStateOf<JSONObject?>(null) }
    var consoleLogs by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var networkLogs by remember { mutableStateOf<List<JSONObject>>(emptyList()) }

    fun refresh() {
        scope.launch {
            loading = true
            auditJson = WebPreviewBridge.audit()
            val cArr = WebPreviewBridge.getConsole(level = null, limit = 30).optJSONArray("logs") ?: JSONArray()
            consoleLogs = (0 until cArr.length()).mapNotNull { cArr.optJSONObject(it) }.reversed()
            val nArr = WebPreviewBridge.getNetwork(failedOnly = false, limit = 25).optJSONArray("requests") ?: JSONArray()
            networkLogs = (0 until nArr.length()).mapNotNull { nArr.optJSONObject(it) }.reversed()
            loading = false
        }
    }
    LaunchedEffect(Unit) { refresh() }

    DsBottomSheet(onDismiss = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 520.dp)
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            DsSheetHeader(
                title = stringResource(R.string.run_preview_diag_sheet_title),
                subtitle = url.removePrefix("http://").removePrefix("https://"),
                actions = {
                    DsIconButton(
                        icon = DsRoundedIcons.Refresh,
                        label = stringResource(R.string.run_preview_reload),
                        onClick = { refresh() },
                        enabled = !loading,
                    )
                },
            )
            DsAdaptiveSlidingSelector(
                options = listOf(
                    DsSegmentOption(0, stringResource(R.string.run_preview_diag_tab_issues)),
                    DsSegmentOption(1, stringResource(R.string.run_preview_diag_tab_console)),
                    DsSegmentOption(2, stringResource(R.string.run_preview_diag_tab_network)),
                ),
                selected = tab,
                onSelect = { tab = it },
                size = DsSlidingSelectorSize.Compact,
                modifier = Modifier.fillMaxWidth(),
            )
            if (loading) {
                DsLoadingRow(stringResource(R.string.run_preview_diag_loading))
            } else {
                DsSegmentedContent(
                    selected = tab,
                    indexOf = { it },
                    modifier = Modifier.weight(1f, fill = false).fillMaxWidth(),
                    label = "web_preview_diagnostics_tab",
                ) { selected ->
                    DsSheetScrollColumn(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                        when (selected) {
                            0 -> DiagnosticIssuesTab(auditJson, url, onHighlightSelector, onFixInChat)
                            1 -> DiagnosticConsoleTab(consoleLogs, url, onFixInChat)
                            else -> DiagnosticNetworkTab(networkLogs, url, onFixInChat)
                        }
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
        }
    }
}

@Composable
private fun DiagnosticIssuesTab(
    audit: JSONObject?,
    url: String,
    onHighlight: (String) -> Unit,
    onFix: (String) -> Unit,
) {
    data class IssueRow(val title: String, val detail: String, val selector: String?)
    val items = remember(audit) {
        buildList {
            if (audit == null || !audit.optBoolean("ok", false)) return@buildList
            val ov = audit.optJSONObject("overflowX")
            if (ov != null && ov.optBoolean("hasOverflow", false)) {
                val off = ov.optJSONArray("offenders")?.optJSONObject(0)
                add(IssueRow("Horizontal overflow (+${ov.optInt("deltaPx")}px)", off?.optString("sel").orEmpty(), off?.optString("sel")))
            }
            fun collect(arrKey: String, label: String) {
                val arr = audit.optJSONArray(arrKey) ?: return
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val sel = o.optString("sel").ifBlank { null }
                    val detail = o.optString("src").ifBlank { o.optString("text").ifBlank { o.optString("hint") } }
                    add(IssueRow(label, listOfNotNull(sel, detail.ifBlank { null }).joinToString(" · "), sel))
                }
            }
            collect("brokenImages", "Broken image")
            collect("zeroSizeInteractive", "Zero-size interactive")
            collect("occludedInteractive", "Occluded element")
            collect("smallTapTargets", "Small tap target")
            collect("missingA11yNames", "Missing accessible name")
        }
    }
    if (items.isEmpty()) {
        Text(
            text = stringResource(R.string.run_preview_diag_empty_issues),
            fontSize = 12.5.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    items.forEach { item ->
        DiagnosticCard(
            title = item.title,
            detail = item.detail,
            danger = true,
            onHighlight = item.selector?.let { sel -> { onHighlight(sel) } },
            onFix = {
                onFix("Fix layout/accessibility issue on $url:\n- ${item.title}\n- Target: `${item.detail}`")
            },
        )
    }
}

@Composable
private fun DiagnosticConsoleTab(logs: List<JSONObject>, url: String, onFix: (String) -> Unit) {
    if (logs.isEmpty()) {
        Text(stringResource(R.string.run_preview_diag_empty_console), fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    logs.forEach { log ->
        val lvl = log.optString("level", "log")
        val msg = log.optString("msg")
        val isErr = lvl == "error" || lvl == "exception" || lvl == "unhandledrejection"
        DiagnosticCard(
            title = "[$lvl]",
            detail = msg,
            danger = isErr,
            onHighlight = null,
            onFix = if (isErr) {
                { onFix("Fix console $lvl on $url:\n```\n$msg\n```") }
            } else null,
        )
    }
}

@Composable
private fun DiagnosticNetworkTab(reqs: List<JSONObject>, url: String, onFix: (String) -> Unit) {
    if (reqs.isEmpty()) {
        Text(stringResource(R.string.run_preview_diag_empty_network), fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    reqs.forEach { r ->
        val status = r.optInt("status", 0)
        val method = r.optString("method", "GET")
        val targetUrl = r.optString("url")
        val ms = r.optInt("ms", 0)
        val failed = status == 0 || status >= 400
        DiagnosticCard(
            title = "$method $status (${ms}ms)",
            detail = targetUrl,
            danger = failed,
            onHighlight = null,
            onFix = if (failed) {
                { onFix("Fix failed network request on $url:\n- $method $targetUrl -> HTTP $status (${ms}ms)") }
            } else null,
        )
    }
}

@Composable
private fun DiagnosticCard(
    title: String,
    detail: String,
    danger: Boolean,
    onHighlight: (() -> Unit)?,
    onFix: (() -> Unit)?,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(dsGroupedCardColor())
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = title,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            fontFamily = FontFamily.Monospace,
            color = if (danger) AppColors.current.danger else MaterialTheme.colorScheme.onSurface,
        )
        if (detail.isNotBlank()) {
            Text(
                text = detail,
                fontSize = 11.5.sp,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (onHighlight != null || onFix != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (onHighlight != null) {
                    PreviewActionChip(DsRoundedIcons.Eye, stringResource(R.string.run_preview_diag_highlight), false, onClick = onHighlight)
                }
                if (onFix != null) {
                    PreviewActionChip(DsRoundedIcons.Send, stringResource(R.string.run_preview_fix_error), false, danger = danger, onClick = onFix)
                }
            }
        }
    }
}
