package ai.antigem.ui.settings.marketplace

import ai.antigem.core.resources.R
import ai.antigem.data.agent.extensions.marketplace.OpenCodeNpmPluginItem
import ai.antigem.data.agent.extensions.marketplace.PluginMarketplaceSourcePreset
import ai.antigem.data.agent.extensions.marketplace.PluginsPlazaCatalog
import ai.antigem.data.agent.extensions.marketplace.UnifiedPluginItem
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsKeyValueItem
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.settings.SettingsSectionFooter
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import ai.antigem.data.agent.extensions.marketplace.PlazaPicks

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PlazaPlugins(
    q: String,
    pluginAgent: AgentKind?,
    activePluginAgents: List<AgentKind>,
    unavailable: Map<AgentKind, Boolean>,
    pluginItems: List<UnifiedPluginItem>,
    pluginsLoading: Boolean,
    busyKeys: Map<String, Boolean>,
    local: Boolean,
    npmItems: List<OpenCodeNpmPluginItem>,
    npmLoading: Boolean,
    showDetail: (PlazaItemDetailSpec?) -> Unit,
    addPluginSource: (PluginMarketplaceSourcePreset, AgentKind) -> Unit,
    installNativePlugin: (UnifiedPluginItem) -> Unit,
    onNpm: (String) -> Unit,
    browseOfficial: () -> Unit,
    onOpenPlugins: (AgentKind) -> Unit
) {
    val context = LocalContext.current
    if (activePluginAgents.isNotEmpty() || pluginAgent == null) {
        DsSectionHeader(title = stringResource(R.string.ext_plaza_native_plugin_pages))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            if (pluginAgent == null || pluginAgent == AgentKind.CLAUDE) {
                DsButton(stringResource(R.string.ext_plaza_claude_library), browseOfficial, kind = DsButtonKind.TEXT, size = DsButtonSize.COMPACT)
            }
            activePluginAgents.forEach { agent ->
                DsButton(
                    if (agent == AgentKind.CODEX) stringResource(R.string.agclio_codex_native_plugins_title) else plazaAgentLabel(agent),
                    { onOpenPlugins(agent) }, kind = DsButtonKind.TEXT, size = DsButtonSize.COMPACT
                )
            }
        }
    }
    SettingsSectionFooter(stringResource(R.string.ext_plaza_plugin_hint))
    if (unavailable.isNotEmpty()) {
        DsHintBanner(
            stringResource(R.string.ext_plaza_unavailable, unavailable.keys.joinToString { plazaAgentLabel(it) }),
            tone = DsStatusTone.DANGER
        )
    }

    val sourceHint = stringResource(R.string.ext_plaza_official_plugins)
    val matchedSources = PluginsPlazaCatalog.curatedMarketplaceSources.map { source ->
        if (source.repo == PlazaPicks.CLAUDE_SOURCE && AgentKind.CLAUDE in activePluginAgents &&
            (pluginAgent == null || pluginAgent == AgentKind.CLAUDE)
        ) source.copy(description = sourceHint) else source
    }.filter { src ->
        val agentOk = pluginAgent == null || pluginAgent in src.targetAgents
        val queryOk = q.isEmpty() || src.name.lowercase().contains(q) ||
            src.repo.lowercase().contains(q) || src.description.lowercase().contains(q)
        agentOk && queryOk
    }
    val setupHint = stringResource(R.string.ext_plaza_setup)
    val simplifyHint = stringResource(R.string.ext_plaza_simplify)
    val matchedNativePlugins = pluginItems.map { item ->
        if (!PlazaPicks.isPick(item)) item else when (item.installSpec) {
            PlazaPicks.SETUP -> item.copy(displayName = "Claude Code Setup", description = setupHint)
            PlazaPicks.SIMPLIFIER -> item.copy(displayName = "Code Simplifier", description = simplifyHint)
            else -> item
        }
    }.filter { p ->
        val agentOk = pluginAgent == null || p.targetAgent == pluginAgent
        val queryOk = q.isEmpty() || p.name.lowercase().contains(q) || p.displayName.lowercase().contains(q) || p.description.lowercase().contains(q)
        agentOk && queryOk
    }.sortedByDescending(PlazaPicks::isPick)
    val showNpm = pluginAgent == AgentKind.OPENCODE &&
        AgentKind.OPENCODE in activePluginAgents

    if (pluginsLoading && matchedNativePlugins.isEmpty()) {
        DsLoadingRow(stringResource(R.string.ext_plaza_plugins_section_catalog))
    } else if (matchedNativePlugins.isNotEmpty()) {
        pluginAgent?.let {
            DsSectionHeader(title = stringResource(R.string.ext_plaza_native_plugin_catalog, plazaAgentLabel(it)))
        }
        DsGroupedCard(Modifier.fillMaxWidth()) {
            matchedNativePlugins.forEachIndexed { i, item ->
                if (i > 0) DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                val busy = busyKeys["plug:${item.id}"] == true
                UnifiedNativePluginRow(
                    item = item,
                    busy = busy,
                    onInstall = { installNativePlugin(item) },
                    onConfigure = { onOpenPlugins(item.targetAgent) },
                    onOpenDetail = {
                        val action = item.plazaAction(busy)
                        showDetail(PlazaItemDetailSpec(
                            title = item.displayName.ifBlank { item.name },
                            subtitle = listOfNotNull(
                                item.sourceLabel.ifBlank { plazaAgentLabel(item.targetAgent) },
                                item.nativeVersion?.takeIf { it.isNotBlank() }
                            ).joinToString(" · "),
                            description = item.description,
                            brandHint = "${item.targetAgent.name} ${item.name} ${item.displayName}",
                            fallbackKind = "plugin",
                            logoUrl = item.logoUrl,
                            metadata = buildList {
                                add(DsKeyValueItem(context.getString(R.string.ext_plaza_detail_agent), plazaAgentLabel(item.targetAgent)))
                                if (item.sourceLabel.isNotBlank()) {
                                    add(DsKeyValueItem(context.getString(R.string.ext_plaza_detail_source), item.sourceLabel))
                                }
                                if (item.installSpec.isNotBlank()) {
                                    add(DsKeyValueItem(context.getString(R.string.ext_plaza_detail_repo), item.installSpec, monospace = true))
                                }
                            },
                            primaryLabel = context.getString(action.label),
                            primaryBusy = action.loading,
                            onPrimaryClick = action.onClick(
                                onConfigure = { showDetail(null); onOpenPlugins(item.targetAgent) },
                                onInstall = { showDetail(null); installNativePlugin(item) }
                            )
                        ))
                    }
                )
            }
        }
    }

    if (matchedSources.isNotEmpty()) {
        DsSectionHeader(title = stringResource(R.string.ext_plaza_plugins_section_sources))
        DsGroupedCard(Modifier.fillMaxWidth()) {
            matchedSources.forEachIndexed { idx, src ->
                if (idx > 0) DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                val targets = src.targetAgents.filter { t ->
                    (t == AgentKind.CLAUDE && t in activePluginAgents) ||
                        (t == AgentKind.CODEX && t in activePluginAgents)
                }
                UnifiedPluginSourceRow(
                    preset = src,
                    availableTargets = targets,
                    isBusy = { t -> busyKeys["src:${src.id}:${t.name}"] == true },
                    onAddSource = { t -> addPluginSource(src, t) },
                    onOpenRepo = { openExternalUrl(context, "https://github.com/${src.repo}") },
                    onOpenDetail = {
                        val firstTarget = targets.firstOrNull()
                        showDetail(PlazaItemDetailSpec(
                            title = src.name,
                            subtitle = src.repo,
                            description = src.description,
                            brandHint = "${src.id} ${src.repo} ${src.name}",
                            fallbackKind = "plugin",
                            metadata = listOf(
                                DsKeyValueItem(context.getString(R.string.ext_plaza_detail_agent), src.targetAgents.joinToString(" · ") { plazaAgentLabel(it) }),
                                DsKeyValueItem(context.getString(R.string.ext_plaza_detail_repo), src.repo, monospace = true)
                            ),
                            docsUrl = "https://github.com/${src.repo}",
                            primaryLabel = context.getString(when (firstTarget) {
                                AgentKind.CODEX -> R.string.ext_plaza_open_in_codex
                                null -> R.string.ext_plaza_detail_open_docs
                                else -> R.string.ext_plaza_plugins_add_source
                            }),
                            onPrimaryClick = {
                                showDetail(null)
                                if (firstTarget != null) addPluginSource(src, firstTarget)
                                else openExternalUrl(context, "https://github.com/${src.repo}")
                            }
                        ))
                    }
                )
            }
        }
    }

    if (showNpm) {
        DsSectionHeader(title = stringResource(R.string.ext_plaza_plugins_section_opencode_npm))
        if (npmLoading && npmItems.isEmpty()) {
            DsLoadingRow(stringResource(R.string.ext_plaza_plugins_section_opencode_npm))
        } else if (npmItems.isNotEmpty()) {
            DsGroupedCard(Modifier.fillMaxWidth()) {
                npmItems.forEachIndexed { i, pkg ->
                    if (i > 0) DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                    val copySpec: () -> Unit = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("opencode-plugin", pkg.packageName))
                        plazaToast(context.getString(R.string.ext_plaza_plugins_opencode_copy_toast, pkg.packageName), ok = true)
                    }
                    OpenCodeNpmRow(
                        item = pkg,
                        onInstall = if (local) ({ onNpm(pkg.packageName) }) else null,
                        onCopy = copySpec,
                        onOpenDetail = {
                            showDetail(PlazaItemDetailSpec(
                                title = pkg.packageName,
                                subtitle = if (pkg.version.isNotBlank()) "v${pkg.version}" else "OpenCode npm",
                                description = pkg.description,
                                brandHint = "opencode npm ${pkg.packageName}",
                                fallbackKind = "plugin",
                                metadata = listOf(
                                    DsKeyValueItem(context.getString(R.string.ext_plaza_detail_source), "npm"),
                                    DsKeyValueItem(context.getString(R.string.ext_plaza_detail_repo), pkg.packageName, monospace = true)
                                ),
                                docsUrl = pkg.npmUrl.takeIf { it.isNotBlank() },
                                primaryLabel = context.getString(if (local) R.string.agclio_opencode_native_plugin_install else R.string.ext_plaza_plugins_opencode_copy_name),
                                onPrimaryClick = {
                                    showDetail(null)
                                    if (local) onNpm(pkg.packageName) else copySpec()
                                }
                            ))
                        }
                    )
                }
            }
        }
    }

    if (unavailable.isEmpty() && matchedSources.isEmpty() && matchedNativePlugins.isEmpty() &&
        (!showNpm || npmItems.isEmpty()) && !pluginsLoading && !npmLoading
    ) {
        DsEmptyState(DsRoundedIcons.Extensions, stringResource(R.string.ext_plaza_empty_results), kind = DsEmptyStateKind.INLINE)
    }
}
