package ai.antigem.ui.models

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.domain.model.AgyQuotaGroups
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ModelFamily
import ai.antigem.domain.model.ModelGroupPrefs
import ai.antigem.domain.model.ModelQuota
import ai.antigem.domain.model.QuotaAgent
import ai.antigem.domain.model.QuotaGroup
import ai.antigem.domain.model.QuotaSummaryResponse
import ai.antigem.ui.components.ModelBrandLogo
import ai.antigem.ui.components.BrandLogoTone
import ai.antigem.ui.components.AgyAccent
import ai.antigem.ui.components.ClaudeAccent

/**
 * Antigravity's model picker, laid out like Claude Code's and OpenCode's: one section per quota group with its
 * 5h / 7d share left on top, then its models, each with a Low / Medium / High selector. The pencil turns on group
 * editing, where any model can be moved to another group (kept on this device, wins over the automatic match).
 */
@Composable
fun ModelSelectorBottomSheet(
    selectedModelId: String,
    availableModels: List<AiModel>,
    @Suppress("UNUSED_PARAMETER") quotas: List<ModelQuota>,
    quotaSummary: QuotaSummaryResponse? = null,
    isRefreshing: Boolean = false,
    onRefresh: () -> Unit = {},
    onSelectModel: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    remember { ModelGroupPrefs.init(context) }
    val overrides by ModelGroupPrefs.overrides(QuotaAgent.AGY).collectAsState()
    val pillWindow by ModelGroupPrefs.pillWindow(QuotaAgent.AGY).collectAsState()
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
    val activeFamilyId = remember(families, selectedModelId) {
        families.firstOrNull { family -> family.variants.any { it.model.id == selectedModelId } }?.baseId
    }
    var expandedFamilyId by remember(activeFamilyId) { mutableStateOf(activeFamilyId) }
    val sections = remember(groups, families, overrides) {
        if (groups.isEmpty()) {
            listOf(AgySection(null, families))
        } else {
            val byGroup = families.groupBy { AgyQuotaGroups.groupOf(it.variants.first().model, groups, overrides)?.id }
            groups.mapNotNull { g -> byGroup[g.id]?.let { AgySection(g, it) } } +
                listOfNotNull(byGroup[null]?.let { AgySection(null, it) })
        }
    }
    val hasFiveHourQuota = remember(groups) { groups.any { it.fiveHour != null } }
    ModelChoiceSheet(
        onDismiss = onDismiss,
        refreshing = isRefreshing,
        onRefresh = onRefresh,
        actions = {
            if (groups.size > 1) EditGroupsAction(editing, AgyAccent) { editing = !editing }
        }
    ) { query, noMatches ->
        if (editing) item("edit") { EditGroupsBanner(AgyAccent) { editing = false } }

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
                val accent = section.group?.let(::agyGroupColor) ?: AgyAccent
                item("group:${section.group?.id.orEmpty()}") {
                    ModelChoiceGroupLabel(
                        title = title,
                        count = shown.size,
                        first = firstGroup,
                        windows = section.group?.headerWindows.orEmpty(),
                        footer = if (firstGroup && !editing && hasFiveHourQuota) {
                            { PillWindowRow(pillWindow, AgyAccent) { ModelGroupPrefs.setPillWindow(QuotaAgent.AGY, it) } }
                        } else null
                    )
                }
                itemsIndexed(shown, key = { _, family -> "model:${family.baseId}" }, contentType = { _, _ -> "model" }) { index, family ->
                    val variants = remember(family) { family.variants.sortedBy { tierRank(it.tierLabel) } }
                    val active = variants.firstOrNull { it.model.id == selectedModelId }
                    val isExpanded = !editing && variants.size > 1 && (expandedFamilyId == family.baseId || active != null)
                    val key = AgyQuotaGroups.modelKey(family.variants.first().model)
                    val select: (String) -> Unit = { id ->
                        onSelectModel(id)
                        onDismiss()
                    }
                    ModelChoiceRow(
                        title = family.baseName,
                        description = family.description,
                        index = index,
                        count = shown.size,
                        selected = active != null,
                        onSelect = {
                            if (!editing && variants.size > 1 && active == null && expandedFamilyId != family.baseId) {
                                expandedFamilyId = family.baseId
                            } else {
                                val target = active ?: variants.firstOrNull {
                                    preferredTierLabel != null && it.tierLabel.equals(preferredTierLabel, ignoreCase = true)
                                } ?: defaultVariant(variants)
                                select(target.model.id)
                            }
                        },
                        enabled = !editing,
                        expandable = !editing && variants.size > 1,
                        expanded = isExpanded,
                        leading = {
                            ModelBrandLogo(
                                modelId = (active ?: defaultVariant(variants)).model.id,
                                displayName = family.baseName,
                                family = family.family,
                                size = 24.dp,
                                tone = BrandLogoTone.BrandColor
                            )
                        },
                        extra = if (editing || isExpanded) {
                            {
                                if (editing) {
                                    GroupMoveButton(
                                        current = section.group,
                                        automatic = AgyQuotaGroups.autoGroup(family.variants.first().model, groups),
                                        isMoved = overrides[key] != null && groups.any { it.id == overrides[key] },
                                        groups = groups,
                                        accent = accent,
                                        onPick = { ModelGroupPrefs.setGroup(QuotaAgent.AGY, key, it) }
                                    )
                                } else {
                                    GrokTierPillBar(
                                        options = variants.map { it.model.id to it.tierLabel.ifBlank { it.model.displayName } },
                                        selected = active?.model?.id,
                                        onSelect = select
                                    )
                                }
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

@Composable
private fun GrokTierPillBar(
    options: List<Pair<String, String>>,
    selected: String?,
    onSelect: (String) -> Unit
) {
    androidx.compose.material3.Surface(
        modifier = androidx.compose.ui.Modifier.fillMaxWidth(),
        shape = androidx.compose.foundation.shape.CircleShape,
        color = androidx.compose.material3.MaterialTheme.colorScheme.surfaceVariant
    ) {
        androidx.compose.foundation.layout.Row(
            modifier = androidx.compose.ui.Modifier
                .fillMaxWidth()
                .padding(4.dp),
            horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(4.dp)
        ) {
            options.forEach { (id, label) ->
                val isSel = id == selected
                androidx.compose.material3.Surface(
                    onClick = { onSelect(id) },
                    modifier = androidx.compose.ui.Modifier.weight(1f),
                    shape = androidx.compose.foundation.shape.CircleShape,
                    color = if (isSel) ai.antigem.ui.designsystem.dsHighContrastFill() else Color.Transparent
                ) {
                    androidx.compose.foundation.layout.Box(
                        modifier = androidx.compose.ui.Modifier.padding(vertical = 8.dp),
                        contentAlignment = androidx.compose.ui.Alignment.Center
                    ) {
                        androidx.compose.material3.Text(
                            text = label,
                            fontSize = 13.sp,
                            fontWeight = if (isSel) androidx.compose.ui.text.font.FontWeight.SemiBold else androidx.compose.ui.text.font.FontWeight.Normal,
                            color = if (isSel) ai.antigem.ui.designsystem.dsOnHighContrastFill() else androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1
                        )
                    }
                }
            }
        }
    }
}

private fun agyGroupColor(g: QuotaGroup): Color = when {
    g.id == "argon" || g.title.contains("argon", ignoreCase = true) -> Color(0xFF9B6BDF)
    g.id == "claude_gpt" || g.title.contains("claude", ignoreCase = true) || g.title.contains("gpt", ignoreCase = true) -> ClaudeAccent
    g.id == "gemini" || g.title.contains("gemini", ignoreCase = true) -> AgyAccent
    else -> Color(0xFF14B8A6)
}

fun tierRank(label: String): Int = when (label.lowercase()) {
    "low" -> 1
    "medium", "med" -> 2
    "high" -> 3
    "xhigh" -> 4
    else -> 5
}

/** Tapping a card picks the server's default tier, else Medium, else the first. */
private fun defaultVariant(variants: List<ModelVariant>): ModelVariant =
    variants.firstOrNull { it.model.isDefault } ?: variants.firstOrNull { tierRank(it.tierLabel) == 2 } ?: variants.first()

/** One model's tier (Low, Medium, High, XHigh) as a selectable variant. */
data class ModelVariant(
    val model: AiModel,
    val tierLabel: String
)

/** A model with all its thinking tiers. */
data class SubGroupedModel(
    val baseId: String,
    val baseName: String,
    val description: String,
    val family: ModelFamily,
    val variants: List<ModelVariant>
)

private val TIER_LABEL_REGEX = Regex("\\s*\\((XHigh|High|Medium|Low|Med|Thinking)\\)", RegexOption.IGNORE_CASE)

fun groupModelsByBaseName(models: List<AiModel>): List<SubGroupedModel> {
    val map = LinkedHashMap<String, MutableList<AiModel>>()
    for (model in models) map.getOrPut(AgyQuotaGroups.modelKey(model)) { mutableListOf() }.add(model)

    return map.map { (baseId, modelList) ->
        val first = modelList.first()
        val cleanBaseName = first.baseName.ifBlank { first.displayName }
            .replace(TIER_LABEL_REGEX, "")
            .trim()
        val variants = modelList.map { m ->
            val rawTier = m.tier?.ifBlank { null }
            val label = rawTier ?: when {
                m.key.endsWith("-xhigh", ignoreCase = true) || m.id.endsWith("-xhigh", ignoreCase = true) || m.displayName.contains("XHigh", ignoreCase = true) -> "XHigh"
                m.key.endsWith("-high", ignoreCase = true) || m.id.endsWith("-high", ignoreCase = true) || m.displayName.contains("High", ignoreCase = true) -> "High"
                m.key.endsWith("-medium", ignoreCase = true) || m.key.endsWith("-med", ignoreCase = true) || m.id.endsWith("-medium", ignoreCase = true) || m.displayName.contains("Medium", ignoreCase = true) -> "Medium"
                m.key.endsWith("-low", ignoreCase = true) || m.id.endsWith("-low", ignoreCase = true) || m.displayName.contains("Low", ignoreCase = true) -> "Low"
                else -> ""
            }
            val normalized = when {
                label.equals("Med", ignoreCase = true) -> "Medium"
                label.equals("xhigh", ignoreCase = true) -> "XHigh"
                else -> label
            }
            ModelVariant(m, normalized)
        }
        SubGroupedModel(
            baseId = baseId,
            baseName = cleanBaseName,
            description = first.description,
            family = first.family,
            variants = variants
        )
    }
}

/**
 * Helpers to format clean, modern quota lines like "5h · 15% · 2h 4m" and "Weekly · 85% · 3d 21h".
 */
fun formatCleanCountdown(isoString: String?, rawCountdown: String? = null): String {
    if (!isoString.isNullOrBlank()) {
        val target = runCatching { java.time.Instant.parse(isoString).toEpochMilli() }.getOrNull()
            ?: runCatching {
                val clean = isoString.substringBefore('.').substringBefore('Z')
                java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US).apply {
                    timeZone = java.util.TimeZone.getTimeZone("UTC")
                }.parse(clean)?.time
            }.getOrNull()
        if (target != null) {
            val diffMs = target - System.currentTimeMillis()
            if (diffMs <= 0) return "可用"
            return formatQuotaMinutes(diffMs / 60_000)
        }
    }
    val raw = rawCountdown.orEmpty().trim().removePrefix("•").trim()
        .replace(Regex("(?i)^resets?\\s+in\\s+"), "")
        .removeSuffix("后重置").trim()
    val match = Regex("(?i)^(?:(\\d+)\\s*(?:d(?:ays?)?|天)\\s*)?(?:(\\d+)\\s*(?:h(?:ours?|rs?)?|小时)\\s*)?(?:(\\d+)\\s*(?:m(?:in(?:ute)?s?)?|分钟|分)\\s*)?$").matchEntire(raw)
    if (match != null && raw.isNotEmpty()) {
        val days = match.groupValues[1].toLongOrNull() ?: 0L
        val hours = match.groupValues[2].toLongOrNull() ?: 0L
        val mins = match.groupValues[3].toLongOrNull() ?: 0L
        return formatQuotaMinutes(days * 1440 + hours * 60 + mins)
    }
    return raw
}

private fun formatQuotaMinutes(totalMins: Long): String {
    val days = totalMins / 1440
    val hours = totalMins % 1440 / 60
    val mins = totalMins % 60
    return when {
        days > 0 && hours > 0 -> "$days 天 $hours 小时"
        days > 0 -> "$days 天"
        hours > 0 && mins > 0 -> "$hours 小时 $mins 分"
        hours > 0 -> "$hours 小时"
        else -> "$mins 分"
    }
}
