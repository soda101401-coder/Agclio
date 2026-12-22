package ai.antigem.ui.files

import ai.antigem.core.resources.R
import ai.antigem.data.files.*
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.ui.designsystem.*
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
private fun SelectionTopBarChrome(
    count: Int,
    onClear: () -> Unit,
    actions: @Composable RowScope.() -> Unit,
) {
    val reducedMotion = AgclioDesign.reducedMotion
    var previousCount by remember { mutableIntStateOf(count) }
    val direction = if (count >= previousCount) 1 else -1
    SideEffect { previousCount = count }
    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { entered = true }
    val navRotation by animateFloatAsState(
        targetValue = if (entered || reducedMotion) 0f else -90f,
        animationSpec = AppMotion.Springs.snappy(reducedMotion),
        label = "selection_close_rotation",
    )
    val pillFill = dsMaterialCardColor(dsGroupedCardColor())
    val pillBorder = BorderStroke(AgclioDesign.borders.hairline, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
    Box(Modifier.fillMaxWidth().defaultMinSize(minHeight = AgclioDesign.sizes.listRow).padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs)) {
        FileExplorerTopBarCircleButton(
            icon = DsRoundedIcons.Close,
            contentDescription = stringResource(R.string.file_explorer_clear_selection),
            onClick = onClear,
            modifier = Modifier.align(Alignment.CenterStart),
            iconModifier = Modifier.graphicsLayer { rotationZ = navRotation },
        )
        DsTopBarCapsuleSurface(
            color = pillFill, border = pillBorder, backdropBase = dsGroupedCardColor(),
            modifier = Modifier.align(Alignment.Center).padding(horizontal = 64.dp).animateContentSize(AppMotion.Springs.snappy(reducedMotion)),
        ) {
            DsRollingText(
                text = stringResource(R.string.file_explorer_selected, count.toString()),
                style = AgclioDesign.typography.pageTitle, color = MaterialTheme.colorScheme.onSurface, direction = direction,
                modifier = Modifier.padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs),
            )
        }
        Row(Modifier.align(Alignment.CenterEnd), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs), content = actions)
    }
}

/** Picking several files: what is selected and the button that picks them. */
@Composable
internal fun PickSelectionBar(
    count: Int,
    label: String,
    allSelected: Boolean,
    onClear: () -> Unit,
    onSelectAll: () -> Unit,
    onPick: () -> Unit
) {
    SelectionTopBarChrome(count = count, onClear = onClear) {
        DsIconButton(
            icon = if (allSelected) DsRoundedIcons.Deselect else DsRoundedIcons.SelectAll,
            label = stringResource(if (allSelected) R.string.file_explorer_clear_selection else R.string.file_explorer_select_all_files),
            onClick = onSelectAll,
            tint = MaterialTheme.colorScheme.onSurface
        )
        DsButton(
            text = "$label ($count)",
            onClick = onPick,
            enabled = count > 0,
            modifier = Modifier.padding(end = AgclioDesign.spacing.xs)
        )
    }
}

@Composable
internal fun SelectionBar(
    count: Int,
    allSelected: Boolean,
    scrolled: Boolean,
    onClear: () -> Unit,
    onSelectAll: () -> Unit
) {
    SelectionTopBarChrome(count = count, onClear = onClear) {
        DsIconButton(
            icon = if (allSelected) DsRoundedIcons.Deselect else DsRoundedIcons.SelectAll,
            label = stringResource(if (allSelected) R.string.file_explorer_clear_selection else R.string.claude_providers_page_select_all),
            onClick = onSelectAll,
            tint = MaterialTheme.colorScheme.onSurface
        )
    }
}

@Composable
internal fun SearchBar(
    query: String,
    folderName: String,
    deep: Boolean,
    active: Boolean,
    onQuery: (String) -> Unit,
    onBack: () -> Unit,
    onDeep: (Boolean) -> Unit,
    onSubmit: () -> Unit
) {
    val reducedMotion = AgclioDesign.reducedMotion
    val focus = remember { FocusRequester() }
    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(active) {
        if (active) {
            entered = true
            focus.requestFocus()
        }
    }
    val backRotation by animateFloatAsState(
        targetValue = if (entered || reducedMotion) 0f else 90f,
        animationSpec = AppMotion.Springs.snappy(reducedMotion),
        label = "search_back_rotation",
    )
    Column(Modifier.fillMaxWidth().animateContentSize(AppMotion.Springs.snappy(reducedMotion))) {
        Row(
            Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = AgclioDesign.sizes.listRow)
                .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
        ) {
            FileExplorerTopBarCircleButton(
                icon = DsRoundedIcons.Back,
                contentDescription = stringResource(R.string.file_explorer_close_search),
                onClick = onBack,
                iconModifier = Modifier.graphicsLayer { rotationZ = backRotation },
            )
            DsSearchField(
                value = query,
                onValueChange = onQuery,
                placeholder = stringResource(R.string.file_explorer_search_in, folderName.toString()),
                clearDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
                onSearch = onSubmit,
                enabled = active,
                floating = true,
                modifier = Modifier.weight(1f).focusRequester(focus)
            )
        }
        Box(Modifier.padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = 4.dp)) {
            DsAdaptiveSlidingSelector(
                options = listOf(
                    DsSegmentOption(false, stringResource(R.string.file_explorer_this_folder)),
                    DsSegmentOption(true, stringResource(R.string.file_explorer_all_subfolders)),
                ),
                selected = deep,
                onSelect = onDeep,
                size = DsSlidingSelectorSize.Compact,
            )
        }
    }
}

