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
    val accentFill: String,
    val accentBorder: String,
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
            accent: Color,
            surface: Color,
            ink: Color,
            mutedInk: Color
        ): MermaidThemeColors {
            // Restrained modern blueprint palette: shares Agclio's neutral card surface and
            // breathing room with A2UI, while keeping a distinct slate-teal technical character
            // (with subtle app accent blending and warm amber notes) so diagrams don't feel
            // identical to high-contrast data charts.
            val baseSurface = if (dark) Color(0xFF151922) else Color(0xFFFAFBFC)
            val effectiveSurface = lerp(baseSurface, surface, 0.7f)
            val nodeBase = if (dark) Color(0xFF1D232E) else Color(0xFFFFFFFF)
            val neutralBorder = if (dark) Color(0xFF354050) else Color(0xFFD5DDE8)
            val blueprintTeal = if (dark) Color(0xFF4FB3C2) else Color(0xFF287D8E)
            val blendedAccent = lerp(blueprintTeal, accent, 0.25f)
            val nodeBorderColor = lerp(neutralBorder, blendedAccent, if (dark) 0.34f else 0.28f)
            val accentFillColor = lerp(nodeBase, blueprintTeal, if (dark) 0.16f else 0.08f)
            val accentBorderColor = lerp(neutralBorder, blueprintTeal, if (dark) 0.65f else 0.56f)
            val warmAccent = if (dark) Color(0xFFE5B567) else Color(0xFFC98A2E)
            val warmFillColor = lerp(nodeBase, warmAccent, if (dark) 0.13f else 0.08f)
            val warmBorderColor = lerp(neutralBorder, warmAccent, if (dark) 0.54f else 0.45f)
            val clusterFillColor = if (dark) Color(0xFF191F2A) else Color(0xFFF3F6F9)
            val clusterBorderColor = if (dark) Color(0xFF323C4B) else Color(0xFFCFD9E4)
            val lineColor = lerp(if (dark) Color(0xFF7B8DA3) else Color(0xFF64758A), blueprintTeal, 0.24f)
            val edgeLabelBgColor = if (dark) Color(0xFF1A202B) else Color(0xFFFFFFFF)
            val edgeLabelBorderColor = if (dark) Color(0xFF323D4E) else Color(0xFFD7E0EA)

            // Muted editorial palette distinct from A2UI's brighter data-chart series colors.
            val piePalette = if (dark) {
                listOf("#5FA8D3", "#52B7A0", "#9A8CE0", "#E2B264", "#DE7A8B", "#6EC4CF")
            } else {
                listOf("#3478A8", "#2E8B78", "#6F62B8", "#C48A2D", "#C2586B", "#3A94A3")
            }

            return MermaidThemeColors(
                ink = ink.toHexRgb(),
                mutedInk = mutedInk.toHexRgb(),
                surface = effectiveSurface.toHexRgb(),
                nodeFill = nodeBase.toHexRgb(),
                nodeBorder = nodeBorderColor.toHexRgb(),
                accentFill = accentFillColor.toHexRgb(),
                accentBorder = accentBorderColor.toHexRgb(),
                warmFill = warmFillColor.toHexRgb(),
                warmBorder = warmBorderColor.toHexRgb(),
                clusterFill = clusterFillColor.toHexRgb(),
                clusterBorder = clusterBorderColor.toHexRgb(),
                line = lineColor.toHexRgb(),
                edgeLabelBg = edgeLabelBgColor.toHexRgb(),
                edgeLabelBorder = edgeLabelBorderColor.toHexRgb(),
                shadowCss = if (dark) "0 3px 10px rgba(0, 0, 0, 0.28)" else "0 2px 6px rgba(15, 23, 42, 0.06)",
                pieColors = piePalette,
                pieSectionText = if (dark) "#0F172A" else "#FFFFFF"
            )
        }

        fun default(dark: Boolean): MermaidThemeColors = fromScheme(
            dark = dark,
            accent = if (dark) Color(0xFF60A5FA) else Color(0xFF2563EB),
            surface = if (dark) Color(0xFF161A23) else Color(0xFFF8FAFC),
            ink = if (dark) Color(0xFFE6ECF5) else Color(0xFF0F172A),
            mutedInk = if (dark) Color(0xFF94A3B8) else Color(0xFF475569)
        )
    }
}

private fun Color.toHexRgb(): String = String.format(java.util.Locale.US, "#%06X", toArgb() and 0xFFFFFF)

