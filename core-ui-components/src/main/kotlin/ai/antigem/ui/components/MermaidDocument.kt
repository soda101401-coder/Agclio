package ai.antigem.ui.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb

internal data class MermaidThemeColors(
    val ink: String,
    val mutedInk: String,
    val surface: String,
    val nodeFill: String,
    val nodeBorder: String,
    val entryFill: String,
    val entryInk: String,
    val decisionFill: String,
    val decisionBorder: String,
    val decisionInk: String,
    val outcomeFill: String,
    val outcomeBorder: String,
    val outcomeInk: String,
    val warmFill: String,
    val warmBorder: String,
    val clusterFill: String,
    val clusterBorder: String,
    val line: String,
    val edgeLabelBg: String,
    val edgeLabelBorder: String,
    val shadowCss: String,
    val pieColors: List<String>,
    val pieSectionText: String
) {
    companion object {
        fun fromScheme(
            dark: Boolean,
            surface: Color,
            blockSurface: Color,
            ink: Color,
            mutedInk: Color
        ): MermaidThemeColors {
            // Shares the exact fixed high-contrast data palette with A2UI charts
            // (independent of app theme accent so diagram semantics never clash).
            val palette = sharedVisualPalette(dark)
            val blue = palette[0]
            val emerald = palette[1]
            val amber = palette[3]

            val nodeBase = if (dark) Color(0xFF1B1D22) else Color(0xFFFFFFFF)
            val neutralBorder = if (dark) Color(0xFF2E313A) else Color(0xFFDFE2E8)
            val clusterFillColor = if (dark) lerp(blockSurface, Color(0xFF1E2025), 0.5f) else lerp(blockSurface, Color(0xFFF5F6F8), 0.5f)
            val clusterBorderColor = if (dark) Color(0xFF2B2E37) else Color(0xFFE5E8EE)

            val entryFillColor = if (dark) Color(0xFFF2F3F5) else Color(0xFF111112)
            val entryInkColor = if (dark) Color(0xFF111112) else Color(0xFFFFFFFF)

            val decisionFillColor = if (dark) lerp(nodeBase, blue, 0.16f) else lerp(Color.White, blue, 0.08f)
            val decisionBorderColor = if (dark) lerp(neutralBorder, blue, 0.48f) else lerp(neutralBorder, blue, 0.38f)
            val decisionInkColor = if (dark) Color(0xFFBFDBFE) else Color(0xFF1D4ED8)

            val outcomeFillColor = if (dark) lerp(nodeBase, emerald, 0.15f) else lerp(Color.White, emerald, 0.09f)
            val outcomeBorderColor = if (dark) lerp(neutralBorder, emerald, 0.44f) else lerp(neutralBorder, emerald, 0.36f)
            val outcomeInkColor = if (dark) Color(0xFF6EE7B7) else Color(0xFF047857)

            val warmFillColor = if (dark) lerp(nodeBase, amber, 0.14f) else lerp(Color.White, amber, 0.09f)
            val warmBorderColor = if (dark) lerp(neutralBorder, amber, 0.45f) else lerp(neutralBorder, amber, 0.38f)

            val lineColor = if (dark) Color(0xFF64748B) else Color(0xFF94A3B8)
            val edgeLabelBgColor = if (dark) Color(0xFF16181D) else Color(0xFFFFFFFF)
            val edgeLabelBorderColor = if (dark) Color(0xFF2E313A) else Color(0xFFE2E5EC)

            return MermaidThemeColors(
                ink = ink.toHexRgb(),
                mutedInk = mutedInk.toHexRgb(),
                surface = surface.toHexRgb(),
                nodeFill = nodeBase.toHexRgb(),
                nodeBorder = neutralBorder.toHexRgb(),
                entryFill = entryFillColor.toHexRgb(),
                entryInk = entryInkColor.toHexRgb(),
                decisionFill = decisionFillColor.toHexRgb(),
                decisionBorder = decisionBorderColor.toHexRgb(),
                decisionInk = decisionInkColor.toHexRgb(),
                outcomeFill = outcomeFillColor.toHexRgb(),
                outcomeBorder = outcomeBorderColor.toHexRgb(),
                outcomeInk = outcomeInkColor.toHexRgb(),
                warmFill = warmFillColor.toHexRgb(),
                warmBorder = warmBorderColor.toHexRgb(),
                clusterFill = clusterFillColor.toHexRgb(),
                clusterBorder = clusterBorderColor.toHexRgb(),
                line = lineColor.toHexRgb(),
                edgeLabelBg = edgeLabelBgColor.toHexRgb(),
                edgeLabelBorder = edgeLabelBorderColor.toHexRgb(),
                shadowCss = if (dark) "0 2px 6px rgba(0, 0, 0, 0.28)" else "0 1.5px 4px rgba(15, 23, 42, 0.05)",
                pieColors = palette.map { it.toHexRgb() },
                pieSectionText = if (dark) "#0F172A" else "#FFFFFF"
            )
        }

        fun default(dark: Boolean): MermaidThemeColors = fromScheme(
            dark = dark,
            surface = if (dark) Color(0xFF141416) else Color(0xFFFFFFFF),
            blockSurface = if (dark) Color(0xFF1E2025) else Color(0xFFF5F6F8),
            ink = if (dark) Color(0xFFF2F3F5) else Color(0xFF111112),
            mutedInk = if (dark) Color(0xFF989BA6) else Color(0xFF646873)
        )
    }
}

