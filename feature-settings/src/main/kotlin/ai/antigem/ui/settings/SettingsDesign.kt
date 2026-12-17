package ai.antigem.ui.settings

import androidx.compose.foundation.layout.BoxScope
import ai.antigem.ui.designsystem.DsTextLogPanel
import ai.antigem.ui.designsystem.DsActivityIndicator

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsSelectionCheck
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsIndeterminateProgress
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.layout.heightIn

import androidx.compose.material.icons.outlined.Add
import androidx.compose.foundation.layout.Spacer
import androidx.compose.ui.Alignment
import ai.antigem.ui.designsystem.DsEmptyState

import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Terminal
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsExpandableContent
import androidx.compose.material3.Text
import androidx.compose.ui.text.font.FontFamily

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsFullScreenDialog
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsInsetBlock
import ai.antigem.ui.designsystem.DsKeyValueCard
import ai.antigem.ui.designsystem.DsKeyValueItem
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.ui.designsystem.DsSearchField
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsSheetScrollColumn
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsObjectRow
import ai.antigem.ui.designsystem.DsSheetHeader
import ai.antigem.ui.designsystem.DsTopBar
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material3.ExperimentalMaterial3Api
import ai.antigem.ui.designsystem.LocalPageHeaderHeight
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsGroupedRowShape
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import ai.antigem.ui.components.bouncyVerticalScroll
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.DisposableEffect
import ai.antigem.ui.designsystem.LocalDsScrollToTop
import ai.antigem.theme.AppMotion
import androidx.compose.runtime.produceState
import androidx.compose.runtime.collectAsState
import kotlinx.coroutines.launch
import androidx.compose.ui.platform.LocalContext
import ai.antigem.data.local.LocalCliJobs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsSpacedColumn

object SettingsDesign {
    val PageGutter: Dp @Composable get() = AgclioDesign.spacing.screenHorizontal
    val GroupSpacing: Dp @Composable get() = AgclioDesign.spacing.xl
    val ItemSpacing: Dp @Composable get() = 0.dp
    val LargeCorner: Dp @Composable get() = AgclioDesign.radii.cardGroup
    val SmallCorner: Dp @Composable get() = 0.dp

    @Composable
    fun groupShape(
        index: Int,
        count: Int,
        outside: Dp = LargeCorner,
        inside: Dp = SmallCorner
    ): RoundedCornerShape = dsGroupedRowShape(index, count, outside, inside)
}

/**
 * 路由级顶栏右侧动作插槽状态：让各个设置页面自己声明顶栏「+」展开按钮等动作，
 * 避免在 [SettingsDialog] 里集中维护一长串 `if (section == ...)` 分支。
 */
@Stable
internal class SettingsTopBarActionsState {
    var content by mutableStateOf<(@Composable RowScope.() -> Unit)?>(null)
}

internal val LocalSettingsTopBarActions =
    staticCompositionLocalOf<SettingsTopBarActionsState?> { null }

/** 在当前设置页的顶栏右侧注册自定义动作（如 [ai.antigem.ui.designsystem.DsTopBarExpandButton]）。 */
@Composable
internal fun SettingsTopBarActions(
    content: @Composable RowScope.() -> Unit
) {
    val host = LocalSettingsTopBarActions.current ?: return
    val currentContent by rememberUpdatedState(content)
    DisposableEffect(host) {
        host.content = { currentContent() }
        onDispose { host.content = null }
    }
}

