package ai.antigem.ui.designsystem

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Measured
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.layout.VerticalAlignmentLine
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.ParentDataModifierNode
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

internal data class DsSpacedColumnParentData(
    var weight: Float = 0f,
    var fill: Boolean = true,
    var alignment: Alignment.Horizontal? = null,
    var collapsibleGap: Boolean = false
)

/**
 * 标记可折叠子项（如 [DsExpandableContent] 或 [androidx.compose.animation.AnimatedVisibility]）：
 * 在 [DsSpacedColumn] 内收缩到 0px 的过程中，相邻间距随子项高度同步归零，
 * 避免退场动画结束卸载的那一帧把整段 spacedBy 间距瞬间抽走，导致下方内容二次跳动。
 */
fun Modifier.dsCollapsibleGap(): Modifier = this.then(DsCollapsibleGapElement)

private data object DsCollapsibleGapElement : ModifierNodeElement<DsCollapsibleGapNode>() {
    override fun create(): DsCollapsibleGapNode = DsCollapsibleGapNode()
    override fun update(node: DsCollapsibleGapNode) = Unit
    override fun InspectorInfo.inspectableProperties() {
        name = "dsCollapsibleGap"
    }
}

private class DsCollapsibleGapNode : Modifier.Node(), ParentDataModifierNode {
    override fun Density.modifyParentData(parentData: Any?): Any {
        if (parentData != null && parentData !is DsSpacedColumnParentData) {
            return parentData
        }
        return ((parentData as? DsSpacedColumnParentData) ?: DsSpacedColumnParentData()).also {
            it.collapsibleGap = true
        }
    }
}

private data class DsSpacedColumnWeightElement(
    val weight: Float,
    val fill: Boolean
) : ModifierNodeElement<DsSpacedColumnWeightNode>() {
    override fun create(): DsSpacedColumnWeightNode = DsSpacedColumnWeightNode(weight, fill)
    override fun update(node: DsSpacedColumnWeightNode) {
        node.weight = weight
        node.fill = fill
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "weight"
        properties["weight"] = weight
        properties["fill"] = fill
    }
}

private class DsSpacedColumnWeightNode(
    var weight: Float,
    var fill: Boolean
) : Modifier.Node(), ParentDataModifierNode {
    override fun Density.modifyParentData(parentData: Any?): Any {
        return ((parentData as? DsSpacedColumnParentData) ?: DsSpacedColumnParentData()).also {
            it.weight = weight
            it.fill = fill
        }
    }
}

private data class DsSpacedColumnAlignElement(
    val alignment: Alignment.Horizontal
) : ModifierNodeElement<DsSpacedColumnAlignNode>() {
    override fun create(): DsSpacedColumnAlignNode = DsSpacedColumnAlignNode(alignment)
    override fun update(node: DsSpacedColumnAlignNode) {
        node.alignment = alignment
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "align"
        value = alignment
    }
}

private class DsSpacedColumnAlignNode(
    var alignment: Alignment.Horizontal
) : Modifier.Node(), ParentDataModifierNode {
    override fun Density.modifyParentData(parentData: Any?): Any {
        return ((parentData as? DsSpacedColumnParentData) ?: DsSpacedColumnParentData()).also {
            it.alignment = alignment
        }
    }
}

private object DsSpacedColumnScopeImpl : ColumnScope {
    @Stable
    override fun Modifier.weight(weight: Float, fill: Boolean): Modifier {
        require(weight > 0.0) { "invalid weight $weight; must be greater than zero" }
        return this.then(DsSpacedColumnWeightElement(weight, fill))
    }

    @Stable
    override fun Modifier.align(alignment: Alignment.Horizontal): Modifier =
        this.then(DsSpacedColumnAlignElement(alignment))

    @Stable
    override fun Modifier.alignBy(alignmentLine: VerticalAlignmentLine): Modifier = this

    @Stable
    override fun Modifier.alignBy(alignmentLineBlock: (Measured) -> Int): Modifier = this
}

/**
 * 计算每个子项前应插入的间距：
 * - 普通子项始终贡献完整 [spacingPx]；
 * - 带 [dsCollapsibleGap] 的子项贡献 `min(spacingPx, height)`；
 * - 第 i 项前间距为 `min(prefixMaxPresence, presence[i])`，确保无论可折叠项在首位、中间、末位还是多个连续折叠，
 *   卸载前后相邻间距完全连续，无二次位移。
 */
internal fun computeCollapsibleSpacedGaps(
    heights: IntArray,
    collapsibleFlags: BooleanArray,
    spacingPx: Int
): IntArray {
    val count = heights.size
    val gapsBefore = IntArray(count)
    if (count <= 1 || spacingPx <= 0) return gapsBefore
    var prefixMax = 0
    for (i in 0 until count) {
        val presence = if (collapsibleFlags[i]) minOf(spacingPx, heights[i].coerceAtLeast(0)) else spacingPx
        if (i > 0) {
            gapsBefore[i] = minOf(prefixMax, presence)
        }
        if (presence > prefixMax) {
            prefixMax = presence
        }
    }
    return gapsBefore
}

