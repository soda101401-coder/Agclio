package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.isJellyPopupMotionEnabled
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsTopBarIconButton
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsRollingText
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsJellySearchBarHost
import ai.antigem.ui.designsystem.DsSearchField
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsTopBarSelector
import ai.antigem.ui.designsystem.DsTopBarActionCapsule
import ai.antigem.ui.designsystem.DsTopBarCapsuleAction
import ai.antigem.ui.designsystem.DsTopBarCapsuleSurface
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsMaterialCardColor
import androidx.compose.foundation.BorderStroke
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Shared reader chrome only; each host retains its own content, selection and navigation. */
@Composable
fun TextReaderHeader(
    title: String,
    source: Boolean,
    onSourceChange: (Boolean) -> Unit,
    renderedLabel: String,
    copyLabel: String,
    onBack: () -> Unit,
    onCopy: () -> Unit,
    subtitle: String? = null,
    onEdit: (() -> Unit)? = null,
    searchQuery: String? = null,
    onSearchQueryChange: ((String) -> Unit)? = null,
    searchMatchIndex: Int = 0,
    searchMatchCount: Int = 0,
    onPrevMatch: (() -> Unit)? = null,
    onNextMatch: (() -> Unit)? = null,
    showSourceToggle: Boolean = true,
) {
    val reducedMotion = AgclioDesign.reducedMotion
    var searching by remember { mutableStateOf(!searchQuery.isNullOrEmpty()) }
    var previousMatchIndex by remember { mutableIntStateOf(searchMatchIndex) }
    val matchDirection = if (searchMatchIndex >= previousMatchIndex) 1 else -1
    SideEffect { previousMatchIndex = searchMatchIndex }

    Column(
        modifier = Modifier.fillMaxWidth()
    ) {
        if (onSearchQueryChange != null) {
            if (isJellyPopupMotionEnabled()) {
                val focusRequester = remember { FocusRequester() }
                DsJellySearchBarHost(
                    expanded = searching,
                    triggerOnEnd = false,
                    actionSlotSize = AgclioDesign.sizes.topBarCircleButton,
                    gap = AgclioDesign.spacing.sm,
                    expandedRowPadding = PaddingValues(
                        horizontal = AgclioDesign.spacing.md,
                        vertical = AgclioDesign.spacing.sm,
                    ),
                    collapsedContent = {
                        TextReaderTopRow(
                            title = title,
                            subtitle = subtitle,
                            copyLabel = copyLabel,
                            onBack = onBack,
                            onCopy = onCopy,
                            onEdit = onEdit,
                            onSearch = { searching = true },
                        )
                    },
                    expandedField = { fieldModifier ->
                        LaunchedEffect(searching) {
                            if (searching) focusRequester.requestFocus()
                        }
                        DsSearchField(
                            value = searchQuery.orEmpty(),
                            onValueChange = onSearchQueryChange,
                            placeholder = stringResource(R.string.browser_screen_search),
                            clearDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
                            onSearch = { onNextMatch?.invoke() },
                            enabled = searching,
                            floating = true,
                            modifier = fieldModifier.focusRequester(focusRequester),
                        )
                    },
                    expandedAction = {
                        DsTopBarIconButton(
                            icon = DsRoundedIcons.Back,
                            contentDescription = stringResource(R.string.accounts_ui_close),
                            onClick = {
                                searching = false
                                onSearchQueryChange("")
                            },
                        )
                    },
                )
            } else {
                DsMorphingContent(
                    targetState = searching,
                    direction = { from, to -> if (to && !from) 1 else if (!to && from) -1 else 0 },
                    modifier = Modifier.fillMaxWidth(),
                    label = "text_reader_search_bar",
                ) { isSearching ->
                    if (isSearching) {
                        val focusRequester = remember { FocusRequester() }
                        LaunchedEffect(Unit) { focusRequester.requestFocus() }
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.sm),
                            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            DsTopBarIconButton(
                                icon = DsRoundedIcons.Back,
                                contentDescription = stringResource(R.string.accounts_ui_close),
                                onClick = {
                                    searching = false
                                    onSearchQueryChange("")
                                },
                            )
                            DsSearchField(
                                value = searchQuery.orEmpty(),
                                onValueChange = onSearchQueryChange,
                                placeholder = stringResource(R.string.browser_screen_search),
                                clearDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
                                onSearch = { onNextMatch?.invoke() },
                                floating = true,
                                modifier = Modifier
                                    .weight(1f)
                                    .focusRequester(focusRequester),
                            )
                        }
                    } else {
                        TextReaderTopRow(
                            title = title,
                            subtitle = subtitle,
                            copyLabel = copyLabel,
                            onBack = onBack,
                            onCopy = onCopy,
                            onEdit = onEdit,
                            onSearch = { searching = true },
                        )
                    }
                }
            }
            AnimatedVisibility(
                visible = searching && !searchQuery.isNullOrEmpty(),
                enter = AppMotion.Transitions.selectionEnter(reducedMotion),
                exit = AppMotion.Transitions.selectionExit(reducedMotion),
            ) {
                val counterText = if (searchMatchCount > 0) {
                    "${(searchMatchIndex + 1).coerceIn(1, searchMatchCount)} / $searchMatchCount"
                } else {
                    "0 / 0"
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .imePadding()
                        .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs),
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DsRollingText(
                        text = counterText,
                        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        direction = matchDirection,
                        modifier = Modifier.weight(1f),
                    )
                    if (onPrevMatch != null) {
                        DsIconButton(
                            icon = DsRoundedIcons.Up,
                            label = stringResource(R.string.agclio_artifact_previous),
                            onClick = onPrevMatch,
                            enabled = searchMatchCount > 0,
                        )
                    }
                    if (onNextMatch != null) {
                        DsIconButton(
                            icon = DsRoundedIcons.Down,
                            label = stringResource(R.string.agclio_artifact_next),
                            onClick = onNextMatch,
                            enabled = searchMatchCount > 0,
                        )
                    }
                }
            }
        } else {
            TextReaderTopRow(
                title = title,
                subtitle = subtitle,
                copyLabel = copyLabel,
                onBack = onBack,
                onCopy = onCopy,
                onEdit = onEdit,
                onSearch = null,
            )
        }
        if (showSourceToggle) {
            Box(
                Modifier.fillMaxWidth().padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs),
                contentAlignment = Alignment.Center
            ) {
                DsTopBarSelector(
                    options = listOf(
                        DsSegmentOption(false, renderedLabel),
                        DsSegmentOption(true, stringResource(R.string.agclio_reader_source))
                    ),
                    selected = source,
                    onSelect = onSourceChange
                )
            }
        }
    }
}