@Composable
internal fun SettingsTopBar(
    title: String,
    onBack: () -> Unit,
    close: Boolean = false,
    scrolled: Boolean = false,
    titleLeading: (@Composable () -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {}
) {
    DsTopBar(
        title = title,
        navigationIcon = if (close) DsIconKind.Close.vector else DsIconKind.Back.vector,
        navigationDescription = stringResource(if (close) R.string.browser_screen_dismiss else R.string.agent_approval_panel_back),
        onNavigateBack = onBack,
        scrolled = scrolled,
        titleLeading = titleLeading,
        actions = actions
    )
}

/**
 * Canonical outer scrollable layout for every settings page. Owns bouncy spring scroll,
 * navigation-bar bottom inset, standard page gutter, and vertical group spacing in one place
 * so layout, padding, or scroll-physics changes propagate to every settings screen at once.
 */
@Composable
internal fun SettingsPageBody(
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState(),
    verticalSpacing: Dp = SettingsDesign.GroupSpacing,
    contentPadding: PaddingValues = PaddingValues(
        start = SettingsDesign.PageGutter,
        top = AgclioDesign.spacing.md,
        end = SettingsDesign.PageGutter,
        bottom = SettingsDesign.GroupSpacing
    ),
    content: @Composable ColumnScope.() -> Unit
) {
    val headerHeight = LocalPageHeaderHeight.current
    val layoutDirection = LocalLayoutDirection.current
    val reducedMotion = AgclioDesign.reducedMotion
    val scrollToTop: suspend () -> Unit = remember(scrollState, reducedMotion) {
        {
            if (scrollState.value > 0) {
                if (reducedMotion) scrollState.scrollTo(0)
                else scrollState.animateScrollTo(0, AppMotion.Springs.gentle())
            }
        }
    }
    CompositionLocalProvider(LocalDsScrollToTop provides scrollToTop) {
        DsSpacedColumn(
            modifier = modifier
                .fillMaxSize()
                .bouncyVerticalScroll(scrollState)
                .navigationBarsPadding()
                .padding(
                    start = contentPadding.calculateStartPadding(layoutDirection),
                    top = contentPadding.calculateTopPadding() + headerHeight,
                    end = contentPadding.calculateEndPadding(layoutDirection),
                    bottom = contentPadding.calculateBottomPadding()
                ),
            verticalSpacing = verticalSpacing,
            content = content
        )
    }
}

@Composable
internal fun GroupedSettingsSurface(
    count: Int,
    color: Color = dsGroupedCardColor(),
    item: @Composable (Int) -> Unit
) {
    DsSettingsGroup(count = count, containerColor = color, item = item)
}

@Composable
internal fun SettingsSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true
) {
    DsSwitch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
}

@Composable
internal fun SettingsEditor(
    title: String,
    onBack: () -> Unit,
    onSave: () -> Unit,
    canSave: Boolean = true,
    content: @Composable () -> Unit
) {
    SettingsSubPage(title, onBack, onSave, canSave) { content() }
}

/** The settings page frame also hosts read-only lists and catalogues without a Save action. */
@Composable
fun SettingsSubPage(
    title: String,
    onBack: () -> Unit,
    onSave: (() -> Unit)? = null,
    canSave: Boolean = true,
    scrollContent: Boolean = true,
    titleLeading: (@Composable () -> Unit)? = null,
    actions: (@Composable RowScope.() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val background = dsGroupedCanvasColor()
    DsFullScreenDialog(
        onDismissRequest = onBack,
        systemBarSurfaceColor = background
    ) {
        val scrollState = rememberScrollState()
        DsPageFrame(
            containerColor = background,
            insets = WindowInsets.safeDrawing,
            // 顶栏叠加在内容之上：滚动时内容从顶栏下方淡出，而不是被硬边切断。
            overlayHeader = true,
            header = {
                SettingsTopBar(title, onBack, scrolled = scrollState.value > 0, titleLeading = titleLeading) {
                    actions?.invoke(this)
                    if (onSave != null) DsButton(
                        text = stringResource(R.string.claude_providers_page_save),
                        onClick = onSave,
                        kind = DsButtonKind.PRIMARY,
                        enabled = canSave,
                        minHeight = 36.dp
                    )
                }
            }
        ) {
            DsSpacedColumn(
                Modifier.fillMaxWidth()
                    .then(if (scrollContent) Modifier.bouncyVerticalScroll(scrollState) else Modifier.fillMaxSize())
                    .padding(
                        start = AgclioDesign.spacing.screenHorizontal,
                        top = LocalPageHeaderHeight.current + AgclioDesign.spacing.md,
                        end = AgclioDesign.spacing.screenHorizontal,
                        bottom = AgclioDesign.spacing.xxl
                    ),
                verticalSpacing = AgclioDesign.spacing.md
            ) {
                val reducedMotion = AgclioDesign.reducedMotion
                val scrollToTop: suspend () -> Unit = remember(scrollState, reducedMotion) {
                    {
                        if (scrollState.value > 0) {
                            if (reducedMotion) scrollState.scrollTo(0)
                            else scrollState.animateScrollTo(0, AppMotion.Springs.gentle())
                        }
                    }
                }
                CompositionLocalProvider(
                    LocalPageHeaderHeight provides 0.dp,
                    LocalDsScrollToTop provides scrollToTop
                ) {
                    content()
                }
            }
        }
    }
}

@Composable
internal fun <T> SettingsSegments(
    options: List<Pair<T, String>>,
    selected: T?,
    onSelect: (T) -> Unit
) {
    val segmentOptions = remember(options) {
        options.mapIndexed { index, (_, label) ->
            DsSegmentOption(value = index, label = label)
        }
    }
    val selectedIndex = remember(options, selected) {
        options.indexOfFirst { it.first == selected }
    }
    DsAdaptiveSlidingSelector(
        options = segmentOptions,
        selected = selectedIndex,
        onSelect = { idx -> options.getOrNull(idx)?.let { onSelect(it.first) } }
    )
}

@Composable
internal fun SettingsSectionTitle(title: String) {
    DsSectionHeader(title = title)
}

@Composable
internal fun SettingsSectionFooter(
    text: String,
    modifier: Modifier = Modifier
) {
    ai.antigem.ui.designsystem.DsSectionFooter(text = text, modifier = modifier)
}

@Composable
internal fun SettingsSection(
    title: String? = null,
    footer: String? = null,
    action: (@Composable RowScope.() -> Unit)? = null,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
    ) {
        if (!title.isNullOrBlank()) {
            DsSectionHeader(title = title, trailing = action)
        } else if (action != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.End,
                content = action
            )
        }
        content()
        if (!footer.isNullOrBlank()) {
            SettingsSectionFooter(footer)
        }
    }
}