/**
 * 可折叠间距连续过渡的纵向布局容器，作为含 [DsExpandableContent] / [androidx.compose.animation.AnimatedVisibility]
 * 的 `Column(verticalArrangement = Arrangement.spacedBy(...))` 的无跳动替代方案。
 */
@Composable
fun DsSpacedColumn(
    modifier: Modifier = Modifier,
    verticalSpacing: Dp = 0.dp,
    horizontalAlignment: Alignment.Horizontal = Alignment.Start,
    content: @Composable ColumnScope.() -> Unit
) {
    Layout(
        content = { DsSpacedColumnScopeImpl.content() },
        modifier = modifier
    ) { measurables, constraints ->
        val count = measurables.size
        if (count == 0) {
            return@Layout layout(constraints.minWidth, constraints.minHeight) {}
        }

        val spacingPx = verticalSpacing.roundToPx().coerceAtLeast(0)
        val parentDatas = Array(count) { measurables[it].parentData as? DsSpacedColumnParentData }
        val collapsibleFlags = BooleanArray(count) { parentDatas[it]?.collapsibleGap == true }
        val placeables = arrayOfNulls<Placeable>(count)
        val heights = IntArray(count)

        var fixedHeight = 0
        var totalWeight = 0f
        var runningPrefixMax = 0
        var runningGapSum = 0

        for (i in 0 until count) {
            val weight = parentDatas[i]?.weight ?: 0f
            if (weight > 0f) {
                totalWeight += weight
                heights[i] = spacingPx
                if (i > 0) runningGapSum += minOf(runningPrefixMax, spacingPx)
                if (spacingPx > runningPrefixMax) runningPrefixMax = spacingPx
                continue
            }
            val estGap = if (i > 0) runningPrefixMax else 0
            val maxH = if (constraints.hasBoundedHeight) {
                (constraints.maxHeight - fixedHeight - runningGapSum - estGap).coerceAtLeast(0)
            } else {
                Constraints.Infinity
            }
            val placeable = measurables[i].measure(
                constraints.copy(minWidth = 0, minHeight = 0, maxHeight = maxH)
            )
            placeables[i] = placeable
            heights[i] = placeable.height
            fixedHeight += placeable.height
            val presence = if (collapsibleFlags[i]) minOf(spacingPx, placeable.height.coerceAtLeast(0)) else spacingPx
            if (i > 0) runningGapSum += minOf(runningPrefixMax, presence)
            if (presence > runningPrefixMax) runningPrefixMax = presence
        }

        var gapsBefore = computeCollapsibleSpacedGaps(heights, collapsibleFlags, spacingPx)
        var totalGaps = 0
        for (g in gapsBefore) totalGaps += g

        if (totalWeight > 0f) {
            val remaining = if (constraints.hasBoundedHeight) {
                (constraints.maxHeight - fixedHeight - totalGaps).coerceAtLeast(0)
            } else {
                0
            }
            var weightedCollapsible = false
            for (i in 0 until count) {
                val data = parentDatas[i] ?: continue
                if (data.weight <= 0f) continue
                val childConstraints = if (constraints.hasBoundedHeight) {
                    val allocated = (remaining * (data.weight / totalWeight)).roundToInt().coerceAtLeast(0)
                    constraints.copy(
                        minWidth = 0,
                        minHeight = if (data.fill) allocated else 0,
                        maxHeight = allocated
                    )
                } else {
                    constraints.copy(minWidth = 0, minHeight = 0, maxHeight = Constraints.Infinity)
                }
                val placeable = measurables[i].measure(childConstraints)
                placeables[i] = placeable
                heights[i] = placeable.height
                if (collapsibleFlags[i]) weightedCollapsible = true
            }
            if (weightedCollapsible) {
                gapsBefore = computeCollapsibleSpacedGaps(heights, collapsibleFlags, spacingPx)
                totalGaps = 0
                for (g in gapsBefore) totalGaps += g
            }
        }

        var contentWidth = 0
        var contentHeight = totalGaps
        for (i in 0 until count) {
            val p = placeables[i] ?: continue
            if (p.width > contentWidth) contentWidth = p.width
            contentHeight += p.height
        }

        val layoutWidth = contentWidth.coerceIn(constraints.minWidth, constraints.maxWidth)
        val layoutHeight = contentHeight.coerceIn(constraints.minHeight, constraints.maxHeight)

        layout(layoutWidth, layoutHeight) {
            var y = 0
            for (i in 0 until count) {
                y += gapsBefore[i]
                val p = placeables[i] ?: continue
                val align = parentDatas[i]?.alignment ?: horizontalAlignment
                val x = align.align(p.width, layoutWidth, layoutDirection)
                p.placeRelative(x, y)
                y += p.height
            }
        }
    }
}