private val HORIZONTAL_FLOW_HEADER = Regex("^(\\s*(?:flowchart|graph)\\s+)(?:LR|RL)\\b", RegexOption.IGNORE_CASE)
private val HORIZONTAL_DIRECTION_LINE = Regex("^(\\s*direction\\s+)(?:LR|RL)(\\s*)$", RegexOption.IGNORE_CASE)
private val FRONTMATTER_TITLE_REGEX = Regex("^\\s*title\\s*:\\s*(.+?)\\s*$", RegexOption.IGNORE_CASE)
private val DIAGRAM_TITLE_REGEX = Regex("^\\s*(?:pie\\s+showData\\s+|pie\\s+)?title\\s+(.+?)\\s*$", RegexOption.IGNORE_CASE)
private val SUBGRAPH_QUOTED_TITLE_REGEX = Regex("^\\s*subgraph\\s+[^\\[\\s]+\\s*\\[\\s*\"?([^\"\\]]+)\"?\\s*]", RegexOption.IGNORE_CASE)
private val SUBGRAPH_PLAIN_TITLE_REGEX = Regex("^\\s*subgraph\\s+\"?([^\"\\r\\n]+?)\"?\\s*$", RegexOption.IGNORE_CASE)
private val FIRST_NODE_LABEL_REGEX = Regex("[A-Za-z0-9_]+\\s*(?:\\[\"?([^\"\\]]+)\"?]|\\(\"?([^\"\\)]+)\"?\\)|\\{\"?([^\"\\}]+)\"?\\})")

private fun sanitizeMermaidTitle(raw: String): String = raw
    .replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), " ")
    .replace(Regex("<[^>]+>"), "")
    .trim()
    .trim('"', '\'', '`')
    .replace(Regex("\\s+"), " ")
    .take(40)

/** Extracts a concise human-readable title from Mermaid source, matching HTML's title resolution. */
internal fun resolveMermaidTitle(code: String, fallback: String): String {
    val lines = code.lines()
    // 1. YAML frontmatter `--- title: ... ---`
    val firstNonBlank = lines.indexOfFirst { it.isNotBlank() }
    if (firstNonBlank >= 0 && lines[firstNonBlank].trim() == "---") {
        for (i in (firstNonBlank + 1) until lines.size) {
            val t = lines[i].trim()
            if (t == "---") break
            FRONTMATTER_TITLE_REGEX.find(t)?.groupValues?.getOrNull(1)
                ?.let(::sanitizeMermaidTitle)?.takeIf { it.isNotEmpty() }?.let { return it }
        }
    }
    // 2. Explicit `title ...` directive (pie, gantt, xychart-beta, timeline, etc.)
    for (line in lines) {
        val trimmed = line.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("%%")) continue
        DIAGRAM_TITLE_REGEX.find(trimmed)?.groupValues?.getOrNull(1)
            ?.let(::sanitizeMermaidTitle)?.takeIf { it.isNotEmpty() }?.let { return it }
    }
    // 3. First subgraph title
    for (line in lines) {
        val trimmed = line.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("%%")) continue
        val sub = SUBGRAPH_QUOTED_TITLE_REGEX.find(trimmed)?.groupValues?.getOrNull(1)
            ?: SUBGRAPH_PLAIN_TITLE_REGEX.find(trimmed)?.groupValues?.getOrNull(1)
        val clean = sub?.let(::sanitizeMermaidTitle)
        if (!clean.isNullOrEmpty()) return clean
    }
    // 4. First flowchart node label as lightweight fallback
    for (line in lines) {
        val trimmed = line.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("%%")) continue
        val m = FIRST_NODE_LABEL_REGEX.find(trimmed) ?: continue
        val label = (1..3).firstNotNullOfOrNull { idx -> m.groupValues.getOrNull(idx)?.takeIf { it.isNotBlank() } }
            ?.let(::sanitizeMermaidTitle)
        if (!label.isNullOrEmpty()) return label
    }
    return fallback
}

