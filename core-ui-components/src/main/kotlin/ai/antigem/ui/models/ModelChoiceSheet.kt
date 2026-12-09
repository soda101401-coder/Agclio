package ai.antigem.ui.models

import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsBottomSheet

import ai.antigem.core.resources.R
import ai.antigem.domain.model.QuotaWindowUi
import kotlinx.coroutines.launch
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.pressScaleFeedback
import ai.antigem.ui.designsystem.dsAnimatedSelectionFill
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Close
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import ai.antigem.ui.designsystem.DsTopBar
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.DsSearchField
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModelChoiceSheet(
    onDismiss: () -> Unit,
    refreshing: Boolean,
    onRefresh: (() -> Unit)?,
    modelCount: Int,
    actions: @Composable RowScope.() -> Unit = {},
    content: LazyListScope.(query: String, noMatches: String, choose: (() -> Unit) -> Unit) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    var query by rememberSaveable { mutableStateOf("") }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    val canSearch = modelCount > 15
    LaunchedEffect(canSearch) {
        if (!canSearch) {
            searchOpen = false
            query = ""
        }
    }
    val noMatches = stringResource(R.string.model_choice_no_matches)
    val composerWidth = ai.antigem.ui.components.LocalChatComposerWidth.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val dismiss by rememberUpdatedState(onDismiss)
    var closing by remember { mutableStateOf(false) }
    val choose: (() -> Unit) -> Unit = { applySelection ->
        if (!closing) {
            closing = true
            scope.launch {
                try {
                    sheetState.hide()
                    if (!sheetState.isVisible) {
                        dismiss()
                        applySelection()
                    }
                } finally {
                    closing = false
                }
            }
        }
    }
    DsBottomSheet(
        modifier = if (composerWidth != null) Modifier else Modifier.padding(horizontal = AntiGemDesign.spacing.lg),
        sheetMaxWidth = composerWidth ?: 640.dp,
        onDismiss = { if (!closing) dismiss() },
        skipPartiallyExpanded = true,
        sheetState = sheetState,
        containerColor = ai.antigem.ui.designsystem.dsGroupedCanvasColor(),
        contentColor = colors.onBackground,
        shape = RoundedCornerShape(ai.antigem.theme.AntiGemDesign.radii.composer),
        contentWindowInsets = { WindowInsets(0, 0, 0, 0) }
    ) {
        Column(
            Modifier.fillMaxWidth()
                .fillMaxHeight(0.86f)
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = AntiGemDesign.spacing.lg)
        ) {
            DsTopBar(
                title = stringResource(R.string.main_ui_select_model),
                navigationIcon = DsIconKind.Back.vector,
                navigationDescription = stringResource(R.string.agent_approval_panel_back),
                onNavigateBack = { choose {} }
            ) {
                actions()
                if (canSearch) {
                    ai.antigem.ui.designsystem.DsIconButton(
                        icon = if (searchOpen) DsRoundedIcons.Close else DsRoundedIcons.Search,
                        label = stringResource(R.string.open_code_model_sheet_search_models_or_providers),
                        tint = colors.onSurfaceVariant,
                        enabled = !closing,
                        onClick = {
                            searchOpen = !searchOpen
                            if (!searchOpen) query = ""
                        }
                    )
                }
                if (onRefresh != null) ai.antigem.ui.designsystem.DsIconButton(
                    icon = DsRoundedIcons.Refresh,
                    label = stringResource(R.string.agent_sheet_ui_refresh),
                    tint = colors.onSurfaceVariant,
                    enabled = !closing && !refreshing,
                    loading = refreshing,
                    iconSize = DsRoundedIcons.toolbarSize,
                    onClick = onRefresh
                )
            }
            if (canSearch && searchOpen) {
                DsSearchField(
                    value = query, onValueChange = { query = it },
                    placeholder = stringResource(R.string.open_code_model_sheet_search_models_or_providers),
                    clearDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
                    modifier = Modifier.padding(bottom = 12.dp).fillMaxWidth()
                )
            }
            LazyColumn(
                Modifier.fillMaxWidth().weight(1f).selectableGroup(),
                contentPadding = PaddingValues(bottom = 16.dp)
            ) {
                content(if (canSearch && searchOpen) query.trim() else "", noMatches, choose)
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
) {
    ModelChoiceSheet(onDismiss, refreshing, onRefresh, models.size) { query, noMatches, choose ->
        val shown = models.filter { modelMatches(query, it.id, it.displayName, it.description) }
        if (shown.isEmpty()) item("empty") {
            ModelChoiceMessage(if (query.isNotBlank()) noMatches else stringResource(R.string.main_ui_no_models_loaded))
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
        Modifier.fillMaxWidth().padding(top = if (first) 0.dp else AntiGemDesign.spacing.xxl, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            val color = MaterialTheme.colorScheme.onSurfaceVariant
            Text(title, Modifier.weight(1f), color = color, fontSize = 14.sp)
            Text(stringResource(R.string.main_ui_models, count), color = color, fontSize = 13.sp)
        }
        if (windows.isNotEmpty() || footer != null) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                windows.forEach { QuotaMeter(it) }
                if (windows.isNotEmpty() && footer != null) {
                    ai.antigem.ui.designsystem.DsHairlineDivider()
                }
                footer?.invoke()
            }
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
    // Zero inner radius and zero row gap preserve a continuous lazy-list group.
    Column(
        Modifier.fillMaxWidth()
            .clip(dsGroupedRowShape(index, count, AntiGemDesign.radii.cardGroup, 0.dp))
            .background(colors.surface)
            .padding(top = if (index == 0) 4.dp else 0.dp, bottom = if (index == count - 1) 4.dp else 0.dp)
    ) {
        Row(
            Modifier.fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 1.dp)
                .pressScaleFeedback(interaction, pressedScale = 0.98f)
                .clip(RoundedCornerShape(16.dp))
                .background(selectedFill)
                .selectable(
                    selected = selected,
                    enabled = enabled,
                    role = Role.RadioButton,
                    interactionSource = interaction,
                    indication = null,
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
                selected -> Icon(DsRoundedIcons.Check, null, Modifier.size(AntiGemDesign.iconSizes.md), tint = colors.onSurface)
                expandable -> Icon(
                    if (expanded) DsRoundedIcons.Up else DsRoundedIcons.Down,
                    null,
                    Modifier.size(AntiGemDesign.iconSizes.md),
                    tint = colors.onSurfaceVariant
                )
            }
        }
        if (extra != null) Box(Modifier.padding(start = AntiGemDesign.spacing.cardPadding, end = AntiGemDesign.spacing.cardPadding, bottom = AntiGemDesign.spacing.md)) { extra() }
    }
}

@Composable
fun ModelChoiceAction(label: String, icon: ImageVector = DsRoundedIcons.Add, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(top = AntiGemDesign.spacing.xxl)
            .clip(RoundedCornerShape(AntiGemDesign.radii.cardGroup)).background(MaterialTheme.colorScheme.surface)
            .clickable(role = Role.Button, onClick = onClick).heightIn(min = AntiGemDesign.sizes.listRow)
            .padding(horizontal = AntiGemDesign.spacing.lg, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, null, Modifier.size(AntiGemDesign.iconSizes.lg))
        Text(label, Modifier.weight(1f), fontSize = 16.sp, lineHeight = 21.sp)
        Icon(DsRoundedIcons.Right, null, Modifier.size(AntiGemDesign.iconSizes.md),
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
fun ModelChoiceMessage(message: String, error: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Text(
        message, color = if (error) colors.error else colors.onSurfaceVariant,
        fontSize = 14.sp, lineHeight = 20.sp, modifier = Modifier.padding(vertical = 12.dp)
    )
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
            text = window.label,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            color = muted,
            modifier = Modifier.widthIn(min = 26.dp),
            softWrap = false
        )
        DsProgress(progress = window.remaining, modifier = Modifier.weight(1f), trackHeight = 3.dp, color = color)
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
