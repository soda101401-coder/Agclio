package com.agclio.ui.models

import androidx.compose.foundation.LocalIndication
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsBottomSheet
import com.agclio.ui.designsystem.DsSearchField
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.dsGroupedCanvasColor
import com.agclio.ui.designsystem.dsSheetHeightCap
import androidx.compose.ui.platform.LocalSoftwareKeyboardController

import com.agclio.core.resources.R
import com.agclio.domain.model.QuotaWindowUi
import kotlinx.coroutines.launch
import com.agclio.theme.AgclioDesign
import com.agclio.theme.pressScaleFeedback
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import com.agclio.ui.designsystem.DsIconKind
import com.agclio.ui.designsystem.DsProgress
import com.agclio.ui.designsystem.dsGroupedRowShape
import com.agclio.domain.model.AiModel
import com.agclio.domain.model.quotaPercentText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import com.agclio.ui.components.ModelBrandLogo
import com.agclio.ui.components.BrandLogoTone
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.agclio.ui.designsystem.DsAnimatedSelectionCheck
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsEmptyStateKind
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsStatusTone

class ModelChoiceTools(
    val openSettings: () -> Unit,
    val secondary: (@Composable () -> Unit)? = null,
)

@Composable
fun ModelChoiceSheet(
    tools: ModelChoiceTools,
    onDismiss: () -> Unit,
    @Suppress("UNUSED_PARAMETER") refreshing: Boolean,
    @Suppress("UNUSED_PARAMETER") onRefresh: (() -> Unit)?,
    modelCount: Int,
    actions: (@Composable RowScope.() -> Unit)? = null,
    content: LazyListScope.(query: String, noMatches: String, choose: (() -> Unit) -> Unit) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    var query by rememberSaveable { mutableStateOf("") }
    val showSearch = modelCount > 3
    LaunchedEffect(showSearch) {
        if (!showSearch && query.isNotEmpty()) query = ""
    }
    val noMatches = stringResource(R.string.model_choice_no_matches)
    val dismiss by rememberUpdatedState(onDismiss)
    val keyboardController = LocalSoftwareKeyboardController.current
    val choose: (() -> Unit) -> Unit = { applySelection ->
        dismiss()
        applySelection()
    }
    val bottomBar: @Composable () -> Unit = {
        Column(
            Modifier.fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.md)
                .padding(bottom = AgclioDesign.spacing.md)
        ) {
            DsHairlineDivider(
                modifier = Modifier.padding(horizontal = 4.dp, vertical = AgclioDesign.spacing.xs),
                color = colors.onSurface.copy(alpha = 0.08f)
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (showSearch) {
                    DsSearchField(
                        value = query,
                        onValueChange = { query = it },
                        placeholder = stringResource(R.string.open_code_model_sheet_search_models_or_providers),
                        clearDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
                        modifier = Modifier.weight(1f),
                        onSearch = { keyboardController?.hide() }
                    )
                } else {
                    Spacer(Modifier.weight(1f))
                }
                actions?.invoke(this)
                DsIconButton(
                    icon = DsRoundedIcons.Settings,
                    label = stringResource(R.string.chat_history_drawer_settings),
                    onClick = { choose(tools.openSettings) },
                )
            }
        }
    }
    DsBottomSheet(
        onDismiss = { dismiss() },
        imePadding = true,
        title = stringResource(R.string.main_ui_choose_model),
        footer = bottomBar,
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth()
                .dsSheetHeightCap(0.90f)
                .padding(horizontal = AgclioDesign.spacing.md)
                .selectableGroup(),
            contentPadding = PaddingValues(
                bottom = AgclioDesign.spacing.sm
            ),
        ) {
            content(if (showSearch) query.trim() else "", noMatches, choose)
            val secondary = tools.secondary
            if (query.isBlank() && secondary != null) item("model-secondary") { secondary() }
        }
    }
}

fun modelMatches(query: String, vararg fields: String): Boolean =
    query.isEmpty() || fields.any { it.contains(query, ignoreCase = true) }