/**
 * Adapts horizontal flowcharts (`flowchart LR/RL` or `graph LR/RL`) to top-to-bottom (`TD`)
 * for portrait mobile inline reading so nodes remain full-size without cramped horizontal panning.
 * Fullscreen view keeps the untouched original source.
 */
internal fun adaptMermaidForMobileInline(code: String): String {
    val lines = code.lines()
    var headerIdx = -1
    var inInitBlock = false
    for (i in lines.indices) {
        val trimmed = lines[i].trim()
        if (trimmed.isEmpty()) continue
        if (inInitBlock) {
            if (trimmed.contains("}%%")) inInitBlock = false
            continue
        }
        if (trimmed.startsWith("%%{")) {
            if (!trimmed.contains("}%%")) inInitBlock = true
            continue
        }
        if (trimmed.startsWith("%%")) continue
        headerIdx = i
        break
    }
    if (headerIdx < 0) return code
    val headerLine = lines[headerIdx]
    if (!HORIZONTAL_FLOW_HEADER.containsMatchIn(headerLine)) return code

    return lines.mapIndexed { idx, line ->
        when {
            idx == headerIdx -> HORIZONTAL_FLOW_HEADER.replaceFirst(line, "\$1TD")
            idx > headerIdx && HORIZONTAL_DIRECTION_LINE.matches(line) ->
                HORIZONTAL_DIRECTION_LINE.replaceFirst(line, "\$1TB\$2")
            else -> line
        }
    }.joinToString("\n")
}

private fun Color.toHexRgb(): String = String.format(java.util.Locale.US, "#%06X", toArgb() and 0xFFFFFF)

