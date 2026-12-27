package ai.antigem.ui.settings.marketplace

import ai.antigem.theme.rememberDsPopupTriggerState
import ai.antigem.ui.designsystem.dsPopupMenuTrigger
import ai.antigem.ui.designsystem.DsPopupSourceKind
import ai.antigem.core.resources.R
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSlidingSelectorSize
import ai.antigem.ui.designsystem.DsSurfaceRimTier
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsSurfaceInnerRim
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun PlazaFilterBar(
    activeType: PlazaExtensionType,
    onSelectType: (PlazaExtensionType) -> Unit,
    triggerLabel: String,
    hasActiveFilter: Boolean,
    sourceMenuOpen: Boolean,
    onSourceMenuOpenChange: (Boolean) -> Unit,
    mcpSource: McpPlazaSource,
    onSelectMcpSource: (McpPlazaSource) -> Unit,
    mcpAttr: McpAttrFilter,
    onSelectMcpAttr: (McpAttrFilter) -> Unit,
    mcpCategory: String?,
    availableMcpCategories: List<String>,
    onSelectMcpCategory: (String?) -> Unit,
    skillsSource: SkillsPlazaSource,
    onSelectSkillsSource: (SkillsPlazaSource) -> Unit,
    skillsRegion: SkillsRegionFilter,
    onSelectSkillsRegion: (SkillsRegionFilter) -> Unit,
    officialDirectory: Boolean,
    pluginAgent: AgentKind?,
    activePluginAgents: List<AgentKind>,
    onSelectOfficialDirectory: () -> Unit,
    onSelectPluginAgent: (AgentKind?) -> Unit,
) {
    Box(modifier=Modifier.fillMaxWidth()){
        val popupTrigger = rememberDsPopupTriggerState()
        ai.antigem.ui.designsystem.DsSettingsGroup(1){
            ai.antigem.ui.designsystem.DsSettingsRow(title=stringResource(R.string.shared_mcp_browse_more),
                modifier=Modifier.dsPopupMenuTrigger(expanded = sourceMenuOpen, trigger = popupTrigger, onOpen = { onSourceMenuOpenChange(true) }, kind = DsPopupSourceKind.BARE),
                subtitle=triggerLabel,showChevron=true,onClick={onSourceMenuOpenChange(!sourceMenuOpen)})
        }
            DsAnchoredPopup(
                expanded = sourceMenuOpen,
                trigger = popupTrigger,
                onDismissRequest = { onSourceMenuOpenChange(false) },
                maxMenuWidth = 256.dp,
                belowAnchor = true,
            ) {
                PlazaPopupSectionLabel(stringResource(R.string.shared_mcp_browse_more))
                PlazaPopupCheckItem(stringResource(R.string.ext_plaza_type_mcp), activeType==PlazaExtensionType.MCP){onSelectType(PlazaExtensionType.MCP);onSourceMenuOpenChange(false)}
                PlazaPopupCheckItem(stringResource(R.string.ext_plaza_type_skill), activeType==PlazaExtensionType.SKILLS){onSelectType(PlazaExtensionType.SKILLS);onSourceMenuOpenChange(false)}
                PlazaPopupCheckItem(stringResource(R.string.ext_plaza_type_plugin), activeType==PlazaExtensionType.PLUGINS){onSelectType(PlazaExtensionType.PLUGINS);onSourceMenuOpenChange(false)}
                DsHairlineDivider()
                when (activeType) {
                    PlazaExtensionType.MCP -> {
                        PlazaPopupSectionLabel(stringResource(R.string.ext_plaza_source_section))
                        PlazaPopupCheckItem(
                            label = stringResource(R.string.ext_plaza_source_curated),
                            selected = mcpSource == McpPlazaSource.CURATED,
                        ) {
                            onSelectMcpSource(McpPlazaSource.CURATED)
                            onSourceMenuOpenChange(false)
                        }
                        PlazaPopupCheckItem(
                            label = stringResource(R.string.ext_plaza_filter_registry),
                            selected = mcpSource == McpPlazaSource.REGISTRY,
                        ) {
                            onSelectMcpSource(McpPlazaSource.REGISTRY)
                            onSourceMenuOpenChange(false)
                        }
                        PlazaPopupCheckItem(
                            label = stringResource(R.string.ext_plaza_filter_modelscope),
                            selected = mcpSource == McpPlazaSource.MODELSCOPE,
                        ) {
                            onSelectMcpSource(McpPlazaSource.MODELSCOPE)
                            onSourceMenuOpenChange(false)
                        }

                        if (mcpSource == McpPlazaSource.CURATED) {
                            DsHairlineDivider()
                            PlazaPopupSectionLabel(stringResource(R.string.ext_plaza_filter_section))
                            PlazaPopupCheckItem(stringResource(R.string.ext_plaza_attr_all), mcpAttr == McpAttrFilter.ALL) {
                                onSelectMcpAttr(McpAttrFilter.ALL)
                                onSourceMenuOpenChange(false)
                            }
                            PlazaPopupCheckItem(stringResource(R.string.ext_plaza_filter_free), mcpAttr == McpAttrFilter.FREE) {
                                onSelectMcpAttr(McpAttrFilter.FREE)
                                onSourceMenuOpenChange(false)
                            }
                            PlazaPopupCheckItem(stringResource(R.string.ext_plaza_region_cn), mcpAttr == McpAttrFilter.CN) {
                                onSelectMcpAttr(McpAttrFilter.CN)
                                onSourceMenuOpenChange(false)
                            }
                            PlazaPopupCheckItem(stringResource(R.string.ext_plaza_region_global), mcpAttr == McpAttrFilter.GLOBAL) {
                                onSelectMcpAttr(McpAttrFilter.GLOBAL)
                                onSourceMenuOpenChange(false)
                            }

                            if (availableMcpCategories.isNotEmpty()) {
                                DsHairlineDivider()
                                PlazaPopupSectionLabel(stringResource(R.string.ext_plaza_category_section))
                                PlazaPopupCheckItem(stringResource(R.string.ext_plaza_category_all), mcpCategory == null) {
                                    onSelectMcpCategory(null)
                                    onSourceMenuOpenChange(false)
                                }
                                availableMcpCategories.forEach { cat ->
                                    PlazaPopupCheckItem(cat, mcpCategory == cat) {
                                        onSelectMcpCategory(cat)
                                        onSourceMenuOpenChange(false)
                                    }
                                }
                            }
                        }
                    }

                    PlazaExtensionType.SKILLS -> {
                        PlazaPopupSectionLabel(stringResource(R.string.ext_plaza_source_section))
                        PlazaPopupCheckItem(
                            label = stringResource(R.string.ext_plaza_skills_filter_curated),
                            selected = skillsSource == SkillsPlazaSource.CURATED,
                        ) {
                            onSelectSkillsSource(SkillsPlazaSource.CURATED)
                            onSourceMenuOpenChange(false)
                        }
                        PlazaPopupCheckItem(
                            label = stringResource(R.string.ext_plaza_skills_filter_trending),
                            selected = skillsSource == SkillsPlazaSource.TRENDING,
                        ) {
                            onSelectSkillsSource(SkillsPlazaSource.TRENDING)
                            onSourceMenuOpenChange(false)
                        }
                        if (skillsSource == SkillsPlazaSource.CURATED) {
                            DsHairlineDivider()
                            PlazaPopupSectionLabel(stringResource(R.string.ext_plaza_filter_section))
                            PlazaPopupCheckItem(stringResource(R.string.ext_plaza_filter_all), skillsRegion == SkillsRegionFilter.ALL) {
                                onSelectSkillsRegion(SkillsRegionFilter.ALL)
                                onSourceMenuOpenChange(false)
                            }
                            PlazaPopupCheckItem(stringResource(R.string.ext_plaza_skills_filter_cn), skillsRegion == SkillsRegionFilter.CN) {
                                onSelectSkillsRegion(SkillsRegionFilter.CN)
                                onSourceMenuOpenChange(false)
                            }
                            PlazaPopupCheckItem(stringResource(R.string.ext_plaza_skills_filter_official), skillsRegion == SkillsRegionFilter.OFFICIAL) {
                                onSelectSkillsRegion(SkillsRegionFilter.OFFICIAL)
                                onSourceMenuOpenChange(false)
                            }
                        }
                    }

                    PlazaExtensionType.PLUGINS -> {
                        PlazaPopupSectionLabel(stringResource(R.string.ext_plaza_source_section))
                        PlazaPopupCheckItem(stringResource(R.string.ext_plaza_claude_library), officialDirectory) {
                            onSelectOfficialDirectory()
                            onSourceMenuOpenChange(false)
                        }
                        PlazaPopupSectionLabel(stringResource(R.string.ext_plaza_agent_section))
                        PlazaPopupCheckItem(stringResource(R.string.ext_plaza_agent_all), !officialDirectory && pluginAgent == null) {
                            onSelectPluginAgent(null)
                            onSourceMenuOpenChange(false)
                        }
                        activePluginAgents.filterNot { it == AgentKind.CODEX }.forEach { agent ->
                            PlazaPopupCheckItem(plazaAgentLabel(agent), pluginAgent == agent) {
                                onSelectPluginAgent(agent)
                                onSourceMenuOpenChange(false)
                            }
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
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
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
        onClick = onClick,
    )
}
