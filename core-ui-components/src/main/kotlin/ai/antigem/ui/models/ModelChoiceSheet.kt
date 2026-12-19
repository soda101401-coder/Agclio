package ai.antigem.ui.models

import androidx.compose.foundation.LocalIndication
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsModalDialog
import ai.antigem.ui.designsystem.DsObjectRow
import ai.antigem.ui.designsystem.DsSearchField
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import androidx.compose.foundation.BorderStroke
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.window.DialogProperties

import ai.antigem.core.resources.R
import ai.antigem.domain.model.QuotaWindowUi
import kotlinx.coroutines.launch
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.pressScaleFeedback
import ai.antigem.ui.designsystem.dsAnimatedSelectionFill
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Close
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.DsProgress
import ai.antigem.ui.designsystem.dsGroupedRowShape
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.quotaPercentText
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.ui.graphics.vector.ImageVector
import ai.antigem.ui.components.ModelBrandLogo
import ai.antigem.ui.components.BrandLogoTone
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun ModelChoiceSheet(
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
    val maxCardHeight = (LocalConfiguration.current.screenHeightDp.dp * 0.72f).coerceAtMost(580.dp)
    val choose: (() -> Unit) -> Unit = { applySelection ->
        dismiss()
        applySelection()
    }
    DsModalDialog(
        onDismissRequest = { dismiss() },
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AgclioDesign.spacing.lg)
            .widthIn(max = 440.dp)
            .heightIn(max = maxCardHeight),
        properties = DialogProperties(usePlatformDefaultWidth = false),
        border = BorderStroke(AgclioDesign.borders.hairline, colors.onSurface.copy(alpha = 0.08f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.md)
        ) {
            val showBottomBar = showSearch || actions != null
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .selectableGroup(),
                contentPadding = PaddingValues(bottom = if (showBottomBar) AgclioDesign.spacing.sm else AgclioDesign.spacing.xs)
            ) {
                content(if (showSearch) query.trim() else "", noMatches, choose)
            }
            if (showBottomBar) {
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
                }
            }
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
    onOpenSessionSettings: (() -> Unit)? = null,
) {
    val actions: (@Composable RowScope.() -> Unit)? = onOpenSessionSettings?.let { open ->
        {
            DsButton(
                text = stringResource(R.string.acp_composer_session_settings),
                kind = DsButtonKind.SECONDARY,
                onClick = {
                    onDismiss()
                    open()
                },
            )
        }
    }
    ModelChoiceSheet(onDismiss, refreshing, onRefresh, models.size, actions = actions) { query, noMatches, choose ->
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
                            size = ai.antigem.ui.components.BrandLogoSizes.Menu, tone = BrandLogoTone.BrandColor)
                    })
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
    Column(
        Modifier.fillMaxWidth().padding(top = if (first) 2.dp else AgclioDesign.spacing.lg, bottom = AgclioDesign.spacing.sm),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
    ) {
        if (windows.isNotEmpty() || footer != null) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(AgclioDesign.radii.md))
                    .background(dsGroupedCanvasColor())
                    .padding(horizontal = AgclioDesign.spacing.md, vertical = 9.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                windows.forEach { QuotaMeter(it) }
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
    val selectedFill by dsAnimatedSelectionFill(selected)
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth()
                .padding(vertical = 1.dp)
                .clip(RoundedCornerShape(AgclioDesign.radii.md))
                .background(selectedFill)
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
                .heightIn(min = 44.dp + if (description.isBlank()) 0.dp else 10.dp)
                .padding(horizontal = 12.dp, vertical = if (description.isBlank()) 7.dp else 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (leading != null) leading()
            else ModelBrandLogo(modelId = title, displayName = title, size = ai.antigem.ui.components.BrandLogoSizes.Menu, tone = BrandLogoTone.BrandColor)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    title,
                    color = colors.onSurface,
                    fontSize = 15.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    lineHeight = 20.sp,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                )
                if (description.isNotBlank()) Text(
                    description,
                    color = if (warning) ai.antigem.theme.QuotaAmber else colors.onSurfaceVariant,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                )
            }
            when {
                selected -> Icon(DsRoundedIcons.Check, null, Modifier.size(AgclioDesign.iconSizes.md), tint = colors.onSurface)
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

/**
 * Trailing navigation row of a model picker ("manage account", "configure providers").
 *
 * It is a destination, not an add action: render it as the shared object row after a hairline,
 * so it carries the same weight as the model rows instead of competing with them.
 */
@Composable
fun ModelChoiceAction(
    title: String,
    subtitle: String? = null,
    icon: ImageVector = DsRoundedIcons.Settings,
    onClick: () -> Unit,
) {
    DsHairlineDivider(
        modifier = Modifier.padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.sm)
    )
    DsObjectRow(
        title = title,
        subtitle = subtitle,
        onClick = onClick,
        leading = {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(AgclioDesign.iconSizes.md),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        trailing = {
            Icon(
                imageVector = DsRoundedIcons.Right,
                contentDescription = null,
                modifier = Modifier.size(AgclioDesign.iconSizes.md),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
    )
}

@Composable
fun ModelChoiceMessage(message: String, error: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Text(
        message, color = if (error) colors.error else colors.onSurfaceVariant,
        fontSize = 14.sp, lineHeight = 20.sp, modifier = Modifier.padding(vertical = 12.dp)
    )
}

@Composable
fun localizedQuotaWindowLabel(label: String): String = when (label.trim()) {
    "5 小时", "5 hours", "5h", "5H" -> stringResource(R.string.agclio_chat_quota_5h)
    "7 天", "7 days", "7d", "7D" -> stringResource(R.string.agclio_chat_quota_7d)
    else -> label
}

/** "5h  ▬▬▬▬▬▭  86%  4小时16分": clean flat quota bar row inside a consolidated card. */
@Composable
fun QuotaMeter(window: QuotaWindowUi, modifier: Modifier = Modifier) {
    val pctText = quotaPercentText(window.remaining, window.oneDecimal)
    val color = quotaLeftColor(window.remaining)
    val time = formatCleanCountdown(window.resetIso, window.countdown)
    val onSurface = MaterialTheme.colorScheme.onSurface
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            text = localizedQuotaWindowLabel(window.label),
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            color = muted,
            modifier = Modifier.widthIn(min = 26.dp),
            softWrap = false
        )
        DsProgress(progress = window.remaining, modifier = Modifier.weight(1f), color = color)
        Text(
            text = pctText,
            fontSize = 13.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold,
            color = onSurface,
            softWrap = false
        )
        if (time.isNotBlank()) {
            Text(
                text = time,
                fontSize = 12.sp,
                color = muted,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

// Keep the existing picker API backed by the shared domain model grouping.
typealias ModelVariant = ai.antigem.domain.model.ModelVariant
typealias SubGroupedModel = ai.antigem.domain.model.SubGroupedModel
fun tierRank(label: String): Int = ai.antigem.domain.model.tierRank(label)
fun groupModelsByBaseName(models: List<AiModel>): List<SubGroupedModel> =
    ai.antigem.domain.model.groupModelsByBaseName(models)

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
