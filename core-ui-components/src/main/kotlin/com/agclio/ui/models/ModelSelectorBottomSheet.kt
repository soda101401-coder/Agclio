package com.agclio.ui.models

import com.agclio.theme.AppColors
import com.agclio.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.agclio.domain.model.AgyQuotaGroups
import com.agclio.domain.model.AiModel
import com.agclio.domain.model.ModelFamily
import com.agclio.domain.model.ModelGroupPrefs
import com.agclio.domain.model.ModelQuota
import com.agclio.domain.model.QuotaAgent
import com.agclio.domain.model.QuotaGroup
import com.agclio.domain.model.QuotaSummaryResponse
import com.agclio.ui.components.ModelBrandLogo
import com.agclio.ui.components.BrandLogoTone
import com.agclio.ui.designsystem.DsExpandableContent

/**
 * Antigravity's model picker, laid out like Claude Code's and OpenCode's: one section per quota group with its
 * 5h / 7d share left on top, then its model families. Reasoning tiers are selected in the composer. The pencil turns on group
 * editing, where any model can be moved to another group (kept on this device, wins over the automatic match).
 */
@Composable
fun ModelSelectorBottomSheet(
    tools: ModelChoiceTools,
    selectedModelId: String,
    availableModels: List<AiModel>,
    @Suppress("UNUSED_PARAMETER") quotas: List<ModelQuota>,
    quotaSummary: QuotaSummaryResponse? = null,
    isRefreshing: Boolean = false,
    onRefresh: () -> Unit = {},
    onSelectModel: (String) -> Unit,
    onDismiss: () -> Unit
) {
    LaunchedEffect(Unit) {
        onRefresh()
    }
    val context = LocalContext.current
    remember { ModelGroupPrefs.init(context) }
    val overrides by ModelGroupPrefs.overrides(QuotaAgent.AGY).collectAsStateWithLifecycle()
    var editing by remember { mutableStateOf(false) }

    val groups = remember(quotaSummary) { AgyQuotaGroups.groups(quotaSummary) }
    val families = remember(availableModels) { groupModelsByBaseName(availableModels) }
    val preferredTierLabel = remember(families, selectedModelId) {
        families.asSequence()
            .flatMap { it.variants.asSequence() }
            .firstOrNull { it.model.id == selectedModelId }
            ?.tierLabel
            ?.ifBlank { null }
    }
    val sections = remember(groups, families, overrides) {
        if (groups.isEmpty()) {
            listOf(AgySection(null, families))
        } else {
            val byGroup = families.groupBy { AgyQuotaGroups.groupOf(it.variants.first().model, groups, overrides)?.id }
            groups.mapNotNull { g -> byGroup[g.id]?.let { AgySection(g, it) } } +
                listOfNotNull(byGroup[null]?.let { AgySection(null, it) })
        }
    }
    ModelChoiceSheet(
        tools = tools,
        onDismiss = onDismiss,
        refreshing = isRefreshing,
        onRefresh = onRefresh,
        modelCount = families.size,
        actions = {
            if (groups.size > 1) EditGroupsAction(editing, AppColors.primary) { editing = !editing }
        }
    ) { query, noMatches, choose ->
        item("edit") {
            DsExpandableContent(expanded = editing) {
                EditGroupsBanner(AppColors.primary) { editing = false }
            }
        }

        var first = true
        sections.forEach { section ->
            val title = section.group?.title ?: "Antigravity"
            val shown = section.families.filter { family ->
                modelMatches(query, title, family.baseName, family.description) ||
                    family.variants.any { modelMatches(query, it.model.id, it.model.displayName, it.tierLabel) }
            }
            if (shown.isNotEmpty()) {
                val firstGroup = first
                first = false
                val accent = AppColors.primary
                item("group:${section.group?.id.orEmpty()}") {
                    ModelChoiceGroupLabel(
                        title = title,
                        count = shown.size,
                        first = firstGroup,
                        windows = section.group?.headerWindows.orEmpty()
                    )
                }
                itemsIndexed(shown, key = { _, family -> "model:${family.baseId}" }, contentType = { _, _ -> "model" }) { index, family ->
                    val variants = remember(family) { family.variants.sortedBy { tierRank(it.tierLabel) } }
                    val active = variants.firstOrNull { it.model.id == selectedModelId }
                    val key = AgyQuotaGroups.modelKey(family.variants.first().model)
                    val select: (String) -> Unit = { id ->
                        choose { onSelectModel(id) }
                    }
                    ModelChoiceRow(
                        title = family.baseName,
                        description = buildList {
                            if (family.description.isNotBlank()) add(family.description)
                            val model = (active ?: defaultVariant(variants)).model
                            if (model.isDefault) add("原生默认模型")
                            model.nativeMaxTokens?.let { add("最大 Token $it") }
                        }.joinToString(" · "),
                        index = index,
                        count = shown.size,
                        selected = active != null,
                        onSelect = {
                            val target = active ?: variants.firstOrNull {
                                preferredTierLabel != null && it.tierLabel.equals(preferredTierLabel, ignoreCase = true)
                            } ?: defaultVariant(variants)
                            select(target.model.id)
                        },
                        enabled = !editing,
                        leading = {
                            ModelBrandLogo(
                                modelId = (active ?: defaultVariant(variants)).model.id,
                                displayName = family.baseName,
                                family = family.family,
                                size = com.agclio.ui.components.BrandLogoSizes.Menu,
                                tone = BrandLogoTone.BrandColor
                            )
                        },
                        extra = if (editing) {
                            {
                                GroupMoveButton(
                                    current = section.group,
                                    automatic = AgyQuotaGroups.autoGroup(family.variants.first().model, groups),
                                    isMoved = overrides[key] != null && groups.any { it.id == overrides[key] },
                                    groups = groups,
                                    accent = accent,
                                    onPick = { ModelGroupPrefs.setGroup(QuotaAgent.AGY, key, it) }
                                )
                            }
                        } else null
                    )
                }
            }
        }
        if (first) item("empty") {
            ModelChoiceMessage(
                if (query.isNotEmpty()) noMatches
                else stringResource(R.string.model_selector_bottom_sheet_connect_your_google_account_in_settings_or)
            )
        }
    }
}

private data class AgySection(val group: QuotaGroup?, val families: List<SubGroupedModel>)

/** Tapping a card picks the server's default tier, else Medium, else the first. */
private fun defaultVariant(variants: List<ModelVariant>): ModelVariant =
    variants.firstOrNull { it.model.isDefault } ?: variants.firstOrNull { tierRank(it.tierLabel) == 2 } ?: variants.first()