/** Generic model catalogue: preserve the adapter's IDs, labels and order. */
@Composable
fun AdvertisedModelSheet(
    models: List<AiModel>,
    selectedModelId: String,
    refreshing: Boolean,
    onRefresh: (() -> Unit)?,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
    enabled: Boolean = true,
    modelExtra: (@Composable () -> Unit)? = null,
    refreshLabel: String? = null,
    emptyMessage: String? = null,
    tools: ModelChoiceTools,
) {
    ModelChoiceSheet(tools, onDismiss, refreshing, onRefresh, models.size) { query, noMatches, choose ->
        if (query.isBlank() && modelExtra != null) item("model-extra") { modelExtra() }
        val shown = models.filter { modelMatches(query, it.id, it.displayName, it.description) }
        if (shown.isEmpty()) item("empty") {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
            ) {
                ModelChoiceMessage(if (query.isNotBlank()) noMatches
                    else emptyMessage ?: stringResource(R.string.main_ui_no_models_loaded))
                if (query.isBlank() && onRefresh != null) {
                    DsButton(
                        text = refreshLabel ?: stringResource(R.string.chat_screen_reconnect),
                        onClick = onRefresh,
                        kind = DsButtonKind.SECONDARY,
                        enabled = !refreshing,
                        loading = refreshing,
                        leadingIcon = DsRoundedIcons.Refresh
                    )
                }
            }
        } else {
            item("models") {
                ModelChoiceGroupLabel(stringResource(R.string.codex_chat_ui_all_models), shown.size, first = true)
            }
            itemsIndexed(shown, key = { _, model -> model.id }, contentType = { _, _ -> "model" }) { index, model ->
                ModelChoiceRow(model.displayName, model.description, index, shown.size,
                    selected = model.id == selectedModelId, enabled = enabled,
                    onSelect = { choose { onSelect(model.id) } },
                    leading = {
                        ModelBrandLogo(modelId = model.id, displayName = model.displayName,
                            size = com.agclio.ui.components.BrandLogoSizes.Menu, tone = BrandLogoTone.BrandColor)
                    })
            }
        }
    }
}

/** Provider-grouped model picker backed by [ModelChoiceSheet]. */
@Composable
fun GroupedModelChoiceSheet(
    groups: Map<String, List<AiModel>>,
    modelCount: Int,
    selectedModelId: String,
    refreshing: Boolean,
    onRefresh: (() -> Unit)?,
    onDismiss: () -> Unit,
    onSelect: (AiModel) -> Unit,
    error: String? = null,
    emptyMessage: (@Composable () -> String)? = null,
    titleFor: (AiModel) -> String = { it.displayName },
    descriptionFor: @Composable (provider: String, model: AiModel) -> String = { _, model -> model.description },
    tools: ModelChoiceTools,
) {
    ModelChoiceSheet(tools, onDismiss, refreshing, onRefresh, modelCount = modelCount) { query, noMatches, choose ->
        if (!error.isNullOrBlank()) {
            item("error") { ModelChoiceMessage(error, error = true) }
        }
        var first = true
        groups.forEach { (provider, modelsInGroup) ->
            val shown = modelsInGroup.filter {
                modelMatches(query, provider, it.displayName, it.id, it.description)
            }
            if (shown.isNotEmpty()) {
                val firstGroup = first
                first = false
                item("provider:$provider") { ModelChoiceGroupLabel(provider, shown.size, firstGroup) }
                itemsIndexed(
                    shown,
                    key = { _, model -> "model:${model.id}" },
                    contentType = { _, _ -> "model" }
                ) { index, model ->
                    ModelChoiceRow(
                        title = titleFor(model),
                        description = descriptionFor(provider, model),
                        index = index,
                        count = shown.size,
                        selected = model.id == selectedModelId,
                        onSelect = { choose { onSelect(model) } },
                        leading = {
                            ModelBrandLogo(
                                modelId = model.id,
                                displayName = model.displayName,
                                size = com.agclio.ui.components.BrandLogoSizes.Menu,
                                tone = BrandLogoTone.BrandColor
                            )
                        }
                    )
                }
            }
        }
        if (first && error.isNullOrBlank()) {
            item("empty") {
                val message = if (query.isNotEmpty()) noMatches
                else emptyMessage?.invoke() ?: stringResource(R.string.main_ui_no_models_loaded)
                ModelChoiceMessage(message)
            }
        }
    }
}