/** Shared by the cached inline chat preview and the zoomable fullscreen viewer. */
internal fun mermaidDocument(
    code: String,
    dark: Boolean,
    scriptUrl: String,
    colors: MermaidThemeColors = MermaidThemeColors.default(dark),
    inlineMobileLayout: Boolean = false
): String {
    val prepared = if (inlineMobileLayout) adaptMermaidForMobileInline(code) else code
    val source = prepared.trim().replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    val p = colors.pieColors
    return """
        <!doctype html>
        <html>
        <head>
            <meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1, minimum-scale=0.1, maximum-scale=5, user-scalable=yes">
            <style>
                html, body {
                    margin: 0;
                    padding: 0;
                    background: transparent;
                    color: ${colors.ink};
                    font-family: -apple-system, BlinkMacSystemFont, "SF Pro Text", "Segoe UI", Roboto, "PingFang SC", "Noto Sans CJK SC", sans-serif;
                    -webkit-font-smoothing: antialiased;
                }
                main {
                    box-sizing: border-box;
                    display: grid;
                    min-height: 100vh;
                    padding: 24px 16px;
                    place-items: center;
                    grid-template-columns: minmax(0, 1fr);
                }
                .inline main {
                    min-height: 0;
                    padding: 18px 14px 16px;
                }
                .inline main.hscroll {
                    display: block;
                    overflow-x: auto;
                    overflow-y: hidden;
                    -webkit-overflow-scrolling: touch;
                    scrollbar-width: none;
                }
                .inline main.hscroll::-webkit-scrollbar { display: none; }
                main > svg { display: block; height: auto; overflow: visible; margin: 0 auto; }
                .inline main.hscroll > svg { margin: 0; }
                pre { margin: 0; padding: 16px; white-space: pre-wrap; overflow-wrap: anywhere; font-size: 12.5px; }
                [hidden] { display: none; }
            </style>
        </head>
        <body>
            <pre hidden>$source</pre>
            <main hidden></main>
            <script src="$scriptUrl"></script>
            <script>
                const dark = $dark;
                const source = document.querySelector('pre');
                const canvas = document.querySelector('main');
                let diagramNaturalWidth = 0;

                if (window.MermaidSize) {
                    document.body.classList.add('inline');
                    window.reportDiagramSize = () => {
                        const visible = canvas.hidden ? source : canvas;
                        const h = Math.ceil(visible.getBoundingClientRect().height);
                        const canScrollX = !canvas.hidden && (canvas.scrollWidth > canvas.clientWidth + 4);
                        if (typeof MermaidSize.reportMetrics === 'function') {
                            MermaidSize.reportMetrics(h, canScrollX);
                        } else {
                            MermaidSize.report(h);
                        }
                    };
                    const observer = new ResizeObserver(() => {
                        applyInlineViewportScale();
                        window.reportDiagramSize();
                    });
                    observer.observe(canvas);
                    observer.observe(source);
                }

                function applyInlineViewportScale() {
                    if (!window.MermaidSize || canvas.hidden) return;
                    const svg = canvas.querySelector('svg');
                    if (!svg || diagramNaturalWidth <= 0) return;
                    const availW = Math.max(240, document.documentElement.clientWidth - 28);
                    const minReadableScale = 0.72;
                    if (diagramNaturalWidth <= availW) {
                        canvas.classList.remove('hscroll');
                        svg.style.width = Math.round(diagramNaturalWidth) + 'px';
                        svg.style.maxWidth = '100%';
                    } else if (diagramNaturalWidth * minReadableScale <= availW) {
                        canvas.classList.remove('hscroll');
                        svg.style.width = '100%';
                        svg.style.maxWidth = Math.round(diagramNaturalWidth) + 'px';
                    } else {
                        // Wide non-rotatable diagrams keep readable text size and scroll horizontally.
                        canvas.classList.add('hscroll');
                        const targetW = Math.round(diagramNaturalWidth * minReadableScale);
                        svg.style.width = targetW + 'px';
                        svg.style.maxWidth = 'none';
                    }
                }

                function hasExplicitFill(nodeEl) {
                    const shapes = nodeEl.querySelectorAll('rect, polygon, circle, ellipse, path');
                    for (const s of shapes) {
                        const st = (s.getAttribute('style') || '').toLowerCase();
                        if (st.includes('fill:') && !st.includes('fill:none')) return true;
                    }
                    return false;
                }

                function extractFlowNodeKey(rawId) {
                    if (!rawId) return null;
                    const m = rawId.match(/^flowchart-(.+)-\d+$/);
                    return m ? m[1] : rawId;
                }

                function applyFlowchartRoleHierarchy(svg) {
                    const nodes = Array.from(svg.querySelectorAll('g.node'));
                    if (nodes.length < 2) return;
                    const nodeByKey = new Map();
                    const inDeg = new Map();
                    const outDeg = new Map();
                    for (const n of nodes) {
                        const key = extractFlowNodeKey(n.getAttribute('id') || '');
                        if (!key) continue;
                        nodeByKey.set(key, n);
                        inDeg.set(key, 0);
                        outDeg.set(key, 0);
                    }
                    const edges = Array.from(svg.querySelectorAll('.edgePath, path.flowchart-link'));
                    let edgeCount = 0;
                    for (const e of edges) {
                        let fromKey = null;
                        let toKey = null;
                        for (const cls of e.classList) {
                            if (cls.startsWith('LS-')) fromKey = cls.slice(3);
                            else if (cls.startsWith('LE-')) toKey = cls.slice(3);
                        }
                        if (!fromKey || !toKey) {
                            const eid = e.getAttribute('id') || '';
                            const m = eid.match(/^L[-_](.+?)[-_](.+?)[-_]\d+$/);
                            if (m && nodeByKey.has(m[1]) && nodeByKey.has(m[2])) {
                                fromKey = m[1];
                                toKey = m[2];
                            }
                        }
                        if (fromKey && toKey && nodeByKey.has(fromKey) && nodeByKey.has(toKey) && fromKey !== toKey) {
                            outDeg.set(fromKey, (outDeg.get(fromKey) || 0) + 1);
                            inDeg.set(toKey, (inDeg.get(toKey) || 0) + 1);
                            edgeCount++;
                        }
                    }
                    if (edgeCount === 0) return;

                    for (const [key, nodeEl] of nodeByKey.entries()) {
                        if (hasExplicitFill(nodeEl)) continue;
                        if (nodeEl.querySelector('polygon')) continue;
                        const ins = inDeg.get(key) || 0;
                        const outs = outDeg.get(key) || 0;
                        if (ins === 0 && outs > 0) {
                            nodeEl.classList.add('ag-entry');
                        } else if (outs === 0 && ins > 0) {
                            nodeEl.classList.add('ag-outcome');
                        }
                    }
                }

                async function draw() {
                    mermaid.initialize({
                        startOnLoad: false,
                        securityLevel: 'strict',
                        theme: 'base',
                        fontFamily: '-apple-system, BlinkMacSystemFont, "SF Pro Text", "Segoe UI", Roboto, "PingFang SC", "Noto Sans CJK SC", sans-serif',
                        themeVariables: {
                            darkMode: dark,
                            background: 'transparent',
                            fontSize: '14px',
                            primaryColor: '${colors.nodeFill}',
                            primaryTextColor: '${colors.ink}',
                            primaryBorderColor: '${colors.nodeBorder}',
                            secondaryColor: '${colors.decisionFill}',
                            secondaryTextColor: '${colors.decisionInk}',
                            secondaryBorderColor: '${colors.decisionBorder}',
                            tertiaryColor: '${colors.clusterFill}',
                            tertiaryTextColor: '${colors.ink}',
                            tertiaryBorderColor: '${colors.clusterBorder}',
                            textColor: '${colors.ink}',
                            lineColor: '${colors.line}',
                            edgeLabelBackground: '${colors.edgeLabelBg}',
                            clusterBkg: '${colors.clusterFill}',
                            clusterBorder: '${colors.clusterBorder}',
                            actorBkg: '${colors.nodeFill}',
                            actorBorder: '${colors.nodeBorder}',
                            actorTextColor: '${colors.ink}',
                            actorLineColor: '${colors.nodeBorder}',
                            signalColor: '${colors.line}',
                            signalTextColor: '${colors.ink}',
                            activationBkgColor: '${colors.decisionFill}',
                            activationBorderColor: '${colors.decisionBorder}',
                            noteBkgColor: '${colors.warmFill}',
                            noteBorderColor: '${colors.warmBorder}',
                            noteTextColor: '${colors.ink}',
                            labelBoxBkgColor: '${colors.edgeLabelBg}',
                            labelBoxBorderColor: '${colors.edgeLabelBorder}',
                            labelTextColor: '${colors.mutedInk}',
                            pie1: '${p[0]}',
                            pie2: '${p[1]}',
                            pie3: '${p[2]}',
                            pie4: '${p[3]}',
                            pie5: '${p[4]}',
                            pie6: '${p[5]}',
                            pieOpacity: '1',
                            pieStrokeColor: '${colors.surface}',
                            pieStrokeWidth: '2px',
                            pieOuterStrokeWidth: '0px',
                            pieSectionTextColor: '${colors.pieSectionText}',
                            pieLegendTextColor: '${colors.ink}',
                            pieTitleTextColor: '${colors.ink}',
                            pieTitleTextSize: '16px',
                            pieLegendTextSize: '13.5px',
                            pieSectionTextSize: '14px'
                        },
                        flowchart: { curve: 'basis', nodeSpacing: 32, rankSpacing: 44, padding: 15, htmlLabels: true },
                        sequence: {
                            width: 116,
                            height: 44,
                            actorMargin: 30,
                            messageMargin: 38,
                            boxMargin: 12,
                            actorFontSize: 13,
                            messageFontSize: 13,
                            mirrorActors: false
                        },
                        themeCSS: [
                            // Concentric lush radii aligned to Agclio 26dp DsCard: cluster 16px, all nodes 14px.
                            '.node rect, .node circle, .node ellipse, rect.actor, .note { rx: 14px; ry: 14px; stroke-width: 1px; filter: drop-shadow(${colors.shadowCss}); }',
                            '.node.ag-entry rect, .node.ag-entry circle, .node.ag-entry ellipse { fill: ${colors.entryFill} !important; stroke: ${colors.entryFill} !important; }',
                            '.node.ag-entry .nodeLabel, .node.ag-entry span, .node.ag-entry p, .node.ag-entry text { color: ${colors.entryInk} !important; fill: ${colors.entryInk} !important; font-weight: 600; }',
                            '.node.ag-outcome rect, .node.ag-outcome circle, .node.ag-outcome ellipse { fill: ${colors.outcomeFill} !important; stroke: ${colors.outcomeBorder} !important; }',
                            '.node.ag-outcome .nodeLabel, .node.ag-outcome span, .node.ag-outcome p, .node.ag-outcome text { color: ${colors.outcomeInk} !important; fill: ${colors.outcomeInk} !important; font-weight: 600; }',
                            '.node polygon { fill: ${colors.decisionFill} !important; stroke: ${colors.decisionBorder} !important; stroke-width: 1.1px; stroke-linejoin: round; }',
                            '.node:has(polygon) .nodeLabel, .node:has(polygon) span, .node:has(polygon) p { color: ${colors.decisionInk} !important; font-weight: 600; }',
                            '.cluster rect { rx: 16px; ry: 16px; stroke-width: 1px; stroke-dasharray: none !important; }',
                            '.cluster-label .nodeLabel, .cluster-label span { color: ${colors.mutedInk} !important; font-size: 12px; font-weight: 600; letter-spacing: 0.01em; }',
                            '.nodeLabel, text.actor { font-weight: 500; letter-spacing: 0.01em; line-height: 1.45; }',
                            '.edgePath path.path, .flowchart-link { stroke-width: 1.4px; stroke-linecap: round; stroke-linejoin: round; }',
                            '.edgeLabel { font-size: 11.5px; font-weight: 600; color: ${colors.mutedInk}; }',
                            '.edgeLabel rect { rx: 999px; ry: 999px; fill: ${colors.edgeLabelBg} !important; stroke: ${colors.edgeLabelBorder}; stroke-width: 0.9px; opacity: 0.98; }',
                            '.edgeLabel .labelBkg { background: ${colors.edgeLabelBg} !important; border: 1px solid ${colors.edgeLabelBorder}; border-radius: 999px; padding: 2px 8px; }',
                            '.edgeLabel span, .edgeLabel p { color: ${colors.mutedInk} !important; }',
                            '.actor-line { stroke-dasharray: 4 4; stroke-width: 1.1px; }'
                        ].join(' ')
                    });
                    const result = await mermaid.render('diagram', source.textContent);
                    canvas.innerHTML = result.svg;
                    const svg = canvas.querySelector('svg');
                    applyFlowchartRoleHierarchy(svg);
                    const vbWidth = svg?.viewBox?.baseVal?.width || 0;
                    const rectWidth = svg ? svg.getBoundingClientRect().width : 0;
                    diagramNaturalWidth = vbWidth > 0 ? vbWidth : rectWidth;
                    if (diagramNaturalWidth > 0) {
                        if (window.MermaidSize) {
                            applyInlineViewportScale();
                            svg.style.maxHeight = Math.floor(30000 / window.devicePixelRatio) + 'px';
                            svg.setAttribute('preserveAspectRatio', 'xMidYMid meet');
                        } else {
                            svg.style.width = '100%';
                            svg.style.maxWidth = Math.round(diagramNaturalWidth) + 'px';
                        }
                    }
                    source.hidden = true;
                    canvas.hidden = false;
                    window.reportDiagramSize?.();
                }
                draw().catch(() => {
                    document.getElementById('ddiagram')?.remove();
                    canvas.hidden = true;
                    source.hidden = false;
                    window.reportDiagramSize?.();
                });
            </script>
        </body>
        </html>
    """.trimIndent()
}
