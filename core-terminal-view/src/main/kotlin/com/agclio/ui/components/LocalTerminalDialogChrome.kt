package com.agclio.ui.components

import androidx.compose.ui.semantics.Role
import com.agclio.core.resources.R
import com.agclio.data.local.AndroidHostRuntime
import com.agclio.data.local.LinuxEnvironmentManager
import com.agclio.data.local.LinuxExecPolicy
import com.agclio.data.local.LinuxExecutor
import com.agclio.data.local.LinuxTerminalRuntime
import com.agclio.data.local.LocalEnvironmentManager
import com.agclio.data.local.LocalPtySession
import com.agclio.data.local.LocalTerminalManager
import com.agclio.data.local.TerminalCommandPhase
import kotlinx.coroutines.delay
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppColors
import com.agclio.ui.designsystem.DsActionItem
import com.agclio.ui.designsystem.DsActivityIndicator
import com.agclio.ui.designsystem.DsAnchoredPopup
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.theme.isAppInDarkTheme
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSurfaceRimTier
import com.agclio.ui.designsystem.dsElasticPress
import com.agclio.ui.designsystem.dsFloatingControlElevation
import com.agclio.ui.designsystem.dsSurfaceInnerRim
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.dsStatusContentColor
import android.content.Context
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun LocalTerminalSessionHeader(
    activeSession: LocalPtySession,
    activeSessionTone: DsStatusTone,
    backgroundColor: Color,
    isMaximized: Boolean,
    onToggleMaximize: (() -> Unit)?,
    onDragDelta: ((Float) -> Unit)?,
    onRetry: (() -> Unit)?,
    onClose: () -> Unit
) {
    val activeTitle by activeSession.title.collectAsStateWithLifecycle()
    val currentOnDragDelta by rememberUpdatedState(onDragDelta)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(backgroundColor)
            .then(
                if (onDragDelta != null) {
                    Modifier.draggable(
                        state = rememberDraggableState { delta ->
                            currentOnDragDelta?.invoke(delta)
                        },
                        orientation = Orientation.Vertical
                    )
                } else Modifier
            )
    ) {
        Column(
            modifier = Modifier.fillMaxWidth()
        ) {
            // Small handle pill at the center of the header
            if (onDragDelta != null) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 5.dp, bottom = 2.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .width(36.dp)
                            .height(4.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(AppColors.current.terminalFg.copy(alpha = 0.35f))
                    )
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 38.dp)
                    .padding(start = 12.dp, end = 8.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(dsStatusContentColor(activeSessionTone))
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = activeTitle,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = AppColors.current.terminalFg,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )

                if (onToggleMaximize != null) {
                    DsIconButton(
                        icon = if (isMaximized) DsRoundedIcons.FullscreenExit else DsRoundedIcons.Fullscreen,
                        label = if (isMaximized) stringResource(R.string.local_terminal_dialog_minimize_restore) else stringResource(R.string.local_terminal_dialog_maximize),
                        onClick = onToggleMaximize,
                        modifier = Modifier.size(30.dp),
                        tint = com.agclio.theme.AppColors.current.terminalFg,
                        iconSize = 20.dp
                    )
                    Spacer(modifier = Modifier.width(2.dp))
                }

                if (onRetry != null) {
                    DsIconButton(
                        icon = DsRoundedIcons.Refresh,
                        label = stringResource(R.string.chat_screen_retry),
                        onClick = onRetry,
                        modifier = Modifier.size(30.dp),
                        tint = com.agclio.theme.AppColors.current.success,
                        iconSize = 18.dp
                    )
                    Spacer(modifier = Modifier.width(2.dp))
                }

                DsIconButton(
                    icon = DsRoundedIcons.Close,
                    label = stringResource(R.string.accounts_ui_close),
                    onClick = onClose,
                    modifier = Modifier.size(30.dp),
                    tint = com.agclio.theme.AppColors.current.terminalFg,
                    iconSize = 18.dp
                )
            }
        }
    }
    DsHairlineDivider(color = com.agclio.theme.AppColors.current.editorText.copy(alpha = 0.1f))
}