@Composable
fun ModelChoiceGroupLabel(
    title: String,
    count: Int,
    first: Boolean,
    windows: List<QuotaWindowUi> = emptyList(),
    footer: (@Composable () -> Unit)? = null
) {
    val hasSummary = windows.isNotEmpty() || footer != null
    val topInset = if (first) AgclioDesign.spacing.xxs else AgclioDesign.spacing.lg
    Column(
        Modifier.fillMaxWidth().padding(top = topInset, bottom = AgclioDesign.spacing.sm),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
    ) {
        if (hasSummary) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(AgclioDesign.radii.md))
                    .background(dsGroupedCanvasColor())
                    .padding(horizontal = AgclioDesign.spacing.md, vertical = 9.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                QuotaMeters(windows)
                if (windows.isNotEmpty() && footer != null) {
                    DsHairlineDivider()
                }
                footer?.invoke()
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val color = MaterialTheme.colorScheme.onSurfaceVariant
            Text(title, Modifier.weight(1f), color = color, style = AgclioDesign.typography.sectionTitle)
            Text(stringResource(R.string.main_ui_models, count), color = color, style = AgclioDesign.typography.rowSubtitle)
        }
    }
}

@Composable
fun ModelChoiceRow(
    title: String,
    description: String,
    index: Int,
    count: Int,
    selected: Boolean,
    onSelect: () -> Unit,
    enabled: Boolean = true,
    warning: Boolean = false,
    expandable: Boolean = false,
    expanded: Boolean = false,
    leading: (@Composable () -> Unit)? = null,
    extra: (@Composable () -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val haptic = LocalHapticFeedback.current
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth()
                .padding(vertical = 1.dp)
                .clip(RoundedCornerShape(AgclioDesign.radii.md))
                .selectable(
                    selected = selected,
                    enabled = enabled,
                    role = Role.RadioButton,
                    interactionSource = interaction,
                    indication = LocalIndication.current,
                    onClick = {
                        if (!selected) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onSelect()
                    }
                )
                .heightIn(min = AgclioDesign.sizes.settingsRowMinHeight)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (leading != null) leading()
            else ModelBrandLogo(modelId = title, displayName = title, size = com.agclio.ui.components.BrandLogoSizes.Menu, tone = BrandLogoTone.BrandColor)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    title,
                    color = colors.onSurface,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Normal,
                    lineHeight = 20.sp,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                )
                if (description.isNotBlank()) Text(
                    description,
                    color = if (warning) com.agclio.theme.QuotaAmber else colors.onSurfaceVariant,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                )
            }
            when {
                selected -> DsAnimatedSelectionCheck(selected = true)
                expandable -> Icon(
                    if (expanded) DsRoundedIcons.Up else DsRoundedIcons.Down,
                    null,
                    Modifier.size(AgclioDesign.iconSizes.md),
                    tint = colors.onSurfaceVariant
                )
            }
        }
        if (extra != null) Box(Modifier.padding(start = AgclioDesign.spacing.cardPadding, end = AgclioDesign.spacing.cardPadding, bottom = AgclioDesign.spacing.md)) { extra() }
    }
}

@Composable
fun ModelChoiceMessage(message: String, error: Boolean = false) {
    if (error) {
        DsHintBanner(
            text = message,
            tone = DsStatusTone.DANGER,
            modifier = Modifier.padding(vertical = 4.dp),
        )
    } else {
        DsEmptyState(
            icon = DsRoundedIcons.SearchOff,
            title = message,
            kind = DsEmptyStateKind.INLINE,
        )
    }
}

@Composable
fun localizedQuotaWindowLabel(label: String): String = when (label.trim()) {
    "5 小时", "5 hours", "5h", "5H" -> stringResource(R.string.agclio_chat_quota_5h)
    "7 天", "7 days", "7d", "7D" -> stringResource(R.string.agclio_chat_quota_7d)
    else -> label
}

/** "5h  ▬▬▬▬▬▭  86%  4小时16分": clean flat quota bar row inside a consolidated card. */
@Composable
fun QuotaMeter(window: QuotaWindowUi, modifier: Modifier = Modifier) =
    QuotaMeters(listOf(window), modifier)

private data class QuotaMeterText(
    val window: QuotaWindowUi, val label: String, val percent: String, val reset: String,
)

