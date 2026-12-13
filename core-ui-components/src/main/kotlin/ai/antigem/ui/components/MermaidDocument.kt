package ai.antigem.ui.components

/** Shared by the cached chat preview and the zoomable fullscreen viewer. */
internal fun mermaidDocument(code: String, dark: Boolean, scriptUrl: String): String {
    val source = code.trim().replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    return """
        <!doctype html>
        <html>
        <head>
            <meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1, minimum-scale=0.1, maximum-scale=5, user-scalable=yes">
            <style>
                body {
                    margin: 0;
                    background: radial-gradient(circle, var(--dot) 0.8px, transparent 1px) center / 18px 18px;
                    font-family: system-ui, sans-serif;
                }
                main {
                    box-sizing: border-box;
                    display: grid;
                    min-height: 100vh;
                    padding: 16px 12px;
                    place-items: center;
                    grid-template-columns: minmax(0, 1fr);
                }
                .inline main { min-height: 0; }
                main > svg { display: block; height: auto; }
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
                const ink = dark ? '#e4eaf4' : '#203047';
                const line = dark ? '#99abc4' : '#627590';
                const paper = dark ? '#1b2230' : '#ffffff';
                const fill = dark ? '#23334b' : '#edf4ff';
                const border = dark ? '#6285b4' : '#98b7e4';
                const wash = dark ? '#202934' : '#f4f7fb';
                const rule = dark ? '#455364' : '#cbd6e4';
                const mint = dark ? '#163c39' : '#def5ee';
                const teal = dark ? '#54bda6' : '#359780';
                const source = document.querySelector('pre');
                const canvas = document.querySelector('main');
                document.body.style.color = ink;
                document.body.style.setProperty('--dot', dark ? '#9fbdea21' : '#546f9925');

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
                        startOnLoad: false, securityLevel: 'strict', theme: 'base',
                        fontFamily: 'system-ui, sans-serif',
                        themeVariables: {
                            darkMode: dark, background: paper, fontSize: '15px',
                            primaryColor: fill, primaryTextColor: ink, primaryBorderColor: border,
                            secondaryColor: mint, secondaryTextColor: ink, secondaryBorderColor: teal,
                            tertiaryColor: wash, tertiaryTextColor: ink, tertiaryBorderColor: rule,
                            textColor: ink, lineColor: line, edgeLabelBackground: paper,
                            clusterBkg: wash, clusterBorder: rule,
                            actorBkg: fill, actorBorder: border, actorTextColor: ink,
                            actorLineColor: rule, signalColor: line, signalTextColor: ink,
                            activationBkgColor: mint, activationBorderColor: teal,
                            noteBkgColor: mint, noteBorderColor: teal, noteTextColor: ink,
                            pie1: '#86aff6', pie2: '#62cfb8', pie3: '#f6bf76', pie4: '#baa7f6',
                            pie5: '#f397a7', pie6: '#7acde9', pieOpacity: '1',
                            pieStrokeColor: paper, pieStrokeWidth: '2px', pieOuterStrokeWidth: '0px',
                            pieSectionTextColor: '#142438', pieLegendTextColor: ink, pieTitleTextColor: ink,
                            pieTitleTextSize: '19px', pieLegendTextSize: '16px', pieSectionTextSize: '18px'
                        },
                        flowchart: { curve: 'basis', nodeSpacing: 24, rankSpacing: 36, padding: 14 },
                        sequence: { width: 92, height: 40, actorMargin: 22, messageMargin: 30,
                            actorFontSize: 14, messageFontSize: 14, mirrorActors: false },
                        themeCSS: [
                            '.node rect[rx="0"], .node rect:not([rx]), rect.actor { rx: 9px; ry: 9px; }',
                            '.cluster rect { rx: 14px; ry: 14px; }',
                            '.nodeLabel, text.actor { font-weight: 500; }',
                            '.edgePath path.path, .flowchart-link { stroke-linecap: round; }',
                            '.actor-line { stroke-dasharray: 4 5; stroke-width: 1px; }'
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
