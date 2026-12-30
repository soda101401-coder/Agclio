package com.agclio.ui.settings.marketplace

import com.agclio.core.resources.R
import com.agclio.theme.AgclioDesign
import com.agclio.theme.rememberDsPopupTriggerState
import com.agclio.ui.designsystem.DsActionItem
import com.agclio.ui.designsystem.DsAnchoredPopup
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsNestedPopupContent
import com.agclio.ui.designsystem.DsPopupBackHeader
import com.agclio.ui.designsystem.DsPopupSourceKind
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.dsPopupMenuTrigger
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

internal enum class ExtensionSubTab { INSTALLED, DISCOVER }

private enum class McpFilterMenuPage { ROOT, ATTRIBUTES, CATEGORIES }
private enum class SkillsFilterMenuPage { ROOT, REGION }

/**
 * Lightweight borderless text tab bar (`已安装` | `发现`) with an optional compact right-aligned
 * trailing anchor (such as a bare source/filter menu trigger).
 */
@Composable
internal fun ExtensionSubTabBar(
    selectedTab: ExtensionSubTab,
    onSelectTab: (ExtensionSubTab) -> Unit,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 40.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            ExtensionTextTab(
                label = stringResource(R.string.shared_extension_tab_installed),
                selected = selectedTab == ExtensionSubTab.INSTALLED,
                onClick = { onSelectTab(ExtensionSubTab.INSTALLED) },
            )
            ExtensionTextTab(
                label = stringResource(R.string.shared_extension_tab_discover),
                selected = selectedTab == ExtensionSubTab.DISCOVER,
                onClick = { onSelectTab(ExtensionSubTab.DISCOVER) },
            )
        }
        if (trailing != null) {
            trailing()
        }
    }
}

@Composable
private fun ExtensionTextTab(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    Column(
        modifier = Modifier
            .heightIn(min = 40.dp)
            .semantics { this.selected = selected }
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Tab,
                onClick = onClick,
            )
            .padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = label,
            style = AgclioDesign.typography.rowTitle,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(4.dp))
        Box(
            modifier = Modifier
                .width(if (selected) 20.dp else 0.dp)
                .height(2.dp)
                .clip(RoundedCornerShape(1.dp))
                .background(
                    if (selected) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurface.copy(alpha = 0f)
                )
        )
    }
}

@Composable
private fun CompactFilterAnchorTrigger(
    label: String,
    hasActiveFilter: Boolean,
    expanded: Boolean,
    onOpenChange: (Boolean) -> Unit,
    menuContent: @Composable () -> Unit,
) {
    val popupTrigger = rememberDsPopupTriggerState()
    val tint = if (hasActiveFilter || expanded) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    Box {
        Row(
            modifier = Modifier
                .heightIn(min = 36.dp)
                .clip(RoundedCornerShape(10.dp))
                .dsPopupMenuTrigger(
                    expanded = expanded,
                    trigger = popupTrigger,
                    onOpen = { onOpenChange(true) },
                    kind = DsPopupSourceKind.BARE,
                )
                .clickable(
                    role = Role.DropdownList,
                    onClick = { onOpenChange(!expanded) },
                )
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = label,
                style = AgclioDesign.typography.rowSubtitle,
                fontWeight = if (hasActiveFilter) FontWeight.SemiBold else FontWeight.Medium,
                color = tint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Icon(
                imageVector = DsRoundedIcons.Down,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(15.dp),
            )
        }
        DsAnchoredPopup(
            expanded = expanded,
            trigger = popupTrigger,
            onDismissRequest = { onOpenChange(false) },
            maxMenuWidth = 248.dp,
            belowAnchor = true,
            content = menuContent,
        )
    }
}

