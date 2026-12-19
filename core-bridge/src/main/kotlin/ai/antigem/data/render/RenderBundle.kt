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
    A2UI("a2ui", "Data cards & charts", "Native cards, metrics, charts, comparisons, and tables", "1.0"),
    MERMAID("mermaid", "Flowcharts & diagrams", "Flowcharts, architecture, sequence, and state diagrams", MERMAID_VERSION),
    INTERACTIVE_UI("interactive_ui", "Interactive widgets & demos", "Self-contained interactive widgets, plots, and live previews", "built in"),
    CHEM("chem", "Chemical equations", "Chemical formulas and reactions rendered inside math", "built in");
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
        if (RenderComponent.A2UI in on) {
            lines += """- Data cards & charts (```a2ui JSON): use for metrics, charts, tables, comparisons, or status. Schema: {"title?":"…","blocks":[…]} with types metrics, keyValue, status, progress, compare, timeline, steps, callout, chart(bar|line|area|pie|donut|radar), or table (in its own fence). Max 2 blocks, 6 items per card."""
        }
        if (RenderComponent.MERMAID in on) {
            lines += "- Flowcharts & diagrams (```mermaid ${RenderComponent.MERMAID.version}): use for flows, architectures, sequences, or state diagrams."
        }
        if (RenderComponent.INTERACTIVE_UI in on) {
            lines += "- Interactive widgets & demos (```interactive_ui): self-contained HTML/SVG/Canvas/JS with transparent background, margin/padding 0, and CSS vars --agclio-bg/--agclio-text/--agclio-surface/--agclio-accent (or ```live_preview with `file: <path>`)."
        }
        if (RenderComponent.CHEM in on) {
            lines += "- Chemical equations: use `\\ce{H2O}` and `\\pu{25 kJ/mol}` inside math."
        }
        lines += "- Copyable drafts: wrap ready-to-copy text in ```copy <title>."
        return buildString {
            append("## Chat visual formats (use fenced blocks when visuals clarify the answer; skip for plain prose)\n")
            append(lines.joinToString("\n"))
        }
    }
}