@Composable
private fun TextReaderTopRow(
    title: String,
    subtitle: String?,
    copyLabel: String,
    onBack: () -> Unit,
    onCopy: () -> Unit,
    onEdit: (() -> Unit)?,
    onSearch: (() -> Unit)?,
) {
    val pillFill = dsMaterialCardColor(dsGroupedCardColor())
    val pillBorder = BorderStroke(
        AgclioDesign.borders.hairline,
        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
    )
    Row(
        Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = AgclioDesign.sizes.listRow)
            .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs),
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
        verticalAlignment = Alignment.CenterVertically
    ) {
        DsCircleIconButton(
            icon = DsRoundedIcons.Back,
            contentDescription = stringResource(R.string.accounts_ui_close),
            onClick = onBack,
            size = AgclioDesign.sizes.topBarCircleButton,
            containerColor = dsGroupedCardColor(),
            border = pillBorder,
            separatedSurface = true,
        )
        DsTopBarCapsuleSurface(
            color = pillFill,
            border = pillBorder,
            backdropBase = dsGroupedCardColor(),
            modifier = Modifier
                .weight(1f)
                .height(AgclioDesign.sizes.topBarCircleButton)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = AgclioDesign.spacing.md),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    title,
                    style = AgclioDesign.typography.pageTitle,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (!subtitle.isNullOrBlank()) {
                    DsRollingText(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
        }
        val searchDesc = stringResource(R.string.browser_screen_search)
        val editDesc = stringResource(R.string.file_link_handler_edit_in_ide)
        DsTopBarActionCapsule(
            actions = buildList {
                if (onSearch != null) {
                    add(DsTopBarCapsuleAction(DsRoundedIcons.Search, searchDesc, onSearch))
                }
                add(DsTopBarCapsuleAction(DsRoundedIcons.Copy, copyLabel, onCopy))
                if (onEdit != null) {
                    add(DsTopBarCapsuleAction(DsRoundedIcons.Edit, editDesc, onEdit))
                }
            }
        )
    }
}
