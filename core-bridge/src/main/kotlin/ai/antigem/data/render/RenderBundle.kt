package ai.antigem.data.render

import android.content.Context
import android.content.SharedPreferences
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private const val MERMAID_VERSION = "10.9.8"

/**
 * Built-in chat rendering capabilities that can be toggled independently in Settings → Chat → Content rendering.
 * Zero external download bundles: A2UI, HTML interactive UI, and chemistry are native/built-in,
 * while Mermaid loads its single pinned JS file on demand.
 */
enum class RenderComponent(
    val id: String,
    val title: String,
    val summary: String,
    val version: String
) {
    A2UI("a2ui", "A2UI v1.0", "```a2ui blocks: native Compose cards, metrics, charts, and tables", "1.0"),
    MERMAID("mermaid", "Mermaid diagrams", "```mermaid blocks: flowcharts, sequences, architectures, and state diagrams", MERMAID_VERSION),
    INTERACTIVE_UI("interactive_ui", "HTML interactive UI", "```interactive_ui blocks: interactive HTML/SVG/Canvas widgets, plots, geometry, physics, and live_preview", "built in"),
    CHEM("chem", "Chemical equations", "\\ce{…} reactions and formulas inside \$…\$, drawn natively", "built in");
}

/**
 * Manages built-in chat rendering toggles and builds the concise format section injected into agent prompts.
 */
object RenderBundle {
    const val MERMAID_CDN = "https://cdn.jsdelivr.net/npm/mermaid@${MERMAID_VERSION}/dist/mermaid.min.js"

    private var sp: SharedPreferences? = null

    private val _active = MutableStateFlow<Set<RenderComponent>>(emptySet())
    /** Currently enabled rendering components. */
    val active: StateFlow<Set<RenderComponent>> = _active.asStateFlow()

    private val _tellAgents = MutableStateFlow(true)
    /** Master switch: tell agents in the first message which visual blocks this chat renders. */
    val tellAgents: StateFlow<Boolean> = _tellAgents.asStateFlow()

    fun init(context: Context) {
        if (sp != null) return
        val app = context.applicationContext
        val p = app.getSharedPreferences("render_bundle", Context.MODE_PRIVATE)
        // Built-in general visual renderers start on so new users get visual responses out of the box,
        // each independently toggleable in Settings; chemistry stays opt-in.
        _active.value = RenderComponent.entries.filter {
            val defaultOn = it == RenderComponent.A2UI ||
                it == RenderComponent.MERMAID ||
                it == RenderComponent.INTERACTIVE_UI
            p.getBoolean("on_${it.id}", defaultOn)
        }.toSet()
        _tellAgents.value = p.getBoolean("tell_agents", true)
        sp = p
    }

    fun isActive(c: RenderComponent): Boolean = c in _active.value

    fun setEnabled(c: RenderComponent, on: Boolean) {
        _active.value = if (on) _active.value + c else _active.value - c
        sp?.edit()?.putBoolean("on_${c.id}", on)?.apply()
    }

    fun setTellAgents(on: Boolean) {
        _tellAgents.value = on
        sp?.edit()?.putBoolean("tell_agents", on)?.apply()
    }

    /** WebViewClient with renderer-crash protection for inline diagram WebViews. */
    fun webViewClient(allowNetwork: Boolean): WebViewClient = object : WebViewClient() {
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            ai.antigem.data.remote.DataUiBridge.onWebViewRendererGone?.invoke(view)
            return true
        }
    }

    /**
     * The first-message section for chats: tells agents which visual blocks are enabled and when to use them.
     * Returns null when the master switch is off or no component is enabled.
     */
    fun promptSection(@Suppress("UNUSED_PARAMETER") canReadFiles: Boolean = false): String? {
        if (!_tellAgents.value) return null
        val on = _active.value
        if (on.isEmpty()) return null
        val lines = mutableListOf<String>()
        val routingHints = buildList {
            if (RenderComponent.A2UI in on) add("a2ui for metrics/charts/tables/comparisons/status")
            if (RenderComponent.MERMAID in on) add("mermaid for flows/architectures/sequences/states")
            if (RenderComponent.INTERACTIVE_UI in on) {
                add("interactive_ui for interactive widgets/demos, math plots, geometry, physics, circuits, or bespoke HTML/SVG/Canvas")
            }
        }
        if (routingHints.isNotEmpty()) {
            lines += "- Visual choice (use proactively when visuals clarify the answer—don't wait to be asked; skip for simple prose or without real data): " +
                routingHints.joinToString(", ") + "."
        }
        if (RenderComponent.A2UI in on) lines += """
            - a2ui JSON: {"title?":"…","subtitle?":"…","blocks":[...]} (also supports A2UI v1.0). Tones: default|info|success|warning|error.
              metrics: items[{label,value,caption?,tone?}]. keyValue: items[{label,value}] (or data:{k:v}).
              status: items[{title,status,detail?,badge?}]. progress: items[{label,value,max?,displayText?,tone?}].
              gauge: value, label?, min?, max?, display?, caption?, tone?. callout: text, title?, tone?.
              compare: title?, items[{label,before,after,delta?,tone?}]. diff: title?, items[{name,added,removed}].
              timeline: title?, items[{title,meta?,status?}]. steps: title?, items[{label,state(done|active|pending|error)}].
              heatmap: values[], columns, rowLabels?, colLabels?, unit?, caption?.
              chart: title?, chartType(bar|horizontal_bar|stacked_bar|line|area|pie|donut|radar), categories[], series[{name,values[],tone?}] (null for gaps).
              table (in a separate a2ui fence): columns[], rows[][] (or rich cells {text,badge?,delta?,progress?,sparkline?,tone?}), caption?, sortable?.
              Also: text({text,style?}), icon({name,label?,tone?}), divider.
              Keep prose outside. Up to 2 blocks, 6 items per card, 8 chart categories.
        """.trimIndent()
        if (RenderComponent.INTERACTIVE_UI in on) {
            lines += "- interactive_ui: self-contained HTML/SVG/Canvas/JS (also for math plots, geometry, physics, molecules, circuits), transparent body, margin and padding 0, CSS vars --agclio-bg, --agclio-text, --agclio-surface, --agclio-accent. live_preview: file: <absolute path>."
        }
        if (RenderComponent.CHEM in on) lines += "- mhchem in math: `\\ce{H2O}`, `\\pu{25 kJ/mol}`."
        if (RenderComponent.MERMAID in on) lines += "- mermaid ${RenderComponent.MERMAID.version}"
        lines += "- copy card: wrap ready-to-copy drafts (emails, replies, prompts) in ```copy <title> for a 1-tap readable copy card."
        return buildString {
            append("## Chat formats (use fenced blocks for diagrams and UI)\n")
            append(lines.joinToString("\n"))
        }
    }
}