@Composable
internal fun SettingsDetailRow(
    title: String,
    value: String? = null,
    description: String? = null,
    icon: ImageVector? = null,
    @Suppress("UNUSED_PARAMETER") valueColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    onClick: (() -> Unit)? = null,
    @Suppress("UNUSED_PARAMETER") foreground: Color = MaterialTheme.colorScheme.onSurface,
    iconTint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    showChevron: Boolean = false,
    trailing: (@Composable () -> Unit)? = null
) {
    DsSettingsRow(
        title = title,
        subtitle = description,
        leading = if (icon != null) {
            { Icon(icon, contentDescription = null, modifier = Modifier.size(if (DsRoundedIcons.contains(icon)) DsRoundedIcons.settingsSize else 22.dp), tint = iconTint) }
        } else null,
        trailingText = value,
        trailing = trailing,
        showChevron = trailing == null && onClick != null && showChevron,
        onClick = onClick
    )
}

@Composable
internal fun <T> SettingsRadioGroup(
    options: List<T>,
    selected: T,
    title: (T) -> String,
    description: (T) -> String,
    icon: (T) -> ImageVector,
    enabled: Boolean = true,
    onSelect: (T) -> Unit
) {
    DsGroupedCard {
        Column(
            Modifier.selectableGroup().padding(6.dp),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs)
        ) {
            options.forEach { option ->
                val checked = option == selected
                Box(
                    Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(AgclioDesign.radii.md))
                        .background(if (checked) dsSoftSelectedFill() else Color.Transparent)
                        .selectable(checked, enabled = enabled, role = Role.RadioButton, onClick = { onSelect(option) })
                ) {
                    SettingsDetailRow(
                        title = title(option),
                        description = description(option),
                        icon = icon(option),
                        trailing = {
                            Box(Modifier.size(AgclioDesign.iconSizes.md), contentAlignment = Alignment.Center) {
                                if (checked) DsSelectionCheck(enabled)
                            }
                        }
                    )
                }
            }
        }
    }
}

@Composable
internal fun SettingsContentCard(
    modifier: Modifier = Modifier,
    containerColor: Color = dsGroupedCardColor(),
    content: @Composable ColumnScope.() -> Unit
) {
    DsGroupedCard(
        modifier = modifier,
        containerColor = containerColor,
        contentPadding = PaddingValues(AgclioDesign.spacing.cardPadding),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
        content = content
    )
}

/** Flat surface for a settings group whose content owns its padding and layout. */
@Composable
internal fun SettingsGroupCard(
    color: Color = dsGroupedCardColor(),
    content: @Composable ColumnScope.() -> Unit
) {
    DsGroupedCard(containerColor = color, content = content)
}

internal typealias SettingsKeyValueItem = DsKeyValueItem

@Composable
internal fun SettingsKeyValueCard(
    rows: List<SettingsKeyValueItem>,
    modifier: Modifier = Modifier,
    color: Color = dsGroupedCardColor()
) = DsKeyValueCard(rows = rows, modifier = modifier, containerColor = color)

@Composable
internal fun SettingsInsetBlock(
    modifier: Modifier = Modifier,
    radius: Dp = AgclioDesign.radii.sm,
    content: @Composable BoxScope.() -> Unit
) = DsInsetBlock(modifier = modifier, radius = radius, content = content)