@Composable
internal fun ClipboardBar(
    count: Int,
    firstName: String,
    move: Boolean,
    enabled: Boolean,
    fromLabel: String? = null,
    collapseProgress: Float = 0f,
    onExpandDock: () -> Unit = {},
    onPaste: () -> Unit,
    onCancel: () -> Unit
) {
    val isDark = ai.antigem.theme.isAppInDarkTheme()
    val p = collapseProgress.coerceIn(0f, 1f)
    val barShape = RoundedCornerShape(AgclioDesign.radii.cardGroup + 6.dp * p)
    val barBase = dsGroupedCardColor()
    val barGlass = dsMaterialHasBackdrop()
    val barBackdropMod = if (barGlass) {
        Modifier.dsMaterialBackdrop(barShape, barBase, pressedScale = 1.01f)
    } else {
        Modifier.dsSubtleSpecularHighlight(barShape)
    }
    Surface(
        shape = barShape,
        color = if (barGlass) Color.Transparent else dsMaterialCardColor(barBase),
        border = dsFloatingControlBorder(),
        shadowElevation = AgclioDesign.elevation.flat,
        modifier = Modifier
            .padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = 6.dp)
            .fillMaxWidth(1f - 0.28f * p)
            .dsFloatingControlElevation(shape = barShape, isDark = isDark)
            .then(barBackdropMod)
            .dsSurfaceInnerRim(shape = barShape, tier = DsSurfaceRimTier.FLOATING)
            .clickable(enabled = p > 0.25f) { onExpandDock() }
    ) {
        Row(
            Modifier.padding(
                start = 14.dp,
                end = 10.dp,
                top = (10f - 2f * p).dp,
                bottom = (10f - 2f * p).dp
            ),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(if (move) DsRoundedIcons.Cut else DsRoundedIcons.Copy, null, tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    "${if (move) "移动" else "复制"} ${if (count == 1) "「$firstName」" else "$count 项"}",
                    fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.MiddleEllipsis
                )
                if (p < 0.7f) {
                    Text(
                        if (fromLabel != null) stringResource(R.string.file_explorer_open_the_destination_then_paste, (fromLabel.replaceFirstChar { it.uppercase() }).toString()) else stringResource(R.string.file_explorer_open_the_destination_then_paste_2),
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = (1f - p * 1.6f).coerceIn(0f, 1f)),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            if (p < 0.65f) {
                DsButton(
                    text = stringResource(R.string.accounts_ui_cancel),
                    onClick = onCancel,
                    kind = DsButtonKind.TEXT,
                    size = ai.antigem.ui.designsystem.DsButtonSize.COMPACT
                )
                Spacer(Modifier.width(AgclioDesign.spacing.xs))
            }
            DsButton(
                text = stringResource(R.string.paste_text),
                leadingIcon = DsRoundedIcons.Paste,
                kind = DsButtonKind.PRIMARY,
                size = ai.antigem.ui.designsystem.DsButtonSize.COMPACT,
                enabled = enabled,
                onClick = onPaste
            )
        }
    }
}

@Composable
internal fun ConfirmFolderBar(
    folderName: String,
    path: String,
    label: String,
    storageHint: String? = null,
    enabled: Boolean,
    onConfirm: () -> Unit
) {
    val subtitle = if (!storageHint.isNullOrBlank()) "$path · $storageHint" else path
    DsCard(
        borderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
        cornerRadius = AgclioDesign.radii.cardGroup,
        contentPadding = PaddingValues(0.dp),
        flat = true,
        modifier = Modifier.padding(
            horizontal = AgclioDesign.spacing.screenHorizontal,
            vertical = AgclioDesign.spacing.sm
        )
    ) {
        Row(
            modifier = Modifier.padding(start = 14.dp, end = 10.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            ExplorerFolderIcon(24.dp)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    folderName,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    subtitle,
                    fontSize = 11.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis
                )
            }
            Spacer(Modifier.width(10.dp))
            DsPrimaryPillButton(
                text = label,
                leadingIcon = DsRoundedIcons.Check,
                enabled = enabled,
                onClick = onConfirm
            )
        }
    }
}

@Composable
internal fun SaveBar(name: String, folderName: String, onName: (String) -> Unit, enabled: Boolean, onSave: () -> Unit) {
    Box(Modifier.fillMaxWidth().background(dsGroupedCardColor())) {
        Column {
            DsHairlineDivider()
            Column(Modifier.padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = 10.dp)) {
                Text(stringResource(R.string.file_explorer_save_in, folderName.toString()), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    DsTextField(
                        value = name,
                        onValueChange = onName,
                        singleLine = true,
                        placeholder = stringResource(R.string.file_explorer_file_name),
                        leadingIcon = { Icon(DsRoundedIcons.File, null) },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { if (enabled) onSave() }),
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(10.dp))
                    DsButton(
                        text = stringResource(R.string.claude_providers_page_save),
                        onClick = onSave,
                        enabled = enabled,
                        leadingIcon = DsRoundedIcons.Save
                    )
                }
            }
        }
    }
}

/** The two tabs while the bridge is on another machine: its files, and this phone's. */
