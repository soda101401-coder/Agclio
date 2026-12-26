package ai.antigem.ui.run

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.core.resources.R
import ai.antigem.data.run.RunEntry
import ai.antigem.data.run.RunManager
import ai.antigem.data.run.RunPanel
import ai.antigem.data.run.RunStatus
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.designsystem.DsSurfaceRimTier
import ai.antigem.ui.designsystem.dsFloatingControlElevation
import ai.antigem.ui.designsystem.dsSurfaceInnerRim
import ai.antigem.ui.designsystem.DsActivityIndicator
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

// ---------------------------------------------------------------- runs

@Composable
internal fun RunsView(
    runs: List<RunEntry>,
    isVisible: Boolean,
    selected: RunEntry?,
    onSelect: (String) -> Unit,
    onRestart: (String) -> Unit,
    onOpenPreview: (RunEntry, String) -> Unit,
    onSendToChat: (RunEntry) -> Unit,
    onBackToCommands: () -> Unit
) {
    var runToStopAndClose by remember { mutableStateOf<RunEntry?>(null) }
    DsMorphingContent(
        targetState = selected == null,
        modifier = Modifier.fillMaxSize(),
        label = "runs_view_state"
    ) { isEmpty ->
        if (isEmpty || selected == null) {
            Box(Modifier.fillMaxSize().navigationBarsPadding(), contentAlignment = Alignment.Center) {
                DsEmptyState(
                    icon = DsRoundedIcons.Terminal,
                    title = stringResource(R.string.run_screen_nothing_running),
                    actionLabel = stringResource(R.string.run_screen_show_commands),
                    onAction = onBackToCommands
                )
            }
        } else {
            Column(Modifier.fillMaxSize()) {
        // one tab per run (Metro and a build side by side)
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            runs.forEach { run ->
                val isSel = run.id == selected.id
                val chipShape = RoundedCornerShape(AgclioDesign.radii.md)
                Box(
                    modifier = Modifier
                        .clip(chipShape)
                        .background(if (isSel) dsSoftSelectedFill() else dsGroupedCardColor())
                        .border(
                            width = if (isSel) 1.dp else AgclioDesign.borders.hairline,
                            color = if (isSel) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.22f) else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                            shape = chipShape
                        )
                        .clickable { onSelect(run.id) }
                ) {
                    Row(Modifier.padding(start = 10.dp, end = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                        StatusDot(run.status, Modifier.size(14.dp))
                        Spacer(Modifier.width(7.dp))
                        Text(
                            run.name,
                            fontSize = 12.5.sp,
                            fontWeight = if (isSel) FontWeight.SemiBold else FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.widthIn(max = 160.dp)
                        )
                        DsIconButton(
                            icon = DsRoundedIcons.Close,
                            label = if (run.status == RunStatus.RUNNING) stringResource(R.string.run_screen_stop_and_close) else stringResource(R.string.accounts_ui_close),
                            onClick = { if (run.status == RunStatus.RUNNING) runToStopAndClose = run else RunManager.remove(run.id) },
                            modifier = Modifier.size(30.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            iconSize = 15.dp
                        )
                    }
                }
            }
        }

        // the selected run: what, where, how it went
        Row(
            Modifier.fillMaxWidth().background(dsGroupedCardColor()).padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(selected.command.lineSequence().lastOrNull { it.isNotBlank() && !it.startsWith("export ") } ?: selected.command,
                    fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                DsStatusPill(
                    label = statusLine(selected, isVisible),
                    dotColor = statusColor(selected.status)
                )
            }
            DsMorphingContent(
                targetState = selected.status,
                contentAlignment = Alignment.Center,
                label = "run_primary_action"
            ) { status ->
                when (status) {
                    RunStatus.RUNNING -> {
                        val stopShape = RoundedCornerShape(AgclioDesign.radii.pill)
                        Box(
                            modifier = Modifier
                                .padding(horizontal = 4.dp)
                                .clip(stopShape)
                                .background(AppColors.current.danger.copy(alpha = 0.14f))
                                .border(AgclioDesign.borders.hairline, AppColors.current.danger.copy(alpha = 0.35f), stopShape)
                                .clickable { RunManager.stop(selected.id) }
                        ) {
                            Row(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(DsRoundedIcons.Stop, null, tint = AppColors.current.danger, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(stringResource(R.string.chat_input_bar_stop), fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = AppColors.current.danger)
                            }
                        }
                    }
                    // Failed runs promote a dedicated full-width red banner below; avoid duplicating the Send icon here.
                    RunStatus.FAILED -> Spacer(Modifier.width(0.dp))
                    RunStatus.SUCCEEDED, RunStatus.STOPPED -> {
                        DsIconButton(
                            icon = DsRoundedIcons.Send,
                            label = stringResource(R.string.run_screen_send_output_to_chat),
                            onClick = { onSendToChat(selected) },
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            iconSize = 24.dp
                        )
                    }
                }
            }
            DsIconButton(
                icon = DsRoundedIcons.Refresh,
                label = stringResource(R.string.run_screen_run_again),
                onClick = { onRestart(selected.id) },
                tint = MaterialTheme.colorScheme.onSurface,
                iconSize = 24.dp
            )
        }
        var detectedUrl by remember(selected.id, selected.startedAt) { mutableStateOf<String?>(null) }
        LaunchedEffect(selected.id, selected.startedAt, selected.status, isVisible) {
            if (!isVisible) return@LaunchedEffect
            while (true) {
                detectedUrl = ai.antigem.data.webpreview.WebPreviewBridge
                    .extractDevUrls(RunManager.recentOutput(selected.id, 60))
                    .firstOrNull()
                if (selected.status != RunStatus.RUNNING) break
                delay(1500)
            }
        }
        DsExpandableContent(expanded = detectedUrl != null && selected.status == RunStatus.RUNNING) {
            detectedUrl?.let { url ->
                val shortHost = url.removePrefix("http://").removePrefix("https://").trimEnd('/')
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(dsSoftSelectedFill())
                        .clickable { onOpenPreview(selected, url) }
                ) {
                    Row(Modifier.padding(horizontal = 12.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(DsRoundedIcons.Globe, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            stringResource(R.string.run_preview_open_pill, shortHost),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        DsExpandableContent(expanded = selected.status == RunStatus.FAILED) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(AppColors.current.danger.copy(alpha = 0.12f))
                    .clickable { onSendToChat(selected) }
            ) {
                Row(Modifier.padding(horizontal = 12.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(DsRoundedIcons.Send, null, tint = AppColors.current.danger, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.run_screen_failed_send_the_output_to_the_chat), fontSize = 12.sp, color = AppColors.current.danger)
                }
            }
        }

        // the Terminal screen's own terminal (font size, cursor, colors, the two key rows); Enter after the end closes the tab
        Box(Modifier.weight(1f).fillMaxWidth()) {
            key(selected.id, selected.startedAt) {
                ai.antigem.ui.components.LocalTerminalContent(
                    onClose = { RunManager.remove(selected.id) },
                    customSession = selected.session,
                    isVisible = isVisible,
                    showFloatingPill = false,
                    showSessionHeader = false,
                    focusScreenMode = null,
                    showKeyboardOnOpen = false
                )
            }
        }
            }
        }
    }
    runToStopAndClose?.let { target ->
        DsConfirmDialog(
            title = stringResource(R.string.run_screen_stop_and_close),
            message = stringResource(R.string.run_screen_stop_and_close_message, target.name),
            confirmLabel = stringResource(R.string.run_screen_stop_and_close),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = {
                runToStopAndClose = null
                RunManager.remove(target.id)
            },
            onDismiss = { runToStopAndClose = null }
        )
    }
}

@Composable
private fun StatusDot(status: RunStatus, modifier: Modifier = Modifier) {
    when (status) {
        RunStatus.RUNNING -> if (AgclioDesign.reducedMotion) {
            Icon(DsRoundedIcons.Play, stringResource(R.string.run_screen_runs),
                tint = DsRoundedIcons.foreground(), modifier = modifier)
        } else {
            DsActivityIndicator(modifier, color = DsRoundedIcons.foreground())
        }
        RunStatus.SUCCEEDED -> Icon(DsRoundedIcons.Success, stringResource(R.string.browser_screen_done), tint = AppColors.current.success, modifier = modifier)
        RunStatus.FAILED -> Icon(DsRoundedIcons.Error, stringResource(R.string.agent_tool_call_card_failed), tint = AppColors.current.danger, modifier = modifier)
        RunStatus.STOPPED -> Icon(DsRoundedIcons.Stop, stringResource(R.string.run_screen_stopped), tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = modifier)
    }
}

@Composable
private fun statusLine(run: RunEntry, isVisible: Boolean): String {
    var now by remember(run.id, run.startedAt) { mutableLongStateOf(System.currentTimeMillis()) }
    if (isVisible && run.status == RunStatus.RUNNING) {
        LaunchedEffect(run.id, run.startedAt) { while (true) { now = System.currentTimeMillis(); delay(1000) } }
    }
    val took = duration(((run.finishedAt ?: now) - run.startedAt).coerceAtLeast(0))
    val where = shortPath(run.folder)
    return when (run.status) {
        RunStatus.RUNNING -> stringResource(R.string.run_screen_status_running, took, where)
        RunStatus.SUCCEEDED -> stringResource(R.string.run_screen_status_succeeded, took, where)
        RunStatus.FAILED -> run.exitCode?.let { code ->
            stringResource(R.string.run_screen_status_failed_with_exit, took, code, where)
        } ?: stringResource(R.string.run_screen_status_failed, took, where)
        RunStatus.STOPPED -> stringResource(R.string.run_screen_status_stopped, took, where)
    }
}

@Composable
private fun statusColor(status: RunStatus): Color = when (status) {
    RunStatus.RUNNING -> DsRoundedIcons.foreground()
    RunStatus.SUCCEEDED -> AppColors.current.success
    RunStatus.FAILED -> AppColors.current.danger
    RunStatus.STOPPED -> MaterialTheme.colorScheme.onSurfaceVariant
}

// ---------------------------------------------------------------- bubble

/** Shown while the panel is hidden: a spinner while something runs, then ✓ / ✗ until the result is looked at. */
@Composable
internal fun RunBubble(runs: List<RunEntry>, seen: Set<String>) {
    val density = LocalDensity.current
    var offset by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
    var latestRunning: RunEntry? = null
    val running = runs.count { run ->
        (run.status == RunStatus.RUNNING).also { if (it) latestRunning = run }
    }
    val target = latestRunning ?: runs.lastOrNull { RunPanel.key(it) !in seen } ?: runs.lastOrNull()
    val failed = running == 0 && runs.any { it.status == RunStatus.FAILED && RunPanel.key(it) !in seen }
    val stopped = target?.status == RunStatus.STOPPED
    val ring = when {
        running > 0 -> DsRoundedIcons.foreground()
        failed -> AppColors.current.danger
        stopped -> statusColor(RunStatus.STOPPED)
        else -> AppColors.current.success
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val layoutDirection = LocalLayoutDirection.current
        val safeInsets = WindowInsets.safeDrawing
        val sizePx = with(density) { 56.dp.toPx() }
        val followsLtr = layoutDirection == LayoutDirection.Ltr
        val leftInsetPx = safeInsets.getLeft(density, layoutDirection).toFloat()
        val rightInsetPx = safeInsets.getRight(density, layoutDirection).toFloat()
        val minX = if (followsLtr) leftInsetPx else rightInsetPx
        val trailingInsetPx = if (followsLtr) rightInsetPx else leftInsetPx
        val maxX = (constraints.maxWidth - sizePx - trailingInsetPx).coerceAtLeast(minX)
        val minY = safeInsets.getTop(density).toFloat()
        val maxY = (constraints.maxHeight - sizePx - safeInsets.getBottom(density)).coerceAtLeast(minY)
        val startX = (minX + with(density) { 12.dp.toPx() }).coerceIn(minX, maxX)
        val startY = (constraints.maxHeight * 0.62f).coerceIn(minY, maxY)
        // Modifier.offset is start-relative; pointer deltas are physical.
        val currentXDirection by rememberUpdatedState(if (followsLtr) 1f else -1f)
        val currentMinOffsetX by rememberUpdatedState(minX - startX)
        val currentMaxOffsetX by rememberUpdatedState(maxX - startX)
        val currentMinOffsetY by rememberUpdatedState(minY - startY)
        val currentMaxOffsetY by rememberUpdatedState(maxY - startY)
        Box(
            Modifier
                .offset { IntOffset((startX + offset.x).coerceIn(minX, maxX).roundToInt(), (startY + offset.y).coerceIn(minY, maxY).roundToInt()) }
                .size(56.dp)
                .pointerInput(Unit) {
                    detectDragGestures { change, drag ->
                        change.consume()
                        offset = androidx.compose.ui.geometry.Offset(
                            x = (offset.x + drag.x * currentXDirection).coerceIn(currentMinOffsetX, currentMaxOffsetX),
                            y = (offset.y + drag.y).coerceIn(currentMinOffsetY, currentMaxOffsetY)
                        )
                    }
                }
        ) {
            val isDark = isAppInDarkTheme()
            Surface(
                onClick = { RunPanel.show(target?.id) },
                shape = CircleShape,
                color = dsGroupedCardColor(),
                border = BorderStroke(AgclioDesign.borders.strong, ring.copy(alpha = 0.85f)),
                shadowElevation = 0.dp,
                modifier = Modifier
                    .fillMaxSize()
                    .dsFloatingControlElevation(shape = CircleShape, isDark = isDark)
                    .dsSurfaceInnerRim(shape = CircleShape, tier = DsSurfaceRimTier.FLOATING)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    when {
                        running > 0 -> {
                            if (!AgclioDesign.reducedMotion) {
                                DsActivityIndicator(Modifier.size(36.dp), color = ring)
                            }
                            Icon(DsRoundedIcons.Play, stringResource(R.string.run_screen_runs), tint = ring, modifier = Modifier.size(22.dp))
                        }
                        failed -> Icon(DsRoundedIcons.Close, stringResource(R.string.run_screen_a_run_failed), tint = AppColors.current.danger, modifier = Modifier.size(26.dp))
                        stopped -> StatusDot(RunStatus.STOPPED, Modifier.size(26.dp))
                        else -> Icon(DsRoundedIcons.Check, stringResource(R.string.run_screen_runs_finished), tint = AppColors.current.success, modifier = Modifier.size(26.dp))
                    }
                }
            }
            if (running > 1) {
                Box(
                    Modifier.align(Alignment.TopEnd).size(20.dp).clip(CircleShape).background(MaterialTheme.colorScheme.onSurface),
                    contentAlignment = Alignment.Center
                ) { Text("$running", style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.surface) }
            }
        }
    }
}

// ---------------------------------------------------------------- helpers

internal fun shortPath(path: String): String =
    path.replace(Regex("^/data/(data|user/0)/[^/]+/files/home"), "~")

@Composable
private fun duration(ms: Long): String {
    val s = ms / 1000
    return when {
        s < 60 -> stringResource(R.string.run_screen_elapsed_seconds, s)
        s < 3600 -> stringResource(R.string.run_screen_elapsed_minutes_seconds, s / 60, s % 60)
        else -> stringResource(R.string.run_screen_elapsed_hours_minutes, s / 3600, (s % 3600) / 60)
    }
}

/** What "Send to chat" puts in the message box: what ran, where, how it ended, and the end of its output. */
internal fun chatText(run: RunEntry, output: String): String {
    val how = when (run.status) {
        RunStatus.FAILED -> "failed" + (run.exitCode?.let { " (exit code $it)" } ?: "")
        RunStatus.SUCCEEDED -> "finished (exit code 0)"
        RunStatus.STOPPED -> "was stopped"
        RunStatus.RUNNING -> "is still running"
    }
    val fence = if (output.contains("```")) "````" else "```"
    return buildString {
        append("The command \"${run.name}\" $how in ${shortPath(run.folder).ifBlank { "the home folder" }}.\n\n")
        append(fence).append("text\n")
        append("$ ").append(run.command.trim()).append("\n")
        // the run's own "▶ command" header line repeats the line above
        append(output.trim().lines().dropWhile { it.trimStart().startsWith("▶ ") }.joinToString("\n").trim())
        append("\n").append(fence).append("\n")
    }
}
