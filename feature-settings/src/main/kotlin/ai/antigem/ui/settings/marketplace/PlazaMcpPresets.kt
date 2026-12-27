package ai.antigem.ui.settings.marketplace

import ai.antigem.theme.AgclioDesign
import ai.antigem.core.resources.R
import ai.antigem.data.agent.extensions.marketplace.McpPlazaAuthType
import ai.antigem.data.agent.extensions.marketplace.McpPlazaCatalog
import ai.antigem.data.agent.extensions.marketplace.McpPlazaPreset
import ai.antigem.data.agent.extensions.marketplace.McpPlazaRegion
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsKeyValueItem
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource

@Composable
internal fun PlazaMcpPresets(
    q: String,
    mcpAttr: McpAttrFilter,
    mcpCategory: String?,
    existingUrls: Set<String>,
    existingNames: Set<String>,
    busyKeys: Map<String, Boolean>,
    savedKeyGroups: Map<String, String>,
    openKeyCardId: String?,
    setDrawer: (String?) -> Unit,
    showDetail: (PlazaItemDetailSpec?) -> Unit,
    installMcpPreset: (McpPlazaPreset, String?) -> Unit,
    onNavigateToInstalled: () -> Unit
) {
    val context = LocalContext.current
    var expandedGroups by remember(q,mcpCategory){mutableStateOf(emptySet<String>())}
    val matchedMcps = McpPlazaCatalog.allPresets.map { item ->
        when (item.id) {
            "astro-docs" -> item.copy(description = stringResource(R.string.ext_plaza_astro))
            "nuxt-ui" -> item.copy(description = stringResource(R.string.ext_plaza_nuxt))
            "aihot" -> item.copy(description = stringResource(R.string.ext_plaza_aihot))
            else -> item
        }
    }.filter { preset ->
        val attrOk = when (mcpAttr) {
            McpAttrFilter.ALL -> true
            McpAttrFilter.FREE -> preset.authType == McpPlazaAuthType.NONE
            McpAttrFilter.CN -> preset.region == McpPlazaRegion.CN
            McpAttrFilter.GLOBAL -> preset.region == McpPlazaRegion.GLOBAL
        }
        val catOk = mcpCategory == null || preset.category == mcpCategory
        val queryOk = q.isEmpty() || preset.name.lowercase().contains(q) ||
            preset.description.lowercase().contains(q) || preset.category.lowercase().contains(q)
        attrOk && catOk && queryOk
    }
    if (matchedMcps.isEmpty()) {
        DsEmptyState(DsRoundedIcons.Mcp, stringResource(R.string.ext_plaza_empty_results), kind = DsEmptyStateKind.INLINE)
    } else {
        val grouped = if (mcpCategory == null) {
            matchedMcps.groupBy { it.category.ifBlank { context.getString(R.string.ext_plaza_type_mcp) } }
        } else {
            mapOf("" to matchedMcps)
        }
        grouped.forEach { (catTitle, presets) ->
            val expand=catTitle in expandedGroups||q.isNotBlank()||mcpCategory!=null
            if (catTitle.isNotBlank()) {
                DsSectionHeader(title=catTitle,trailingAction=if(presets.size>4&&q.isBlank()&&mcpCategory==null){{
                    DsButton(text=stringResource(if(expand)R.string.shared_mcp_show_less else R.string.shared_mcp_show_all),
                        kind=DsButtonKind.TEXT,size=DsButtonSize.COMPACT,onClick={expandedGroups=if(expand)expandedGroups-catTitle else expandedGroups+catTitle})
                }}else null)
            }
            DsGroupedCard(Modifier.fillMaxWidth()) {
                (if(expand)presets else presets.take(4)).forEachIndexed { idx, preset ->
                    if (idx > 0) DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                    val normalizedUrl = preset.url.trim().trimEnd('/')
                    val installed = normalizedUrl in existingUrls || preset.slug.lowercase() in existingNames
                    val needsKey = preset.authType == McpPlazaAuthType.API_KEY_HEADER ||
                        preset.authType == McpPlazaAuthType.API_KEY_QUERY
                    val busy = busyKeys["mcp:${preset.id}"] == true
                    UnifiedMcpPresetRow(
                        preset = preset,
                        installed = installed,
                        drawerOpen = openKeyCardId == preset.id,
                        prefilledKey = savedKeyGroups[preset.sharedKeyGroup].orEmpty(),
                        busy = busy,
                        onInstallClick = {
                            if (needsKey) {
                                setDrawer(if (openKeyCardId == preset.id) null else preset.id)
                            } else {
                                installMcpPreset(preset, null)
                            }
                        },
                        onConfirmKeyInstall = { key -> installMcpPreset(preset, key) },
                        onCloseDrawer = { setDrawer(null) },
                        onConfigure = onNavigateToInstalled,
                        onOpenDetail = {
                            val authLabel = when (preset.authType) {
                                McpPlazaAuthType.NONE -> context.getString(R.string.ext_plaza_badge_no_key)
                                McpPlazaAuthType.API_KEY_HEADER, McpPlazaAuthType.API_KEY_QUERY -> context.getString(R.string.ext_plaza_badge_api_key)
                                McpPlazaAuthType.OAUTH -> context.getString(R.string.ext_plaza_badge_oauth)
                            }
                            showDetail(PlazaItemDetailSpec(
                                title = preset.name,
                                subtitle = context.getString(R.string.ext_plaza_source_curated),
                                description = preset.description,
                                brandHint = "${preset.id} ${preset.name}",
                                fallbackKind = "mcp",
                                metadata = buildList {
                                    add(DsKeyValueItem(context.getString(R.string.ext_plaza_detail_type), context.getString(R.string.ext_plaza_type_mcp)))
                                    if (preset.category.isNotBlank()) {
                                        add(DsKeyValueItem(context.getString(R.string.ext_plaza_detail_category), preset.category))
                                    }
                                    add(DsKeyValueItem(context.getString(R.string.ext_plaza_detail_auth), authLabel))
                                    if (preset.url.isNotBlank()) {
                                        add(DsKeyValueItem(context.getString(R.string.ext_plaza_detail_endpoint), preset.url, monospace = true))
                                    }
                                },
                                docsUrl = preset.docsUrl.takeIf { it.isNotBlank() },
                                primaryLabel = context.getString(if (installed) R.string.ext_plaza_installed_configure else R.string.ext_plaza_skills_install_action),
                                primaryBusy = busy,
                                onPrimaryClick = {
                                    when {
                                        installed -> {
                                            showDetail(null)
                                            onNavigateToInstalled()
                                        }
                                        needsKey -> setDrawer(preset.id)
                                        else -> {
                                            showDetail(null)
                                            installMcpPreset(preset, null)
                                        }
                                    }
                                }
                            ))
                        }
                    )
                }
            }
        }
    }
}
