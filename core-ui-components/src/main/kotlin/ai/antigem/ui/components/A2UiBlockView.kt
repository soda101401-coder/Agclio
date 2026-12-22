package ai.antigem.ui.components

import ai.antigem.data.preferences.AppBuildConfig
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.LocalIndication
import ai.antigem.theme.pressScaleFeedback
import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.AppMotion
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsCard
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSlider
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.dsHighContrastFill
import ai.antigem.ui.designsystem.dsOnHighContrastFill
import android.content.ClipData
import android.content.ClipboardManager
import android.os.PersistableBundle
import androidx.compose.foundation.BorderStroke
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.serialization.json.JsonObject
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Optional host callback for A2UI v1.0 action payloads fired from [A2UiBlockView]. */
val LocalA2UiActionHandler = compositionLocalOf<((String) -> Unit)?> { null }

/** App-owned frame; protocol content and its layout stay in the renderer. */
@Composable
internal fun A2UiAppCard(modifier: Modifier, content: @Composable () -> Unit) {
    DsCard(
        modifier = modifier.padding(vertical = AgclioDesign.spacing.sm),
        cornerRadius = 20.dp,
        contentPadding = PaddingValues(0.dp),
        flat = true
    ) { content() }
}

@Composable
fun A2UiBlockView(
    json: String,
    complete: Boolean,
    modifier: Modifier = Modifier
) {
    if (!complete) {
        A2UiAppCard(modifier) {
            Box(Modifier.padding(AgclioDesign.spacing.md)) {
                DsLoadingRow(label = stringResource(R.string.a2ui_loading))
            }
        }
        return
    }

    val parseResult = remember(json) { parseA2UiDocumentDetailed(json) }
    val document = parseResult.document
    if (document == null) {
        Column(
            modifier = modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
        ) {
            parseResult.error?.let { err ->
                Text(
                    text = stringResource(R.string.a2ui_native_fallback, err),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = AgclioDesign.spacing.xs)
                )
            }
            CodeBlock(code = json, language = "a2ui")
        }
        return
    }

    val devDebugEnabled = AppBuildConfig.isDebug
    val context = LocalContext.current
    val actionHandler = LocalA2UiActionHandler.current
    var showRaw by remember(json) { mutableStateOf(false) }
    val formValues = remember(json) { mutableStateMapOf<String, Any>() }
    var pendingLocalAction by remember(json) { mutableStateOf<String?>(null) }
    var handedOff by remember(json) { mutableStateOf(false) }
    var copied by remember(json) { mutableStateOf(false) }

    val dispatchNativeAction: (String) -> Unit = { actionName ->
        val payload = a2UiActionPayload(document.surfaceId, actionName, formValues)
        copied = false
        pendingLocalAction = if (actionHandler == null) payload else null
        handedOff = false
        if (actionHandler != null) {
            actionHandler.invoke(payload)
            handedOff = true
        }
    }

    val scheme = MaterialTheme.colorScheme
    val cardGroups = remember(document.blocks, devDebugEnabled, showRaw) {
        if (devDebugEnabled && showRaw) listOf(document.blocks) else splitA2UiCardGroups(document.blocks)
    }
    val firstRegularIdx = cardGroups.indexOfFirst { it.singleOrNull() !is A2UiNode.Table }
    val lastRegularIdx = cardGroups.indexOfLast { it.singleOrNull() !is A2UiNode.Table }

    val chatStyle = LocalChatVisualStyle.current.tokens()
    val renderGroup: @Composable (Int, List<A2UiNode>, Modifier) -> Unit = { groupIdx, groupBlocks, cardMod ->
        val standaloneTable = if (!(devDebugEnabled && showRaw)) {
            groupBlocks.singleOrNull() as? A2UiNode.Table
        } else null
        val tableHeaderTitle = if (standaloneTable != null && firstRegularIdx == -1 && groupIdx == 0) document.title else null
        val tableHeaderSubtitle = if (standaloneTable != null && firstRegularIdx == -1 && groupIdx == 0) document.subtitle else null
        if (standaloneTable != null && chatStyle?.bareTable == true) {
            Box(modifier = cardMod.padding(vertical = AgclioDesign.spacing.sm)) {
                A2UiCardEnter {
                    A2UiTableView(
                        node = standaloneTable,
                        fullBleedCard = false,
                        title = tableHeaderTitle,
                        subtitle = tableHeaderSubtitle
                    )
                }
            }
        } else {
            A2UiAppCard(cardMod) {
                A2UiCardEnter {
                    if (standaloneTable != null) {
                        A2UiTableView(
                            node = standaloneTable,
                            fullBleedCard = true,
                            title = tableHeaderTitle,
                            subtitle = tableHeaderSubtitle
                        )
                    } else {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        val isHeaderCard = groupIdx == firstRegularIdx || (devDebugEnabled && showRaw)
                        val hasTitle = isHeaderCard && !document.title.isNullOrBlank()
                        val hasSubtitle = isHeaderCard && !document.subtitle.isNullOrBlank()
                        if (hasTitle || hasSubtitle || (isHeaderCard && showRaw)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(3.dp)
                                ) {
                                    if (hasTitle) {
                                        Text(
                                            text = document.title.orEmpty(),
                                            fontSize = 17.sp,
                                            lineHeight = 22.sp,
                                            letterSpacing = (-0.25).sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = scheme.onSurface,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    if (hasSubtitle) {
                                        Text(
                                            text = document.subtitle.orEmpty(),
                                            fontSize = 12.5.sp,
                                            lineHeight = 17.sp,
                                            color = scheme.onSurfaceVariant
                                        )
                                    }
                                }
                                if (devDebugEnabled && isHeaderCard) {
                                    DsIconButton(
                                        icon = if (showRaw) DsRoundedIcons.Eye else DsRoundedIcons.Code,
                                        label = stringResource(if (showRaw) R.string.a2ui_view_surface else R.string.a2ui_view_json),
                                        onClick = { showRaw = !showRaw },
                                        modifier = Modifier.size(28.dp).alpha(if (showRaw) 1f else 0.45f)
                                    )
                                }
                            }
                        }

                        if (devDebugEnabled && showRaw) {
                            CodeBlock(code = json, language = "json", modifier = Modifier.fillMaxWidth())
                        } else {
                            groupBlocks.forEachIndexed { idx, node ->
                                if (idx > 0 && node.isMajorVisualSection() && groupBlocks[idx - 1].isMajorVisualSection()) {
                                    DsHairlineDivider(modifier = Modifier.padding(vertical = 2.dp))
                                }
                                A2UiNodeView(
                                    node = node,
                                    initialDataModel = document.initialDataModel,
                                    formValues = formValues,
                                    onAction = dispatchNativeAction
                                )
                            }
                            if (groupIdx == lastRegularIdx) {
                                if (handedOff || pendingLocalAction != null) {
                                    Text(
                                        text = stringResource(
                                            when {
                                                handedOff -> R.string.a2ui_action_handed_off
                                                copied -> R.string.a2ui_native_copied
                                                else -> R.string.a2ui_action_local_only
                                            }
                                        ),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = scheme.onSurfaceVariant
                                    )
                                }
                                pendingLocalAction?.let { payload ->
                                    DsButton(
                                        text = stringResource(R.string.a2ui_action_copy),
                                        onClick = {
                                            val clipboard = context.getSystemService(ClipboardManager::class.java)
                                            if (clipboard != null) {
                                                val clip = ClipData.newPlainText(context.getString(R.string.a2ui_action_copy), payload)
                                                clip.description.extras = PersistableBundle().apply {
                                                    putBoolean("android.content.extra.IS_SENSITIVE", true)
                                                }
                                                clipboard.setPrimaryClip(clip)
                                                copied = true
                                            }
                                        },
                                        kind = DsButtonKind.TEXT,
                                        size = DsButtonSize.COMPACT
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    }

    if (cardGroups.size <= 1) {
        renderGroup(0, cardGroups.firstOrNull().orEmpty(), modifier)
    } else {
        Column(
            modifier = modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            cardGroups.forEachIndexed { idx, groupBlocks ->
                renderGroup(idx, groupBlocks, Modifier.fillMaxWidth())
            }
        }
    }
}

/**
 * Splits any [A2UiNode.Table] out of a multi-block card into its own standalone full-bleed card,
 * preserving block order so tables never get squeezed inside another card's horizontal padding.
 */
internal fun splitA2UiCardGroups(blocks: List<A2UiNode>): List<List<A2UiNode>> {
    if (blocks.size <= 1 || blocks.none { it is A2UiNode.Table }) return listOf(blocks)
    val groups = mutableListOf<List<A2UiNode>>()
    val current = mutableListOf<A2UiNode>()
    for (node in blocks) {
        if (node is A2UiNode.Table) {
            if (current.isNotEmpty()) {
                groups += current.toList()
                current.clear()
            }
            groups += listOf(node)
        } else {
            current += node
        }
    }
    if (current.isNotEmpty()) groups += current.toList()
    return groups
}

@Composable
private fun A2UiNodeView(
    node: A2UiNode,
    initialDataModel: JsonObject,
    formValues: MutableMap<String, Any>,
    onAction: (String) -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    when (node) {
        is A2UiNode.Metrics -> A2UiMetricsRow(node.items)
        is A2UiNode.ProgressList -> A2UiProgressListView(node.items)
        is A2UiNode.StatusList -> A2UiStatusListView(node.items)
        is A2UiNode.BarChart -> A2UiChartView(node)
        is A2UiNode.Callout -> A2UiCalloutView(node)
        is A2UiNode.KeyValue -> A2UiKeyValueView(node.items)
        is A2UiNode.Table -> A2UiTableView(node)
        is A2UiNode.Compare -> A2UiCompareView(node)
        is A2UiNode.Diff -> A2UiDiffView(node)
        is A2UiNode.Timeline -> A2UiTimelineView(node)
        is A2UiNode.Gauge -> A2UiGaugeView(node)
        is A2UiNode.Steps -> A2UiStepsView(node)
        is A2UiNode.Heatmap -> A2UiHeatmapView(node)
        is A2UiNode.TextBlock -> A2UiTextView(
            node = node,
            resolvedText = resolveLiveText(node.template, node.text, initialDataModel, formValues)
        )
        A2UiNode.Divider -> DsHairlineDivider()
        is A2UiNode.IconBlock -> {
            val iconTint = if (node.tone == A2UiTone.DEFAULT) scheme.onSurfaceVariant else toneAccentColor(node.tone)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = resolveA2UiIcon(node.name),
                    contentDescription = node.label ?: node.name,
                    tint = iconTint,
                    modifier = Modifier.size(node.sizeDp.dp)
                )
                if (!node.label.isNullOrBlank()) {
                    Text(
                        text = node.label,
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurface
                    )
                }
            }
        }
        is A2UiNode.RowGroup -> {
            val useEqualGrid = node.children.size in 2..3 &&
                node.children.none { it is A2UiNode.ButtonBlock }
            if (useEqualGrid) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    node.children.forEach { child ->
                        Box(modifier = Modifier.weight(1f)) {
                            A2UiNodeView(child, initialDataModel, formValues, onAction)
                        }
                    }
                }
            } else {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    node.children.forEach { child ->
                        A2UiNodeView(child, initialDataModel, formValues, onAction)
                    }
                }
            }
        }
        is A2UiNode.ButtonBlock -> {
            val buttonKind = when (node.variant) {
                "danger", "destructive" -> DsButtonKind.DANGER
                "soft", "ghost", "text" -> DsButtonKind.TEXT
                "outline", "secondary" -> DsButtonKind.SECONDARY
                else -> if (node.primary) DsButtonKind.PRIMARY else DsButtonKind.SECONDARY
            }
            DsButton(
                text = node.label,
                onClick = { onAction(node.actionName) },
                kind = buttonKind,
                size = DsButtonSize.COMPACT
            )
        }
        is A2UiNode.TextFieldBlock -> {
            val key = node.bindPath ?: node.id
            var value by remember(node.id, node.initialValue) {
                mutableStateOf(node.initialValue).also { formValues[key] = node.initialValue }
            }
            DsTextField(
                value = value,
                onValueChange = {
                    value = it
                    formValues[key] = it
                },
                label = node.label,
                placeholder = node.placeholder,
                singleLine = !node.multiline,
                minLines = if (node.multiline) 3 else 1,
                modifier = Modifier.fillMaxWidth()
            )
        }
        is A2UiNode.SwitchBlock -> {
            val key = node.bindPath ?: node.id
            var checked by remember(node.id, node.initialChecked) {
                mutableStateOf(node.initialChecked).also { formValues[key] = node.initialChecked }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(AgclioDesign.radii.md))
                    .clickable {
                        checked = !checked
                        formValues[key] = checked
                    }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(
                    modifier = Modifier.weight(1f).padding(end = AgclioDesign.spacing.md),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = node.label,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        color = scheme.onSurface
                    )
                    if (!node.description.isNullOrBlank()) {
                        Text(
                            text = node.description,
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant
                        )
                    }
                }
                DsSwitch(
                    checked = checked,
                    onCheckedChange = {
                        checked = it
                        formValues[key] = it
                    }
                )
            }
        }
        is A2UiNode.CheckBoxBlock -> {
            val key = node.bindPath ?: node.id
            var checked by remember(node.id, node.initialChecked) {
                mutableStateOf(node.initialChecked).also { formValues[key] = node.initialChecked }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                    .clickable {
                        checked = !checked
                        formValues[key] = checked
                    }
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                DsCheckbox(
                    checked = checked,
                    onCheckedChange = {
                        checked = it
                        formValues[key] = it
                    }
                )
                Text(
                    text = node.label,
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurface
                )
            }
        }
        is A2UiNode.SliderBlock -> {
            val key = node.bindPath ?: node.id
            var current by remember(node.id, node.initialValue) {
                mutableFloatStateOf(node.initialValue.toFloat()).also { formValues[key] = node.initialValue }
            }
            val steps = remember(node.min, node.max, node.step) {
                val s = node.step
                if (s != null && s > 0.0 && node.max > node.min) {
                    ((node.max - node.min) / s).roundToInt().minus(1).coerceIn(0, 100)
                } else 0
            }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = node.label.orEmpty(),
                        fontSize = 13.sp,
                        color = scheme.onSurfaceVariant
                    )
                    Text(
                        text = formatNumber(current.toDouble()),
                        fontSize = 22.sp,
                        letterSpacing = (-0.4).sp,
                        fontWeight = FontWeight.Bold,
                        color = scheme.onSurface,
                        style = MaterialTheme.typography.titleLarge.copy(fontFeatureSettings = "tnum")
                    )
                }
                DsSlider(
                    value = current.coerceIn(node.min.toFloat(), node.max.toFloat()),
                    onValueChange = { raw ->
                        val snapped = if (node.step != null && node.step > 0.0) {
                            val n = ((raw - node.min) / node.step).roundToInt()
                            (node.min + n * node.step).toFloat().coerceIn(node.min.toFloat(), node.max.toFloat())
                        } else raw
                        current = snapped
                        formValues[key] = snapped.toDouble()
                    },
                    valueRange = node.min.toFloat()..node.max.toFloat(),
                    steps = steps,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
        is A2UiNode.ChoicePickerBlock -> {
            val key = node.bindPath ?: node.id
            var selected by remember(node.id, node.initialSelections) {
                mutableStateOf(node.initialSelections.toSet()).also {
                    formValues[key] = if (node.multiSelect) node.initialSelections else (node.initialSelections.firstOrNull().orEmpty())
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!node.label.isNullOrBlank()) {
                    Text(
                        text = node.label,
                        style = MaterialTheme.typography.labelLarge,
                        color = scheme.onSurface
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    node.options.forEach { opt ->
                        val isSelected = opt.value in selected
                        val pillInteraction = remember { MutableInteractionSource() }
                        val pillShape = RoundedCornerShape(AgclioDesign.radii.pill)
                        Surface(
                            shape = pillShape,
                            color = if (isSelected) dsHighContrastFill() else Color.Transparent,
                            border = if (isSelected) null else BorderStroke(AgclioDesign.borders.hairline, scheme.outlineVariant),
                            modifier = Modifier
                                .pressScaleFeedback(pillInteraction)
                                .clip(pillShape)
                                .clickable(
                                    interactionSource = pillInteraction,
                                    indication = LocalIndication.current
                                ) {
                                selected = if (node.multiSelect) {
                                    if (isSelected) selected - opt.value else selected + opt.value
                                } else {
                                    setOf(opt.value)
                                }
                                formValues[key] = if (node.multiSelect) selected.toList() else selected.firstOrNull().orEmpty()
                            }
                        ) {
                            Text(
                                text = opt.label,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                color = if (isSelected) dsOnHighContrastFill() else scheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 13.dp, vertical = 7.dp)
                            )
                        }
                    }
                }
            }
        }
        is A2UiNode.TabsBlock -> {
            var activeIdx by remember(node.id) { mutableIntStateOf(0) }
            Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
                // Modern segmented pill tab bar
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(AgclioDesign.radii.pill))
                        .background(scheme.surfaceVariant.copy(alpha = 0.55f))
                        .padding(3.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        node.tabs.forEachIndexed { idx, tab ->
                            val active = idx == activeIdx
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(AgclioDesign.radii.pill))
                                    .background(if (active) dsHighContrastFill() else Color.Transparent)
                                    .clickable { activeIdx = idx }
                                    .padding(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Text(
                                    text = tab.title,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                                    color = if (active) dsOnHighContrastFill() else scheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
                node.tabs.getOrNull(activeIdx)?.children?.forEach { child ->
                    A2UiNodeView(child, initialDataModel, formValues, onAction)
                }
            }
        }
    }
}

private fun A2UiNode.isMajorVisualSection(): Boolean =
    this is A2UiNode.Metrics ||
        this is A2UiNode.BarChart ||
        this is A2UiNode.ProgressList ||
        this is A2UiNode.StatusList ||
        this is A2UiNode.Table ||
        this is A2UiNode.Compare ||
        this is A2UiNode.Diff ||
        this is A2UiNode.Timeline ||
        this is A2UiNode.Gauge ||
        this is A2UiNode.Steps ||
        this is A2UiNode.Heatmap ||
        this is A2UiNode.KeyValue

/**
 * One shared entrance for every structured card: fade plus a 12dp rise, once, honoring the
 * app's reduced-motion policy. Nothing animates on later recompositions.
 */
@Composable
private fun A2UiCardEnter(content: @Composable () -> Unit) {
    val reduced = AgclioDesign.reducedMotion
    val progress = remember { Animatable(if (reduced) 1f else 0f) }
    val rise = AgclioDesign.spacing.md
    LaunchedEffect(reduced) {
        if (reduced) {
            progress.snapTo(1f)
        } else if (progress.value < 1f) {
            progress.animateTo(1f, animationSpec = AppMotion.standardTween())
        }
    }
    Box(
        Modifier.graphicsLayer {
            val fraction = if (reduced) 1f else progress.value
            alpha = fraction
            translationY = (1f - fraction) * rise.toPx()
        }
    ) { content() }
}

@Composable
private fun A2UiTextView(node: A2UiNode.TextBlock, resolvedText: String = node.text) {
    val scheme = MaterialTheme.colorScheme
    val isCode = node.style == "code" || node.style == "mono"
    val isMuted = node.style == "muted" || node.style == "caption" || node.style == "subtitle"
    val style = when (node.style) {
        "h1" -> MaterialTheme.typography.titleLarge
        "h2" -> MaterialTheme.typography.titleMedium
        "h3", "heading" -> MaterialTheme.typography.titleSmall
        else -> if (isMuted) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium
    }
    val weight = when (node.style) {
        "h1", "h2", "h3", "heading", "strong", "bold" -> FontWeight.SemiBold
        else -> FontWeight.Normal
    }
    Text(
        text = resolvedText,
        style = style,
        fontFamily = if (isCode) FontFamily.Monospace else null,
        fontWeight = weight,
        color = if (isMuted) scheme.onSurfaceVariant else scheme.onSurface
    )
}

@Composable
internal fun toneForegroundColor(tone: A2UiTone): Color = when (tone) {
    A2UiTone.DEFAULT -> MaterialTheme.colorScheme.onSurface
    A2UiTone.SUCCESS -> AppColors.success
    A2UiTone.INFO -> AppColors.info
    A2UiTone.WARNING -> AppColors.warning
    A2UiTone.ERROR -> AppColors.danger
}

@Composable
internal fun toneAccentColor(tone: A2UiTone): Color = when (tone) {
    A2UiTone.DEFAULT -> MaterialTheme.colorScheme.primary
    A2UiTone.SUCCESS -> AppColors.success
    A2UiTone.INFO -> AppColors.info
    A2UiTone.WARNING -> AppColors.warning
    A2UiTone.ERROR -> AppColors.danger
}

@Composable
internal fun toneContainerColor(tone: A2UiTone): Color = when (tone) {
    A2UiTone.DEFAULT -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
    A2UiTone.SUCCESS -> AppColors.successContainer
    A2UiTone.INFO -> AppColors.infoContainer
    A2UiTone.WARNING -> AppColors.warningContainer
    A2UiTone.ERROR -> AppColors.dangerContainer
}

internal fun toneIcon(tone: A2UiTone): ImageVector = when (tone) {
    A2UiTone.SUCCESS -> DsRoundedIcons.Success
    A2UiTone.ERROR -> DsRoundedIcons.Error
    A2UiTone.WARNING -> DsRoundedIcons.Warning
    A2UiTone.INFO -> DsRoundedIcons.About
    A2UiTone.DEFAULT -> DsRoundedIcons.About
}

/** Maps official A2UI / Material Symbols / Lucide icon names to Agclio's hollow-stroke icon set. */
internal fun resolveA2UiIcon(rawName: String): ImageVector {
    val key = rawName.trim().lowercase().replace("_", "").replace("-", "").replace(" ", "")
    return when (key) {
        "check", "done", "checkmark" -> DsRoundedIcons.Check
        "checkcircle", "success", "verified", "taskalt" -> DsRoundedIcons.Success
        "close", "cancel", "clear", "x" -> DsRoundedIcons.Close
        "error", "erroroutline", "dangerous", "fail", "failed" -> DsRoundedIcons.Error
        "warning", "warningamber", "alert", "alerttriangle", "reportproblem" -> DsRoundedIcons.Warning
        "info", "infooutline", "about", "help", "helpoutline" -> DsRoundedIcons.About
        "search", "find", "magnifyingglass" -> DsRoundedIcons.Search
        "settings", "cog", "gear", "tune" -> DsRoundedIcons.Settings
        "home", "house" -> DsRoundedIcons.Home
        "account", "accountcircle", "person", "user", "profile" -> DsRoundedIcons.Account
        "chat", "message", "comment", "forum" -> DsRoundedIcons.Chat
        "code", "developer", "brackets" -> DsRoundedIcons.Code
        "terminal", "console", "shell", "cli" -> DsRoundedIcons.Terminal
        "folder", "directory" -> DsRoundedIcons.Folder
        "folderopen" -> DsRoundedIcons.FolderOpen
        "file", "document", "description", "article", "note" -> DsRoundedIcons.File
        "link", "url", "chain" -> DsRoundedIcons.Link
        "openinnew", "external", "externallink", "launch" -> DsRoundedIcons.External
        "lock", "locked", "private" -> DsRoundedIcons.Lock
        "unlock", "lockopen", "public" -> DsRoundedIcons.Unlock
        "security", "shield", "verifieduser" -> DsRoundedIcons.Security
        "play", "playarrow", "start", "run" -> DsRoundedIcons.Play
        "stop", "square" -> DsRoundedIcons.Stop
        "refresh", "reload", "sync", "autorenew" -> DsRoundedIcons.Refresh
        "download", "filedownload" -> DsRoundedIcons.Download
        "upload", "fileupload" -> DsRoundedIcons.Upload
        "share", "iosshare" -> DsRoundedIcons.Share
        "save", "bookmark" -> DsRoundedIcons.Save
        "history", "clock", "schedule", "time" -> DsRoundedIcons.History
        "pin", "pushpin", "locationon", "place", "map" -> DsRoundedIcons.Pin
        "archive", "inbox" -> DsRoundedIcons.Archive
        "edit", "pencil", "create" -> DsRoundedIcons.Edit
        "delete", "trash", "removebin" -> DsRoundedIcons.Delete
        "copy", "contentcopy" -> DsRoundedIcons.Copy
        "add", "plus" -> DsRoundedIcons.Add
        "remove", "minus" -> DsRoundedIcons.Remove
        "send", "arrowupward", "arrowup" -> DsRoundedIcons.Send
        "arrowdown", "arrowdownward" -> DsRoundedIcons.ArrowDown
        "arrowback", "back", "chevronleft" -> DsRoundedIcons.Back
        "arrowforward", "forward", "chevronright" -> DsRoundedIcons.Forward
        "cloud", "weather" -> DsRoundedIcons.Cloud
        "server", "database", "storage", "dns" -> DsRoundedIcons.Server
        "device", "phone", "smartphone", "mobile" -> DsRoundedIcons.Device
        "network", "wifi", "signal" -> DsRoundedIcons.Network
        "notifications", "bell", "alarm" -> DsRoundedIcons.Notifications
        "camera", "photocamera" -> DsRoundedIcons.Camera
        "image", "photo", "gallery" -> DsRoundedIcons.Image
        "mic", "microphone", "audio" -> DsRoundedIcons.Mic
        "wallet", "payment", "creditcard", "attachmoney", "money" -> DsRoundedIcons.Wallet
        "agent", "sparkle", "sparkles", "autoawesome", "star", "ai", "smarttoy" -> DsRoundedIcons.Agent
        "book", "books", "skills", "menubook", "school" -> DsRoundedIcons.Skills
        "memory", "brain", "psychology" -> DsRoundedIcons.Memory
        "branch", "gitbranch", "merge" -> DsRoundedIcons.Branch
        "diff", "compare" -> DsRoundedIcons.Diff
        "grid", "dashboard", "apps" -> DsRoundedIcons.Grid
        "list", "menu", "formatlistbulleted" -> DsRoundedIcons.List
        "sort", "filter", "filterlist" -> DsRoundedIcons.Sort
        "eye", "visibility", "preview" -> DsRoundedIcons.Eye
        "eyeoff", "visibilityoff" -> DsRoundedIcons.EyeOff
        "theme", "darkmode", "moon", "nightlight" -> DsRoundedIcons.Theme
        "appearance", "palette", "sliders" -> DsRoundedIcons.Appearance
        "model", "cube", "box", "deployedcode" -> DsRoundedIcons.Model
        "mcp", "plug", "extension", "puzzle" -> DsRoundedIcons.Mcp
        else -> DsRoundedIcons.Agent
    }
}

internal fun formatFraction(value: Double, max: Double): String =
    "${formatNumber(value)}/${formatNumber(max)}"

internal fun formatNumber(value: Double): String {
    val rounded = value.toLong()
    return if (kotlin.math.abs(value - rounded.toDouble()) < 1e-6) {
        rounded.toString()
    } else {
        "%.1f".format(java.util.Locale.US, value)
    }
}
