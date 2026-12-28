package com.agclio.data.render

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
            com.agclio.data.remote.DataUiBridge.onWebViewRendererGone?.invoke(view)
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
            lines += """
                - Data cards: put one valid JSON object in an `a2ui` fence. Start with this example and replace the example data:
                ```a2ui
                {"title":"Build results","blocks":[{"type":"metrics","items":[{"label":"Passed","value":3}]}]}
                ```
                Pick a block for the data you have. These are complete block objects to put inside `blocks`:
                - Named facts: {"type":"keyValue","items":[{"key":"Branch","value":"main"}]}
                - Current states: {"type":"status","items":[{"title":"Build","status":"success","detail":"APK created"}]}. Status values: default, info, success, warning, error.
                - Work in progress: {"type":"progress","items":[{"label":"Files checked","value":3,"max":5}]}
                - Before and after: {"type":"compare","items":[{"label":"Duration","before":"8 min","after":"5 min"}]}
                - Compare categories or show a trend: {"type":"chart","chartType":"bar","categories":["Android","Linux"],"series":[{"name":"Tasks","values":[3,5]}]}. Use `line` for time trends. Each series has one number or null per category.
                - Lookup across rows and columns: {"type":"table","columns":["Task","State"],"rows":[["Build","Done"]]}. Give a table its own fence.
                Keep labels brief, values compact with units where needed, and longer explanations in prose. The app controls card width, font size, and wrapping. Omit layout fields and blank filler. Aim for 1 block and up to 6 items per card.
            """.trimIndent()
        }
        if (RenderComponent.MERMAID in on) {
            lines += "- Flows, architectures, sequences, or states: use a fence named `mermaid`. The renderer is Mermaid ${RenderComponent.MERMAID.version}."
        }
        if (RenderComponent.INTERACTIVE_UI in on) {
            lines += "- Interactive demos: use an `interactive_ui` fence with self-contained HTML/SVG/Canvas/JS. Fit the available width, wrap controls on narrow screens, and use a transparent body with zero margin and padding. Theme variables: --agclio-bg, --agclio-text, --agclio-surface, --agclio-accent. To preview an existing app-readable file, use a `live_preview` fence containing `file: <absolute path>`."
        }
        if (RenderComponent.CHEM in on) {
            lines += "- Chemical equations: use `\\ce{H2O}` and `\\pu{25 kJ/mol}` inside math."
        }
        lines += "- Copyable drafts: wrap ready-to-copy text in ```copy <title>."
        lines += "- Remote MCP install/login card: when suggesting a remote HTTPS MCP service or sign-in, output one JSON object in an `mcp_card` fence: {\"name\":\"Notion\",\"url\":\"https://mcp.notion.com/mcp\",\"description\":\"Manage pages and docs\",\"oauth\":true}."
        return buildString {
            append("## Chat visual formats\n")
            append("Use a visual when it helps the reader understand real data, a flow, or an interaction. Use plain text for simple replies. Put each visual in its own top-level fence beside the relevant explanation. Match the user's language and keep the explanation brief.\n")
            append(lines.joinToString("\n"))
        }
    }
}