/** Shared by the cached chat preview and the zoomable fullscreen viewer. */
internal fun mermaidDocument(
    code: String,
    dark: Boolean,
    scriptUrl: String,
    colors: MermaidThemeColors = MermaidThemeColors.default(dark)
): String {
    val source = code.trim().replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    val p = colors.pieColors
    return """
        <!doctype html>
        <html>
        <head>
            <meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1, minimum-scale=0.1, maximum-scale=5, user-scalable=yes">
            <style>
                body {
                    margin: 0;
                    background: transparent;
                    color: ${colors.ink};
                    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, "PingFang SC", "Noto Sans CJK SC", sans-serif;
                    -webkit-font-smoothing: antialiased;
                }
                main {
                    box-sizing: border-box;
                    display: grid;
                    min-height: 100vh;
                    padding: 24px 18px;
                    place-items: center;
                    grid-template-columns: minmax(0, 1fr);
                }
                .inline main { min-height: 0; }
                main > svg { display: block; height: auto; overflow: visible; }
                pre { margin: 0; padding: 16px; white-space: pre-wrap; overflow-wrap: anywhere; }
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

                // Measure content, never the previous viewport height, so shorter diagrams can shrink.
                if (window.MermaidSize) {
                    document.body.classList.add('inline');
                    window.reportDiagramSize = () => {
                        const visible = canvas.hidden ? source : canvas;
                        MermaidSize.report(Math.ceil(visible.getBoundingClientRect().height));
                    };
                    const observer = new ResizeObserver(window.reportDiagramSize);
                    observer.observe(canvas);
                    observer.observe(source);
                }

                async function draw() {
                    mermaid.initialize({
                        startOnLoad: false,
                        securityLevel: 'strict',
                        theme: 'base',
                        fontFamily: '-apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, "PingFang SC", "Noto Sans CJK SC", sans-serif',
                        themeVariables: {
                            darkMode: dark,
                            background: 'transparent',
                            fontSize: '14px',
                            primaryColor: '${colors.nodeFill}',
                            primaryTextColor: '${colors.ink}',
                            primaryBorderColor: '${colors.nodeBorder}',
                            secondaryColor: '${colors.accentFill}',
                            secondaryTextColor: '${colors.ink}',
                            secondaryBorderColor: '${colors.accentBorder}',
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
                            actorLineColor: '${colors.clusterBorder}',
                            signalColor: '${colors.line}',
                            signalTextColor: '${colors.ink}',
                            activationBkgColor: '${colors.accentFill}',
                            activationBorderColor: '${colors.accentBorder}',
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
                            pieTitleTextSize: '17px',
                            pieLegendTextSize: '14px',
                            pieSectionTextSize: '15px'
                        },
                        flowchart: { curve: 'basis', nodeSpacing: 34, rankSpacing: 46, padding: 16, htmlLabels: true },
                        sequence: {
                            width: 112,
                            height: 44,
                            actorMargin: 32,
                            messageMargin: 38,
                            boxMargin: 12,
                            actorFontSize: 13.5,
                            messageFontSize: 13.5,
                            mirrorActors: false
                        },
                        themeCSS: [
                            '.node rect, .node circle, .node ellipse, rect.actor { rx: 12px; ry: 12px; stroke-width: 1.35px; filter: drop-shadow(${colors.shadowCss}); }',
                            '.node polygon { fill: ${colors.accentFill} !important; stroke: ${colors.accentBorder} !important; stroke-width: 1.45px; stroke-linejoin: round; filter: drop-shadow(${colors.shadowCss}); }',
                            '.cluster rect { rx: 16px; ry: 16px; stroke-width: 1.2px; stroke-dasharray: 5 4; }',
                            '.cluster-label .nodeLabel { color: ${colors.mutedInk}; font-size: 12.5px; font-weight: 600; letter-spacing: 0.02em; }',
                            '.nodeLabel, text.actor { font-weight: 500; letter-spacing: 0.01em; line-height: 1.45; }',
                            '.edgePath path.path, .flowchart-link { stroke-width: 1.5px; stroke-linecap: round; stroke-linejoin: round; }',
                            '.edgeLabel { font-size: 12px; font-weight: 500; color: ${colors.mutedInk}; }',
                            '.edgeLabel rect { rx: 999px; ry: 999px; fill: ${colors.edgeLabelBg} !important; stroke: ${colors.edgeLabelBorder}; stroke-width: 1px; opacity: 0.96; }',
                            '.edgeLabel .labelBkg { background: ${colors.edgeLabelBg} !important; border: 1px solid ${colors.edgeLabelBorder}; border-radius: 999px; padding: 2px 8px; }',
                            '.edgeLabel span, .edgeLabel p { color: ${colors.mutedInk} !important; }',
                            '.actor-line { stroke-dasharray: 4 5; stroke-width: 1.1px; }',
                            '.note { rx: 10px; ry: 10px; stroke-width: 1.25px; }'
                        ].join(' ')
                    });
                    const result = await mermaid.render('diagram', source.textContent);
                    canvas.innerHTML = result.svg;
                    const svg = canvas.querySelector('svg');
                    const width = svg.viewBox.baseVal.width;
                    if (width > 0) {
                        svg.style.width = '100%';
                        svg.style.maxWidth = width + 'px';
                        if (window.MermaidSize) {
                            // Fit the complete viewBox even for diagrams taller than Android layout limits.
                            svg.style.maxHeight = Math.floor(30000 / window.devicePixelRatio) + 'px';
                            svg.setAttribute('preserveAspectRatio', 'xMidYMid meet');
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