@Composable
internal fun McpDiscoveryFilterAnchor(
    triggerLabel: String,
    hasActiveFilter: Boolean,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    mcpSource: McpPlazaSource,
    onSelectMcpSource: (McpPlazaSource) -> Unit,
    mcpAttr: McpAttrFilter,
    onSelectMcpAttr: (McpAttrFilter) -> Unit,
    mcpCategory: String?,
    availableMcpCategories: List<String>,
    onSelectMcpCategory: (String?) -> Unit,
) {
    var page by remember { mutableStateOf(McpFilterMenuPage.ROOT) }
    LaunchedEffect(expanded) {
        if (!expanded) page = McpFilterMenuPage.ROOT
    }

    CompactFilterAnchorTrigger(
        label = triggerLabel,
        hasActiveFilter = hasActiveFilter,
        expanded = expanded,
        onOpenChange = onExpandedChange,
    ) {
        DsNestedPopupContent(
            targetState = page,
            isForward = { from, to -> from == McpFilterMenuPage.ROOT && to != McpFilterMenuPage.ROOT },
        ) { current ->
            when (current) {
                McpFilterMenuPage.ROOT -> {
                    PlazaPopupSectionLabel(stringResource(R.string.ext_plaza_source_section))
                    PlazaPopupCheckItem(
                        label = stringResource(R.string.ext_plaza_source_curated),
                        selected = mcpSource == McpPlazaSource.CURATED,
                    ) {
                        onSelectMcpSource(McpPlazaSource.CURATED)
                        onExpandedChange(false)
                    }
                    PlazaPopupCheckItem(
                        label = stringResource(R.string.ext_plaza_filter_registry),
                        selected = mcpSource == McpPlazaSource.REGISTRY,
                    ) {
                        onSelectMcpSource(McpPlazaSource.REGISTRY)
                        onExpandedChange(false)
                    }
                    PlazaPopupCheckItem(
                        label = stringResource(R.string.ext_plaza_filter_modelscope),
                        selected = mcpSource == McpPlazaSource.MODELSCOPE,
                    ) {
                        onSelectMcpSource(McpPlazaSource.MODELSCOPE)
                        onExpandedChange(false)
                    }
                    if (mcpSource == McpPlazaSource.CURATED) {
                        DsHairlineDivider()
                        PlazaPopupSubmenuItem(
                            label = stringResource(R.string.ext_plaza_filter_section),
                            value = when (mcpAttr) {
                                McpAttrFilter.ALL -> stringResource(R.string.ext_plaza_attr_all)
                                McpAttrFilter.FREE -> stringResource(R.string.ext_plaza_filter_free)
                                McpAttrFilter.CN -> stringResource(R.string.ext_plaza_region_cn)
                                McpAttrFilter.GLOBAL -> stringResource(R.string.ext_plaza_region_global)
                            },
                            onClick = { page = McpFilterMenuPage.ATTRIBUTES },
                        )
                        if (availableMcpCategories.isNotEmpty()) {
                            PlazaPopupSubmenuItem(
                                label = stringResource(R.string.ext_plaza_category_section),
                                value = mcpCategory ?: stringResource(R.string.ext_plaza_category_all),
                                onClick = { page = McpFilterMenuPage.CATEGORIES },
                            )
                        }
                    }
                }

                McpFilterMenuPage.ATTRIBUTES -> {
                    DsPopupBackHeader(
                        title = stringResource(R.string.ext_plaza_filter_section),
                        onBack = { page = McpFilterMenuPage.ROOT },
                    )
                    PlazaPopupCheckItem(stringResource(R.string.ext_plaza_attr_all), mcpAttr == McpAttrFilter.ALL) {
                        onSelectMcpAttr(McpAttrFilter.ALL)
                        onExpandedChange(false)
                    }
                    PlazaPopupCheckItem(stringResource(R.string.ext_plaza_filter_free), mcpAttr == McpAttrFilter.FREE) {
                        onSelectMcpAttr(McpAttrFilter.FREE)
                        onExpandedChange(false)
                    }
                    PlazaPopupCheckItem(stringResource(R.string.ext_plaza_region_cn), mcpAttr == McpAttrFilter.CN) {
                        onSelectMcpAttr(McpAttrFilter.CN)
                        onExpandedChange(false)
                    }
                    PlazaPopupCheckItem(stringResource(R.string.ext_plaza_region_global), mcpAttr == McpAttrFilter.GLOBAL) {
                        onSelectMcpAttr(McpAttrFilter.GLOBAL)
                        onExpandedChange(false)
                    }
                }

                McpFilterMenuPage.CATEGORIES -> {
                    DsPopupBackHeader(
                        title = stringResource(R.string.ext_plaza_category_section),
                        onBack = { page = McpFilterMenuPage.ROOT },
                    )
                    PlazaPopupCheckItem(stringResource(R.string.ext_plaza_category_all), mcpCategory == null) {
                        onSelectMcpCategory(null)
                        onExpandedChange(false)
                    }
                    availableMcpCategories.forEach { cat ->
                        PlazaPopupCheckItem(cat, mcpCategory == cat) {
                            onSelectMcpCategory(cat)
                            onExpandedChange(false)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun SkillsDiscoveryFilterAnchor(
    triggerLabel: String,
    hasActiveFilter: Boolean,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    skillsSource: SkillsPlazaSource,
    onSelectSkillsSource: (SkillsPlazaSource) -> Unit,
    skillsRegion: SkillsRegionFilter,
    onSelectSkillsRegion: (SkillsRegionFilter) -> Unit,
) {
    var page by remember { mutableStateOf(SkillsFilterMenuPage.ROOT) }
    LaunchedEffect(expanded) {
        if (!expanded) page = SkillsFilterMenuPage.ROOT
    }

    CompactFilterAnchorTrigger(
        label = triggerLabel,
        hasActiveFilter = hasActiveFilter,
        expanded = expanded,
        onOpenChange = onExpandedChange,
    ) {
        DsNestedPopupContent(
            targetState = page,
            isForward = { from, to -> from == SkillsFilterMenuPage.ROOT && to != SkillsFilterMenuPage.ROOT },
        ) { current ->
            when (current) {
                SkillsFilterMenuPage.ROOT -> {
                    PlazaPopupSectionLabel(stringResource(R.string.ext_plaza_source_section))
                    PlazaPopupCheckItem(
                        label = stringResource(R.string.ext_plaza_skills_filter_curated),
                        selected = skillsSource == SkillsPlazaSource.CURATED,
                    ) {
                        onSelectSkillsSource(SkillsPlazaSource.CURATED)
                        onExpandedChange(false)
                    }
                    PlazaPopupCheckItem(
                        label = stringResource(R.string.ext_plaza_skills_filter_trending),
                        selected = skillsSource == SkillsPlazaSource.TRENDING,
                    ) {
                        onSelectSkillsSource(SkillsPlazaSource.TRENDING)
                        onExpandedChange(false)
                    }
                    if (skillsSource == SkillsPlazaSource.CURATED) {
                        DsHairlineDivider()
                        PlazaPopupSubmenuItem(
                            label = stringResource(R.string.ext_plaza_filter_section),
                            value = when (skillsRegion) {
                                SkillsRegionFilter.ALL -> stringResource(R.string.ext_plaza_filter_all)
                                SkillsRegionFilter.CN -> stringResource(R.string.ext_plaza_skills_filter_cn)
                                SkillsRegionFilter.OFFICIAL -> stringResource(R.string.ext_plaza_skills_filter_official)
                            },
                            onClick = { page = SkillsFilterMenuPage.REGION },
                        )
                    }
                }

                SkillsFilterMenuPage.REGION -> {
                    DsPopupBackHeader(
                        title = stringResource(R.string.ext_plaza_filter_section),
                        onBack = { page = SkillsFilterMenuPage.ROOT },
                    )
                    PlazaPopupCheckItem(stringResource(R.string.ext_plaza_filter_all), skillsRegion == SkillsRegionFilter.ALL) {
                        onSelectSkillsRegion(SkillsRegionFilter.ALL)
                        onExpandedChange(false)
                    }
                    PlazaPopupCheckItem(stringResource(R.string.ext_plaza_skills_filter_cn), skillsRegion == SkillsRegionFilter.CN) {
                        onSelectSkillsRegion(SkillsRegionFilter.CN)
                        onExpandedChange(false)
                    }
                    PlazaPopupCheckItem(stringResource(R.string.ext_plaza_skills_filter_official), skillsRegion == SkillsRegionFilter.OFFICIAL) {
                        onSelectSkillsRegion(SkillsRegionFilter.OFFICIAL)
                        onExpandedChange(false)
                    }
                }
            }
        }
    }
}

@Composable
private fun PlazaPopupSectionLabel(text: String) {
    Text(
        text = text,
        style = AgclioDesign.typography.badge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(
            start = AgclioDesign.spacing.lg,
            end = AgclioDesign.spacing.lg,
            top = AgclioDesign.spacing.sm,
            bottom = AgclioDesign.spacing.xs,
        ),
    )
}

@Composable
private fun PlazaPopupCheckItem(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    DsActionItem(
        text = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        selected = selected,
        trailingIcon = if (selected) {
            {
                Icon(
                    imageVector = DsRoundedIcons.Check,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
        } else null,
        onClick = onClick,
    )
}

@Composable
private fun PlazaPopupSubmenuItem(
    label: String,
    value: String,
    onClick: () -> Unit,
) {
    DsActionItem(
        text = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    text = value,
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = AgclioDesign.spacing.sm),
                )
            }
        },
        trailingIcon = {
            Icon(
                imageVector = DsRoundedIcons.Right,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        onClick = onClick,
    )
}
