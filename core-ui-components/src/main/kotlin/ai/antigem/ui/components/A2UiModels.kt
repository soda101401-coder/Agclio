package ai.antigem.ui.components

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import kotlinx.serialization.json.JsonObject
import kotlin.math.max
import kotlin.math.min

enum class A2UiTone {
    DEFAULT,
    SUCCESS,
    INFO,
    WARNING,
    ERROR;

    companion object {
        fun parse(raw: String?): A2UiTone = when (raw?.trim()?.lowercase()) {
            "success", "ok", "pass", "passed", "done", "good", "green", "positive" -> SUCCESS
            "info", "running", "active", "progress", "in_progress", "blue", "primary" -> INFO
            "warn", "warning", "caution", "pending", "amber", "yellow" -> WARNING
            "error", "fail", "failed", "danger", "bad", "red", "negative", "critical" -> ERROR
            else -> DEFAULT
        }
    }
}

enum class A2UiChartType {
    BAR,
    HORIZONTAL_BAR,
    STACKED_BAR,
    LINE,
    AREA,
    PIE,
    DONUT,
    RADAR;

    companion object {
        fun parse(raw: String?): A2UiChartType = parseOrNull(raw) ?: BAR

        internal fun parseOrNull(raw: String?): A2UiChartType? = when (raw?.trim()?.lowercase()) {
            "bar", "bar_chart", "barchart", "chart" -> BAR
            "horizontal_bar", "horizontalbar", "hbar", "bar_horizontal" -> HORIZONTAL_BAR
            "stacked_bar", "stackedbar", "stacked", "stack_bar", "stack" -> STACKED_BAR
            "line", "line_chart", "linechart", "trend" -> LINE
            "area", "area_chart", "areachart" -> AREA
            "pie", "pie_chart", "piechart" -> PIE
            "donut", "doughnut", "donut_chart", "donutchart", "ring" -> DONUT
            "radar", "radar_chart", "radarchart", "spider" -> RADAR
            else -> null
        }
    }
}

data class A2UiDocument(
    val surfaceId: String = "default",
    val title: String? = null,
    val subtitle: String? = null,
    val blocks: List<A2UiNode> = emptyList(),
    val initialDataModel: JsonObject = JsonObject(emptyMap())
)

data class A2UiChoiceOption(
    val value: String,
    val label: String
)

data class A2UiTabItem(
    val title: String,
    val children: List<A2UiNode>
)

sealed class A2UiNode {
    data class Metrics(val items: List<MetricItem>) : A2UiNode()
    data class ProgressList(val items: List<ProgressItem>) : A2UiNode()
    data class StatusList(val items: List<StatusItem>) : A2UiNode()
    data class BarChart(
        val title: String? = null,
        val categories: List<String>,
        val series: List<BarSeries>,
        val chartType: A2UiChartType = A2UiChartType.BAR
    ) : A2UiNode()

    data class Callout(
        val tone: A2UiTone,
        val title: String? = null,
        val text: String
    ) : A2UiNode()

    data class KeyValue(val items: List<Pair<String, String>>) : A2UiNode()

    data class Table(
        val columns: List<String> = emptyList(),
        val rows: List<List<String>> = emptyList(),
        val caption: String? = null,
        val richRows: List<List<A2UiTableCell>> = emptyList(),
        val sortable: Boolean = false
    ) : A2UiNode()

    /** Two values side by side: a headline number, its replacement, and the delta between them. */
    data class Compare(
        val items: List<CompareItem>,
        val title: String? = null,
    ) : A2UiNode()

    /** Per-file added/removed counts with proportional bars, like a git diff summary. */
    data class Diff(
        val items: List<DiffItem>,
        val title: String? = null,
    ) : A2UiNode()

    /** Vertical commit/history timeline: dot, title, meta line, optional status tag. */
    data class Timeline(
        val items: List<TimelineItem>,
        val title: String? = null,
    ) : A2UiNode()

    /** One headline value in a ring (defaults to 0–100%), with the figure's meaning beside it. */
    data class Gauge(
        val value: Double,
        val label: String,
        val caption: String? = null,
        val tone: A2UiTone = A2UiTone.DEFAULT,
        val min: Double = 0.0,
        val max: Double = 100.0,
        val display: String? = null,
    ) : A2UiNode()