/** Consistent brand and state for CLI account, engine and installation pages. */
@Composable
internal fun AgentSettingsStatusHeader(
    agent: ai.antigem.domain.model.AgentKind,
    title: String,
    status: String? = null,
    statusColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        verticalAlignment = Alignment.CenterVertically
    ) {
        ai.antigem.ui.components.AgentBrandLogo(
            agent = agent,
            size = ai.antigem.ui.components.BrandLogoSizes.Detail,
            tone = ai.antigem.ui.components.BrandLogoTone.BrandColor,
            contentDescription = null
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs)
        ) {
            Text(title, style = AgclioDesign.typography.rowTitle)
            if (!status.isNullOrBlank()) {
                Text(status, style = AgclioDesign.typography.rowSubtitle, color = statusColor)
            }
        }
    }
}

/** Shared short-form surface: the keyboard can shrink the scroll area, but not cover the actions. */
/**
 * Unified adaptive bottom sheet for one-off settings side-tasks (sign-in, quick overview,
 * short forms, and confirmations without deep hierarchy). Wraps content height and dismisses
 * via swipe/scrim without redundant Close buttons.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsSheet(
    title: String,
    onDismiss: () -> Unit,
    subtitle: String? = null,
    leading: (@Composable () -> Unit)? = null,
    headerActions: (@Composable RowScope.() -> Unit)? = null,
    scrollContent: Boolean = true,
    footer: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    DsBottomSheet(onDismiss = onDismiss, skipPartiallyExpanded = true) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .padding(horizontal = SettingsDesign.PageGutter)
                .padding(bottom = SettingsDesign.PageGutter),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
        ) {
            DsSheetHeader(
                title = title,
                subtitle = subtitle,
                leading = leading,
                actions = headerActions
            )
            val body = Modifier.fillMaxWidth().weight(1f, fill = false)
            val spacing = Arrangement.spacedBy(AgclioDesign.spacing.sm)
            if (scrollContent) {
                DsSheetScrollColumn(body, verticalArrangement = spacing, content = content)
            } else {
                Column(body, verticalArrangement = spacing, content = content)
            }
            footer?.invoke()
        }
    }
}

/**
 * Declarative settings sub-page for searchable single-choice lists. Callers supply data only;
 * top bar, search bar, grouped card surface, selection check, and empty state are managed here.
 */