@Composable
private fun QuotaMeters(windows: List<QuotaWindowUi>, modifier: Modifier = Modifier) {
    if (windows.isEmpty()) return
    val onSurface = MaterialTheme.colorScheme.onSurface
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val labelStyle = LocalTextStyle.current.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium)
    val percentStyle = LocalTextStyle.current.copy(fontSize = 13.sp, fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.SemiBold)
    val resetStyle = LocalTextStyle.current.copy(fontSize = 12.sp)
    val rows = windows.map { window ->
        QuotaMeterText(window, localizedQuotaWindowLabel(window.label),
            quotaPercentText(window.remaining, window.oneDecimal),
            formatCleanCountdown(window.resetIso, window.countdown))
    }
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val metrics = remember(rows, density, measurer, labelStyle, percentStyle, resetStyle) {
        fun width(text: String, style: androidx.compose.ui.text.TextStyle): Dp = with(density) {
            measurer.measure(AnnotatedString(text), style = style, softWrap = false, maxLines = 1).size.width.toDp()
        }
        Triple(
            maxOf(26.dp, rows.maxOf { width(it.label, labelStyle) }),
            rows.maxOf { width(it.percent, percentStyle) },
            rows.maxOf { width(it.reset, resetStyle) },
        )
    }
    val (labelWidth, percentWidth, resetWidth) = metrics
    val hasReset = rows.any { it.reset.isNotBlank() }
    val gap = 10.dp
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val horizontal = maxWidth >= labelWidth + percentWidth + (if (hasReset) resetWidth else 0.dp) +
            gap * (if (hasReset) 3 else 2) + 48.dp
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            rows.forEach { row ->
                if (horizontal) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(gap),
                    ) {
                        Text(row.label, Modifier.width(labelWidth), style = labelStyle, color = muted, softWrap = false)
                        DsProgress(progress = row.window.remaining, modifier = Modifier.weight(1f),
                            color = quotaLeftColor(row.window.remaining))
                        Text(row.percent, Modifier.width(percentWidth), style = percentStyle, color = onSurface,
                            textAlign = TextAlign.End, softWrap = false)
                        if (hasReset) {
                            Text(row.reset, Modifier.width(resetWidth), style = resetStyle, color = muted,
                                textAlign = TextAlign.End, maxLines = 1, softWrap = false)
                        }
                    }
                } else {
                    // Accessibility-sized text and narrow sheets keep all values;
                    // every row still gets the same full-width track.
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(row.label, Modifier.weight(1f), style = labelStyle, color = muted)
                            Text(row.percent, style = percentStyle, color = onSurface)
                        }
                        DsProgress(progress = row.window.remaining, modifier = Modifier.fillMaxWidth(),
                            color = quotaLeftColor(row.window.remaining))
                        if (row.reset.isNotBlank()) Text(row.reset, style = resetStyle, color = muted)
                    }
                }
            }
        }
    }
}

// Keep the existing picker API backed by the shared domain model grouping.
typealias ModelVariant = com.agclio.domain.model.ModelVariant
typealias SubGroupedModel = com.agclio.domain.model.SubGroupedModel
fun tierRank(label: String): Int = com.agclio.domain.model.tierRank(label)
fun groupModelsByBaseName(models: List<AiModel>): List<SubGroupedModel> =
    com.agclio.domain.model.groupModelsByBaseName(models)

/**
 * Helpers to format clean, modern quota lines like "5h · 15% · 2h 4m" and "Weekly · 85% · 3d 21h".
 */
@Composable
fun formatCleanCountdown(isoString: String?, rawCountdown: String? = null): String {
    val resources = LocalResources.current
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
            if (diffMs <= 0) return resources.getString(R.string.composer_quota_ready)
            return formatQuotaMinutes(resources, diffMs / 60_000)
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
        return formatQuotaMinutes(resources, days * 1440 + hours * 60 + mins)
    }
    return raw
}

private fun formatQuotaMinutes(resources: android.content.res.Resources, totalMins: Long): String {
    val days = totalMins / 1440
    val hours = totalMins % 1440 / 60
    val mins = totalMins % 60
    return when {
        days > 0 && hours > 0 -> resources.getString(R.string.composer_quota_dh, days, hours)
        days > 0 -> resources.getString(R.string.composer_quota_d, days)
        hours > 0 && mins > 0 -> resources.getString(R.string.composer_quota_hm, hours, mins)
        hours > 0 -> resources.getString(R.string.composer_quota_h, hours)
        else -> resources.getString(R.string.composer_quota_m, mins)
    }
}