    /** Ordered stages (修改 → 检查 → 提交 → 推送) with done/current/pending state. */
    data class Steps(
        val items: List<StepItem>,
        val title: String? = null,
    ) : A2UiNode()

    /** Dense value grid: one cell per file/day, tinted by magnitude. */
    data class Heatmap(
        val values: List<Double>,
        val columns: Int = 7,
        val caption: String? = null,
        val rowLabels: List<String> = emptyList(),
        val colLabels: List<String> = emptyList(),
        val unit: String? = null,
    ) : A2UiNode()
    data class TextBlock(
        val text: String,
        val style: String = "body",
        val template: String? = null
    ) : A2UiNode()

    data object Divider : A2UiNode()

    // Official A2UI v1.0 Basic Catalog interactive & display nodes
    data class RowGroup(val children: List<A2UiNode>) : A2UiNode()
    data class IconBlock(
        val name: String,
        val label: String? = null,
        val tone: A2UiTone = A2UiTone.DEFAULT,
        val sizeDp: Int = 20
    ) : A2UiNode()

    data class ButtonBlock(
        val id: String,
        val label: String,
        val primary: Boolean = false,
        val actionName: String = "click",
        val variant: String? = null
    ) : A2UiNode()

    data class TextFieldBlock(
        val id: String,
        val label: String? = null,
        val initialValue: String = "",
        val placeholder: String? = null,
        val bindPath: String? = null,
        val multiline: Boolean = false
    ) : A2UiNode()

    data class CheckBoxBlock(
        val id: String,
        val label: String,
        val initialChecked: Boolean = false,
        val bindPath: String? = null
    ) : A2UiNode()

    data class SwitchBlock(
        val id: String,
        val label: String,
        val initialChecked: Boolean = false,
        val bindPath: String? = null,
        val description: String? = null
    ) : A2UiNode()

    data class SliderBlock(
        val id: String,
        val label: String? = null,
        val initialValue: Double = 0.0,
        val min: Double = 0.0,
        val max: Double = 100.0,
        val step: Double? = null,
        val bindPath: String? = null
    ) : A2UiNode()

    data class ChoicePickerBlock(
        val id: String,
        val label: String? = null,
        val options: List<A2UiChoiceOption>,
        val initialSelections: List<String> = emptyList(),
        val multiSelect: Boolean = false,
        val bindPath: String? = null
    ) : A2UiNode()

    data class TabsBlock(
        val id: String,
        val tabs: List<A2UiTabItem>
    ) : A2UiNode()
}

data class MetricItem(
    val label: String,
    val value: String,
    val tone: A2UiTone = A2UiTone.DEFAULT,
    val caption: String? = null
)

data class ProgressItem(
    val label: String,
    val value: Double,
    val max: Double,
    val displayText: String? = null,
    val tone: A2UiTone = A2UiTone.SUCCESS
)

data class StatusItem(
    val status: A2UiTone,
    val title: String,
    val detail: String? = null,
    val badge: String? = null
)

data class BarSeries(
    val name: String,
    val values: List<Double>,
    val tone: A2UiTone? = null
)

data class A2UiTableCell(
    val text: String,
    val badge: String? = null,
    val tone: A2UiTone = A2UiTone.DEFAULT,
    val delta: String? = null,
    val deltaTone: A2UiTone? = null,
    val progress: Double? = null,
    val progressMax: Double = 100.0,
    val sparkline: List<Double> = emptyList(),
    val numeric: Boolean = false,
) {
    val isRich: Boolean
        get() = badge != null ||
            tone != A2UiTone.DEFAULT ||
            delta != null ||
            progress != null ||
            sparkline.isNotEmpty() ||
            numeric

    val displayText: String
        get() = text.ifBlank { badge.orEmpty() }
}

data class CompareItem(
    val label: String,
    val before: String,
    val after: String,
    val delta: String? = null,
    val tone: A2UiTone = A2UiTone.SUCCESS,
)

data class DiffItem(
    val name: String,
    val added: Int = 0,
    val removed: Int = 0,
)

data class TimelineItem(
    val title: String,
    val meta: String? = null,
    val status: String? = null,
)

data class StepItem(
    val label: String,
    /** done | current | pending */
    val state: String = "done",
)