@Composable
internal fun <T> SettingsPickerSubPage(
    title: String,
    items: List<T>,
    onBack: () -> Unit,
    onSelect: (T) -> Unit,
    itemTitle: (T) -> String,
    itemSubtitle: (T) -> String? = { null },
    isSelected: (T) -> Boolean = { false },
    itemEnabled: (T) -> Boolean = { true },
    itemTrailing: (@Composable (T) -> Unit)? = null,
    searchable: Boolean = items.size > 8,
    searchPlaceholder: String = stringResource(R.string.agclio_settings_picker_search),
    emptyTitle: String = stringResource(R.string.agclio_settings_picker_empty),
    headerContent: (@Composable ColumnScope.() -> Unit)? = null,
) {
    var query by remember { mutableStateOf("") }
    val filtered = remember(items, query, itemTitle, itemSubtitle) {
        val q = query.trim()
        if (q.isEmpty()) items
        else items.filter { item ->
            itemTitle(item).contains(q, ignoreCase = true) ||
                itemSubtitle(item)?.contains(q, ignoreCase = true) == true
        }
    }
    SettingsSubPage(title = title, onBack = onBack) {
        headerContent?.invoke(this)
        if (searchable) {
            DsSearchField(
                value = query,
                onValueChange = { query = it },
                placeholder = searchPlaceholder,
                clearDescription = stringResource(R.string.accounts_ui_close),
                modifier = Modifier.fillMaxWidth()
            )
        }
        if (filtered.isEmpty()) {
            DsEmptyState(
                icon = DsRoundedIcons.Search,
                title = emptyTitle,
                kind = DsEmptyStateKind.INLINE
            )
        } else {
            DsGroupedCard {
                Column(Modifier.fillMaxWidth().selectableGroup()) {
                    filtered.forEachIndexed { index, item ->
                        if (index > 0) ai.antigem.ui.designsystem.DsHairlineDivider()
                        val selected = isSelected(item)
                        DsObjectRow(
                            modifier = Modifier.semantics {
                                role = Role.RadioButton
                                this.selected = selected
                            },
                            title = itemTitle(item),
                            subtitle = itemSubtitle(item),
                            enabled = itemEnabled(item),
                            onClick = { onSelect(item) },
                            trailing = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
                                ) {
                                    itemTrailing?.invoke(item)
                                    if (selected) DsSelectionCheck()
                                }
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun SettingsFormDialog(
    title: String,
    onDismiss: () -> Unit,
    footer: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    SettingsSheet(
        title = title,
        onDismiss = onDismiss,
        footer = footer,
        content = content
    )
}

/** Secondary details and short forms stay off the main action path. */
@Composable
internal fun AgentSettingsDetails(
    title: String,
    icon: ImageVector,
    subtitle: String? = null,
    standalone: Boolean = true,
    content: @Composable ColumnScope.() -> Unit
) {
    var open by remember { mutableStateOf(false) }
    val row: @Composable () -> Unit = {
        DsSettingsRow(title = title, icon = icon, subtitle = subtitle, showChevron = true, onClick = { open = true })
    }
    if (standalone) {
        DsSettingsGroup(1) { row() }
    } else {
        row()
    }
    if (open) SettingsFormDialog(title = title, onDismiss = { open = false }, content = content)
}

/** Common agent controls. Backends retain ownership of install, update and restart. */
@Composable
internal fun AgentSettingAction(
    title: String,
    icon: ImageVector,
    enabled: Boolean = true,
    busy: Boolean = false,
    destructive: Boolean = false,
    detail: String? = null,
    onClick: () -> Unit,
) {
    ai.antigem.ui.designsystem.DsSettingsRow(
        title = title,
        icon = icon,
        trailingText = detail,
        trailing = if (busy) {
            { DsActivityIndicator(diameter = 16.dp) }
        } else null,
        showChevron = !busy,
        destructive = destructive,
        enabled = enabled && !busy,
        onClick = onClick,
    )
}

@Composable
internal fun AgentCliPath(
    path: String?,
    title: String = stringResource(R.string.agclio_agent_cli_details),
    popup: Boolean = false
) {
    if (path.isNullOrBlank()) return
    if (popup) {
        AgentSettingsDetails(title, DsRoundedIcons.Terminal) {
            SelectionContainer {
                Text(path, style = AgclioDesign.typography.codeInline)
            }
        }
        return
    }
    var expanded by remember(path) { mutableStateOf(false) }
    DsDisclosureHeader(title = title, expanded = expanded, onToggle = { expanded = !expanded },
        leading = { Icon(DsRoundedIcons.Terminal, null, tint = MaterialTheme.colorScheme.onSurfaceVariant) })
    DsExpandableContent(expanded = expanded) {
        androidx.compose.foundation.text.selection.SelectionContainer {
            Text(path, style = AgclioDesign.typography.codeInline,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(AgclioDesign.spacing.md))
        }
    }
}

@Composable
internal fun <T> AgentModeSetting(options: List<T>, selected: T, label: @Composable (T) -> String,
    description: @Composable (T) -> String, onSelect: (T) -> Unit) {
    SettingsContentCard {
        SettingsSegments(options.map { it to label(it) }, selected, onSelect)
        DsMorphingContent(
            targetState = selected,
            modifier = Modifier.fillMaxWidth(),
            direction = { from, to -> options.indexOf(to).compareTo(options.indexOf(from)) },
            label = "agent_mode_description"
        ) { current ->
            Text(description(current), style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

internal data class AgentMcpPresetUi(val name: String, val description: String, val icon: ImageVector,
    val added: Boolean, val enabled: Boolean, val onClick: () -> Unit)

@Composable
internal fun AgentMcpPresets(items: List<AgentMcpPresetUi>) {
    var expanded by remember { mutableStateOf(false) }
    DsGroupedCard {
        DsDisclosureHeader(title = stringResource(R.string.agclio_agent_mcp_presets),
            expanded = expanded, onToggle = { expanded = !expanded },
            leading = { Icon(DsRoundedIcons.Extensions, contentDescription = null) })
    }
    DsExpandableContent(expanded = expanded) {
        DsSettingsGroup(items.size) { i ->
            val item = items[i]
            DsSettingsRow(title = item.name, subtitle = item.description, icon = item.icon,
                trailing = {
                    if (item.added) DsSelectionCheck()
                    else Icon(DsRoundedIcons.Add, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }, enabled = item.enabled, onClick = item.onClick)
        }
    }
}

@Composable
internal fun AgentMcpHeader(count: Int, subtitle: String? = null, onAdd: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(stringResource(R.string.codex_mcp_page_servers, count.toString()),
                style = AgclioDesign.typography.rowTitle)
            if (!subtitle.isNullOrBlank()) {
                Text(subtitle, style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        DsButton(
            text = stringResource(R.string.browser_screen_add),
            onClick = onAdd,
            kind = DsButtonKind.SECONDARY,
            leadingIcon = DsRoundedIcons.Add,
            size = ai.antigem.ui.designsystem.DsButtonSize.COMPACT
        )
    }
}