@Composable
internal fun LocalTerminalRecoveryStrip(
    hostStatus: String?,
    isExited: Boolean,
    customSession: LocalPtySession?,
    activeSession: LocalPtySession,
    context: Context
) {
    val terminalNotice = hostStatus ?: if (isExited) stringResource(R.string.local_terminal_dialog_session_ended) else null
    if (terminalNotice != null) {
        val noticeShape = RoundedCornerShape(10.dp)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 2.dp)
                .clip(noticeShape)
                .background(MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.92f), noticeShape)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = terminalNotice,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (customSession == null) {
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.14f), CircleShape)
                            .clickable(role = Role.Button) {
                                val deadId = activeSession.id
                                LocalTerminalManager.createNewSession(context)
                                if (isExited || hostStatus != null) {
                                    LocalTerminalManager.closeSession(deadId)
                                }
                            }
                    ) {
                        Text(
                            text = stringResource(R.string.local_terminal_dialog_recreate_session),
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun LocalTerminalFloatingTabPill(
    sessions: List<LocalPtySession>,
    activeSession: LocalPtySession,
    hostStatus: String?,
    terminalConnected: Boolean,
    isSyncingTmux: Boolean,
    dragOffsetXState: MutableFloatState,
    dragOffsetYState: MutableFloatState,
    onRequestCloseSession: (LocalPtySession) -> Unit,
    onPreviewRecentOutput: () -> Unit,
    onFindInOutput: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val configuration = LocalConfiguration.current
    var dragOffsetX by dragOffsetXState
    var dragOffsetY by dragOffsetYState
    val pillSizeRef = remember { androidx.compose.ui.node.Ref<IntSize>() }
    var isTabsMenuExpanded by remember { mutableStateOf(false) }
    var showAdvancedTerminals by remember { mutableStateOf(false) }
    val screenWidthPx by rememberUpdatedState(with(density) { configuration.screenWidthDp.dp.toPx() })
    val screenHeightPx by rememberUpdatedState(with(density) { configuration.screenHeightDp.dp.toPx() })
    val horizontalMarginPx by rememberUpdatedState(with(density) { 20.dp.toPx() })
    val verticalMarginPx by rememberUpdatedState(with(density) { 80.dp.toPx() })
    val maxX = 0f
    val minY = 0f
    fun currentMinX(): Float = -(screenWidthPx - (pillSizeRef.value?.width ?: 0) - horizontalMarginPx).coerceAtLeast(0f)
    fun currentMaxY(): Float = (screenHeightPx - (pillSizeRef.value?.height ?: 0) - verticalMarginPx).coerceAtLeast(0f)

    val pillShape = RoundedCornerShape(AgclioDesign.radii.lg)
    val isDark = isAppInDarkTheme()
    Box(
        modifier = modifier
            .statusBarsPadding()
            .displayCutoutPadding()
            .padding(top = 8.dp, end = 10.dp)
            .onSizeChanged { pillSizeRef.value = it }
            .offset { IntOffset(dragOffsetX.coerceIn(currentMinX(), maxX).roundToInt(), dragOffsetY.coerceIn(minY, currentMaxY()).roundToInt()) }
            .dsElasticPress(highlightShape = pillShape)
            .dsFloatingControlElevation(shape = pillShape, isDark = isDark)
            .clip(pillShape)
            .background(com.agclio.theme.AppColors.current.editorPanel.copy(alpha = 0.95f), pillShape)
            .dsSurfaceInnerRim(shape = pillShape, tier = DsSurfaceRimTier.FLOATING)
            .pointerInput(Unit) {
                detectDragGestures { change, dragAmount ->
                    change.consume()
                    dragOffsetX = (dragOffsetX + dragAmount.x).coerceIn(currentMinX(), maxX)
                    dragOffsetY = (dragOffsetY + dragAmount.y).coerceIn(minY, currentMaxY())
                }
            }
    ) {
        Row(
            modifier = Modifier.padding(start = 8.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Active Tab Name & Switcher Dropdown Anchor
            Box {
                val activeTitle by activeSession.title.collectAsStateWithLifecycle()
                val commandState by activeSession.commandState.collectAsStateWithLifecycle()
                var showTransientResult by remember(commandState) {
                    mutableStateOf(
                        commandState.phase == TerminalCommandPhase.SUCCEEDED ||
                            commandState.phase == TerminalCommandPhase.FAILED
                    )
                }
                LaunchedEffect(commandState) {
                    when (commandState.phase) {
                        TerminalCommandPhase.SUCCEEDED -> {
                            showTransientResult = true
                            delay(1600L)
                            showTransientResult = false
                        }
                        TerminalCommandPhase.FAILED -> {
                            showTransientResult = true
                            delay(3200L)
                            showTransientResult = false
                        }
                        else -> showTransientResult = false
                    }
                }
                val tabSwitchShape = RoundedCornerShape(12.dp)
                Row(
                    modifier = Modifier
                        .dsElasticPress(highlightShape = tabSwitchShape)
                        .clip(tabSwitchShape)
                        .clickable { isTabsMenuExpanded = true }
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Text(
                        text = if (hostStatus == null) activeTitle else "$activeTitle · ${hostStatus.orEmpty()}",
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = AppColors.current.terminalFg
                    )
                    if (hostStatus == null && !isSyncingTmux) {
                        when {
                            commandState.phase == TerminalCommandPhase.RUNNING -> {
                                DsActivityIndicator(
                                    modifier = Modifier.size(11.dp),
                                    color = AppColors.current.primary,
                                    strokeWidth = 1.5.dp
                                )
                                Text(
                                    text = stringResource(R.string.local_terminal_state_running),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = AppColors.current.primary,
                                    maxLines = 1
                                )
                            }
                            showTransientResult && commandState.phase == TerminalCommandPhase.SUCCEEDED -> {
                                Icon(
                                    imageVector = DsRoundedIcons.Check,
                                    contentDescription = null,
                                    tint = AppColors.current.success,
                                    modifier = Modifier.size(13.dp)
                                )
                            }
                            showTransientResult && commandState.phase == TerminalCommandPhase.FAILED -> {
                                Icon(
                                    imageVector = DsRoundedIcons.Close,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(12.dp)
                                )
                                Text(
                                    text = "${commandState.exitCode ?: 1}",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.error,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                    Icon(
                        imageVector = DsRoundedIcons.Down,
                        contentDescription = stringResource(R.string.local_terminal_dialog_switch_tab),
                        tint = com.agclio.theme.AppColors.current.terminalFg,
                        modifier = Modifier.size(16.dp)
                    )
                }

                // Floating Sessions Dropdown Menu
                DsAnchoredPopup(
                    expanded = isTabsMenuExpanded,
                    onDismissRequest = { isTabsMenuExpanded = false },
                    onClosed = {
                        if (!isTabsMenuExpanded) showAdvancedTerminals = false
                    },
                    focusable = false,
                    fitContent = true,
                    maxMenuWidth = 260.dp
                ) {
                    sessions.forEach { sess ->
                        val isSelected = sess.id == activeSession.id
                        val sessExited by sess.isExited.collectAsStateWithLifecycle()
                        val sessTitle by sess.title.collectAsStateWithLifecycle()
                        val sessExitCode by sess.exitCode.collectAsStateWithLifecycle()
                        val sessDetail by sess.hostStatus.collectAsStateWithLifecycle()
                        val sessTone = terminalSessionTone(sessExited, sessExitCode, sess.serviceOwned, terminalConnected, sessDetail != null)
                        DsActionItem(
                            text = { Text(sessTitle, fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal) },
                            leadingIcon = {
                                Box(
                                    Modifier.size(6.dp).clip(CircleShape)
                                        .background(dsStatusContentColor(sessTone))
                                )
                            },
                            trailingIcon = {
                                DsIconButton(
                                    icon = DsRoundedIcons.Close,
                                    label = stringResource(R.string.floating_terminal_inspector_close_tab),
                                    onClick = {
                                        onRequestCloseSession(sess)
                                        isTabsMenuExpanded = false
                                    },
                                    modifier = Modifier.size(32.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    iconSize = DsRoundedIcons.popoverSize
                                )
                            },
                            selected = isSelected,
                            showSelectedFill = true,
                            onClick = {
                                LocalTerminalManager.selectSession(sess.id)
                                isTabsMenuExpanded = false
                            }
                        )
                    }
                    DsHairlineDivider()

                    DsActionItem(
                        text = { Text(stringResource(R.string.terminal_excerpt_title)) },
                        leadingIcon = {
                            Icon(DsRoundedIcons.Copy, null, modifier = Modifier.size(DsRoundedIcons.popoverSize))
                        },
                        onClick = {
                            isTabsMenuExpanded = false
                            onPreviewRecentOutput()
                        }
                    )
                    DsActionItem(
                        text = { Text(stringResource(R.string.terminal_find_title)) },
                        leadingIcon = {
                            Icon(DsRoundedIcons.Search, null, modifier = Modifier.size(DsRoundedIcons.popoverSize))
                        },
                        onClick = {
                            isTabsMenuExpanded = false
                            onFindInOutput()
                        }
                    )

                    DsHairlineDivider()

                    val independent = LinuxTerminalRuntime.entries.filter { LinuxEnvironmentManager.installed(context, it) }
                    val policies = LinuxExecPolicy.selectable.filter { LinuxEnvironmentManager.canExecute(context, it) }
                    val hasIndependent = independent.isNotEmpty() && policies.isNotEmpty()
                    val hasTermux = LocalEnvironmentManager.isTermuxInstalled(context)
                    val hasAndroidShell = AndroidHostRuntime.available()


                    if (hasIndependent) {
                        independent.forEach { distro ->
                            DsActionItem(
                                text = { Text(distro.title) },
                                onClick = {
                                    isTabsMenuExpanded = false
                                    LocalTerminalManager.openDefaultLinuxTerminal(context, distro)
                                }
                            )
                        }
                    } else if (hasTermux) {
                        DsActionItem(
                            text = { Text("Termux") },
                            onClick = {
                                isTabsMenuExpanded = false
                                LocalTerminalManager.openTermuxTerminal(context)
                            }
                        )
                    }

                    val hasExtraOptions = hasIndependent || hasAndroidShell
                    if (hasExtraOptions) {
                        DsActionItem(
                            text = {
                                Text(stringResource(
                                    if (showAdvancedTerminals) R.string.local_terminal_dialog_fewer_environments
                                    else R.string.local_terminal_dialog_more_environments
                                ))
                            },
                            onClick = { showAdvancedTerminals = !showAdvancedTerminals }
                        )
                        if (showAdvancedTerminals) {
                            if (hasIndependent && hasTermux) {
                                DsActionItem(
                                    text = { Text("Termux") },
                                    onClick = {
                                        isTabsMenuExpanded = false
                                        LocalTerminalManager.openTermuxTerminal(context)
                                    }
                                )
                            }
                            if (hasAndroidShell) {
                                DsActionItem(
                                    text = { Text("Android · Shell") },
                                    onClick = {
                                        isTabsMenuExpanded = false
                                        LocalTerminalManager.openAndroidTerminal(context)
                                    }
                                )
                            }
                            if (hasIndependent) independent.forEach { distro ->
                                policies.forEach { policy ->
                                    val executorName = when (policy) {
                                        LinuxExecPolicy.AGCLIO_RT -> LinuxExecutor.AGCLIO_RT.title
                                        LinuxExecPolicy.DEFAULT, LinuxExecPolicy.BURROW -> error("Retired executor")
                                        LinuxExecPolicy.ROOT -> LinuxExecutor.ROOT.title
                                    }
                                    DsActionItem(
                                        text = { Text("${distro.title} · $executorName") },
                                        onClick = {
                                            isTabsMenuExpanded = false
                                            LocalTerminalManager.openStandaloneLinuxTerminal(context, distro, policy)
                                        }
                                    )
                                    if (AndroidHostRuntime.rustAvailable(context)) {
                                        DsActionItem(
                                            text = {
                                                Text(stringResource(
                                                    R.string.local_terminal_dialog_persistent_environment, distro.title, executorName
                                                ))
                                            },
                                            onClick = {
                                                isTabsMenuExpanded = false
                                                LocalTerminalManager.openPersistentLinuxTerminal(context, distro, policy)
                                            }
                                        )
                                    }
                                }
                            }

                        }
                    }
                    DsHairlineDivider()

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .combinedClickable(
                                enabled = !isSyncingTmux,
                                onClick = {
                                    LocalTerminalManager.createNewSession(context)
                                    isTabsMenuExpanded = false
                                },
                                onLongClick = {
                                    LocalTerminalManager.createNewSession(context, forceShell = "bash")
                                    isTabsMenuExpanded = false
                                }
                            )
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = DsRoundedIcons.Add,
                                contentDescription = stringResource(R.string.browser_screen_new_tab),
                                tint = if (!isSyncingTmux) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                                modifier = Modifier.size(DsRoundedIcons.popoverSize)
                            )
                            Spacer(modifier = Modifier.width(AgclioDesign.spacing.sm))
                            Column {
                                Text(
                                    text = stringResource(R.string.floating_terminal_inspector_new_session),
                                    color = if (!isSyncingTmux) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                                    style = AgclioDesign.typography.rowTitle
                                )
                                Text(
                                    text = stringResource(R.string.local_terminal_dialog_long_press_to_force_bash_shell),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    style = AgclioDesign.typography.rowSubtitle
                                )
                            }
                        }
                    }
                }
            }

            if (isSyncingTmux && AgclioDesign.reducedMotion) {
                Icon(DsRoundedIcons.Refresh, contentDescription = stringResource(R.string.agent_sheet_ui_refresh),
                    tint = AppColors.current.terminalFg, modifier = Modifier.size(DsRoundedIcons.messageSize))
            } else if (isSyncingTmux) {
                DsActivityIndicator(
                    modifier = Modifier
                        .padding(horizontal = 4.dp)
                        .size(12.dp),
                    color = AppColors.current.primary,
                    strokeWidth = 1.5.dp
                )
            }

            Spacer(modifier = Modifier.width(2.dp))

            // Close / Hide Button
            DsIconButton(
                icon = DsRoundedIcons.Close,
                label = stringResource(R.string.accounts_ui_close),
                onClick = onClose,
                modifier = Modifier.size(24.dp),
                tint = com.agclio.theme.AppColors.current.terminalFg,
                iconSize = 14.dp
            )
        }
    }
}

@Composable
internal fun LocalTerminalCloseSessionDialog(
    sessionToClose: LocalPtySession?,
    onDismiss: () -> Unit,
    onConfirmClose: (LocalPtySession) -> Unit
) {
    if (sessionToClose != null) {
        val targetSession = sessionToClose
        val sessTitle by targetSession.title.collectAsStateWithLifecycle()
        com.agclio.ui.designsystem.DsConfirmDialog(
            title = stringResource(R.string.local_terminal_dialog_close_tab),
            message = stringResource(R.string.local_terminal_dialog_are_you_sure_you_want_to_close, sessTitle.toString()),
            confirmLabel = stringResource(R.string.floating_terminal_inspector_close_tab),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = {
                onConfirmClose(targetSession)
            },
            onDismiss = onDismiss
        )
    }
}
