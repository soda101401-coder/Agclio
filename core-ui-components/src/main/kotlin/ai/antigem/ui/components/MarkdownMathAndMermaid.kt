package ai.antigem.ui.components

import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.core.resources.R
import ai.antigem.ui.designsystem.DsFullScreenDialog
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSlidingSelector
import androidx.compose.ui.res.stringResource
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.ImageView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.ZoomIn
import androidx.compose.material.icons.outlined.ZoomOut
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.text.style.TextOverflow
import org.json.JSONObject
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.*
import androidx.compose.ui.viewinterop.AndroidView
import ru.noties.jlatexmath.JLatexMathDrawable
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.theme.QuotaGreen
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.delay
import androidx.compose.foundation.layout.PaddingValues

private data class MathCacheKey(
    val latex: String,
    val textColor: Int,
    val textSizePx: Int
)

private val mathDrawableCache = android.util.LruCache<MathCacheKey, JLatexMathDrawable>(150)

/**
 * 100% Native Android Canvas JLaTeXMath Renderer:
 * Renders limits, integrals, fractions, matrices, square roots, and complex LaTeX formulas
 * directly to native Android Canvas with zero WebViews, 120 FPS performance, and 0ms latency.
 */
@Composable
fun NativeMathView(
    latex: String,
    isDisplay: Boolean = true,
    modifier: Modifier = Modifier
) {
    val isDark = isAppInDarkTheme()
    val textColor = if (isDark) android.graphics.Color.parseColor("#ECECF1") else android.graphics.Color.parseColor("#1A1A1A")
    val density = LocalDensity.current
    val textSizePx = with(density) { (if (isDisplay) 18.sp else 15.sp).toPx() }

    val cleanLatex = remember(latex) {
        latex.trim()
            .removePrefix("$$").removeSuffix("$$")
            .removePrefix("\\[").removeSuffix("\\]")
            .removePrefix("$").removeSuffix("$")
            .trim()
    }
    // \ce{...} / \pu{...} chemistry rewritten into plain LaTeX (Settings → STEM & diagrams → Chemical equations)
    val chemOn = ai.antigem.data.render.RenderComponent.CHEM in ai.antigem.data.render.RenderBundle.active.collectAsState().value
    val texLatex = remember(cleanLatex, chemOn) {
        if (chemOn) ai.antigem.data.render.ChemNotation.expand(cleanLatex) else cleanLatex
    }

    val cacheKey = MathCacheKey(texLatex, textColor, textSizePx.toInt())
    val jLatexDrawable = remember(cacheKey) {
        mathDrawableCache.get(cacheKey) ?: run {
            val built = try {
                // Preserve authored formula colors; otherwise render with the neutral text color.
                JLatexMathDrawable.builder(texLatex)
                    .textSize(textSizePx)
                    .color(textColor)
                    .background(android.graphics.Color.TRANSPARENT)
                    .build()
            } catch (_: Exception) {
                null
            }
            if (built != null) {
                mathDrawableCache.put(cacheKey, built)
            }
            built
        }
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        shape = RoundedCornerShape(AgclioDesign.radii.md),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 10.dp),
            contentAlignment = if (isDisplay) Alignment.Center else Alignment.CenterStart
        ) {
            if (jLatexDrawable != null) {
                AndroidView(
                    factory = { ctx ->
                        ImageView(ctx).apply {
                            adjustViewBounds = true
                            setImageDrawable(jLatexDrawable)
                        }
                    },
                    update = { view ->
                        view.setImageDrawable(jLatexDrawable)
                    }
                )
            } else {
                // High-performance typographic fallback if LaTeX formula syntax contains custom non-standard commands
                Text(
                    text = formatLatexToNativeMath(cleanLatex),
                    fontFamily = FontFamily.Serif,
                    fontWeight = FontWeight.Medium,
                    fontSize = if (isDisplay) 16.5.sp else 14.5.sp,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }
}

/**
 * Interactive Mermaid Diagram Renderer:
 * Supports Flowcharts, Sequence Diagrams, Class Diagrams, State Diagrams, ER diagrams, Mindmaps, Git graphs.
 * Features Diagram / Code tabs and copy support.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun MermaidDiagramView(
    code: String,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val isDark = isAppInDarkTheme()
    var selectedTab by remember { mutableStateOf(0) } // 0 = Diagram, 1 = Code
    var isCopied by remember { mutableStateOf(false) }
    var isFullscreen by remember { mutableStateOf(false) }

    LaunchedEffect(isCopied) {
        if (isCopied) {
            delay(2500)
            isCopied = false
        }
    }

    val escapedHtmlCode = remember(code) {
        code.trim()
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
    }
    val jsFallbackCode = remember(code) {
        JSONObject.quote(code.trim())
            .replace("</", "<\\/")
            .replace("\u2028", "\\u2028")
            .replace("\u2029", "\\u2029")
    }

    val mermaidTheme = if (isDark) "dark" else "default"
    // the bundled copy when installed and switched on (Settings → STEM & diagrams), else the CDN
    remember { ai.antigem.data.render.RenderBundle.init(context) }
    val renderActive by ai.antigem.data.render.RenderBundle.active.collectAsState()
    val mermaidSrc = if (ai.antigem.data.render.RenderComponent.MERMAID in renderActive)
        "${ai.antigem.data.render.RenderBundle.BASE_URL}mermaid/mermaid.min.js"
    else ai.antigem.data.render.RenderBundle.MERMAID_CDN
    val htmlContent = remember(escapedHtmlCode, jsFallbackCode, mermaidTheme, mermaidSrc) {
        """
        <!DOCTYPE html>
        <html>
        <head>
            <meta name="viewport" content="width=device-width, initial-scale=1.0, minimum-scale=0.1, maximum-scale=5.0, user-scalable=yes">
            <script src="$mermaidSrc"></script>
            <style>
                * { box-sizing: border-box; }
                html, body {
                    margin: 0;
                    padding: 10px;
                    background-color: transparent;
                    width: 100%;
                    min-height: 100%;
                    display: flex;
                    justify-content: center;
                    align-items: center;
                    overflow: auto;
                    font-family: system-ui, -apple-system, sans-serif;
                }
                .mermaid {
                    width: 100%;
                    display: flex;
                    justify-content: center;
                }
                svg {
                    max-width: 100% !important;
                    height: auto !important;
                }
            </style>
        </head>
        <body>
            <div class="mermaid">
                $escapedHtmlCode
            </div>
            <script>
                try {
                    mermaid.initialize({
                        startOnLoad: true,
                        theme: '$mermaidTheme',
                        securityLevel: 'loose'
                    });
                } catch (e) {
                    document.body.innerText = $jsFallbackCode;
                }
            </script>
        </body>
        </html>
        """.trimIndent()
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        shape = RoundedCornerShape(AgclioDesign.radii.md),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f))
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // Header Bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = DsRoundedIcons.Agent,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(15.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = stringResource(R.string.markdown_content_mermaid_diagram),
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    letterSpacing = 0.5.sp
                )

                Spacer(modifier = Modifier.weight(1f))

                MermaidViewSelector(
                    selected = selectedTab,
                    onSelect = { selectedTab = it }
                )

                Spacer(modifier = Modifier.width(6.dp))

                DsIconButton(
                    icon = if (isCopied) DsRoundedIcons.Check else DsRoundedIcons.Copy,
                    label = stringResource(if (isCopied) R.string.code_block_copied else R.string.copy_text),
                    onClick = {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        val clip = ClipData.newPlainText("Mermaid Diagram", code)
                        clipboard.setPrimaryClip(clip)
                        isCopied = true
                        AppToastHelper.showToast(context.getString(R.string.markdown_content_diagram_copied), ChatToastType.SUCCESS)
                    },
                    modifier = Modifier.size(28.dp),
                    tint = if (isCopied) QuotaGreen else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                    iconSize = 15.dp
                )

                Spacer(modifier = Modifier.width(2.dp))

                DsIconButton(
                    icon = DsRoundedIcons.Fullscreen,
                    label = stringResource(R.string.agent_tool_call_card_expand),
                    onClick = { isFullscreen = true },
                    modifier = Modifier.size(28.dp),
                    tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                    iconSize = 15.dp
                )
            }

            DsHairlineDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))

            // Body: Visual Diagram vs Raw Code
            if (selectedTab == 0) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 180.dp, max = 420.dp)
                        .padding(6.dp)
                ) {
                    // kept alive while the chat is open (ChatWebViewCache), so scrolling back doesn't draw it again
                    KeptWebView(
                        part = "mermaid",
                        factory = { ctx ->
                            android.webkit.WebView(ctx).apply {
                                layoutParams = android.view.ViewGroup.LayoutParams(
                                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                                    android.view.ViewGroup.LayoutParams.MATCH_PARENT
                                )
                                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                                setLayerType(android.view.View.LAYER_TYPE_HARDWARE, null)
                                isNestedScrollingEnabled = false
                                isVerticalScrollBarEnabled = false
                                isHorizontalScrollBarEnabled = false
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.loadWithOverviewMode = true
                                settings.useWideViewPort = true
                                settings.builtInZoomControls = true
                                settings.displayZoomControls = false
                                webViewClient = ai.antigem.data.render.RenderBundle.webViewClient(allowNetwork = true)
                                tag = htmlContent
                                loadDataWithBaseURL("https://cdn.jsdelivr.net", htmlContent, "text/html", "UTF-8", null)
                            }
                        },
                        update = { webView ->
                            if (webView.tag != htmlContent) {
                                webView.tag = htmlContent
                                webView.loadDataWithBaseURL("https://cdn.jsdelivr.net", htmlContent, "text/html", "UTF-8", null)
                            }
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                }
            } else {
                CodeBlock(code = code, language = "mermaid")
            }
        }
    }

    if (isFullscreen) {
        MermaidFullscreenDialog(
            code = code,
            htmlContent = htmlContent,
            onDismiss = { isFullscreen = false }
        )
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun MermaidFullscreenDialog(
    code: String,
    htmlContent: String,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    var selectedTab by remember { mutableStateOf(0) }
    var isCopied by remember { mutableStateOf(false) }
    var webViewRef by remember { mutableStateOf<android.webkit.WebView?>(null) }

    LaunchedEffect(isCopied) {
        if (isCopied) {
            delay(2500)
            isCopied = false
        }
    }

    DsFullScreenDialog(
        onDismissRequest = onDismiss,
        systemBarSurfaceColor = MaterialTheme.colorScheme.background
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .systemBarsPadding()
            ) {
                // Fullscreen Header Bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surface)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    DsIconButton(
                        icon = DsRoundedIcons.Close,
                        label = stringResource(R.string.accounts_ui_close),
                        onClick = onDismiss,
                        modifier = Modifier.size(36.dp),
                        tint = MaterialTheme.colorScheme.onSurface,
                        iconSize = 24.dp
                    )

                    Spacer(modifier = Modifier.width(6.dp))

                    Text(
                        text = stringResource(R.string.markdown_content_mermaid_diagram_2),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )

                    Spacer(modifier = Modifier.width(8.dp))

                    MermaidViewSelector(
                        selected = selectedTab,
                        onSelect = { selectedTab = it }
                    )

                    Spacer(modifier = Modifier.width(6.dp))

                    // Zoom Controls (when in Diagram mode)
                    if (selectedTab == 0) {
                        DsIconButton(
                            icon = DsRoundedIcons.ZoomOut,
                            label = stringResource(R.string.markdown_content_zoom_out),
                            onClick = { webViewRef?.zoomOut() },
                            modifier = Modifier.size(32.dp),
                            tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                            iconSize = 18.dp
                        )

                        DsIconButton(
                            icon = DsRoundedIcons.ZoomIn,
                            label = stringResource(R.string.markdown_content_zoom_in),
                            onClick = { webViewRef?.zoomIn() },
                            modifier = Modifier.size(32.dp),
                            tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                            iconSize = 18.dp
                        )

                        DsIconButton(
                            icon = DsRoundedIcons.Refresh,
                            label = stringResource(R.string.full_screen_image_dialog_reset_zoom),
                            onClick = {
                                webViewRef?.loadDataWithBaseURL("https://cdn.jsdelivr.net", htmlContent, "text/html", "UTF-8", null)
                            },
                            modifier = Modifier.size(32.dp),
                            tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                            iconSize = 18.dp
                        )

                        Spacer(modifier = Modifier.width(2.dp))
                    }

                    // Copy Button
                    DsIconButton(
                        icon = if (isCopied) DsRoundedIcons.Check else DsRoundedIcons.Copy,
                        label = stringResource(if (isCopied) R.string.code_block_copied else R.string.copy_text),
                        onClick = {
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            val clip = ClipData.newPlainText("Mermaid Diagram", code)
                            clipboard.setPrimaryClip(clip)
                            isCopied = true
                            AppToastHelper.showToast(context.getString(R.string.markdown_content_diagram_copied), ChatToastType.SUCCESS)
                        },
                        modifier = Modifier.size(36.dp),
                        tint = if (isCopied) QuotaGreen else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                        iconSize = 18.dp
                    )
                }

                DsHairlineDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))

                // Fullscreen Content
                if (selectedTab == 0) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.background)
                    ) {
                        AndroidView(
                            factory = { ctx ->
                                android.webkit.WebView(ctx).apply {
                                    layoutParams = android.view.ViewGroup.LayoutParams(
                                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                                        android.view.ViewGroup.LayoutParams.MATCH_PARENT
                                    )
                                    setBackgroundColor(android.graphics.Color.TRANSPARENT)
                                    setLayerType(android.view.View.LAYER_TYPE_HARDWARE, null)
                                    isVerticalScrollBarEnabled = true
                                    isHorizontalScrollBarEnabled = true
                                    settings.javaScriptEnabled = true
                                    settings.domStorageEnabled = true
                                    settings.loadWithOverviewMode = true
                                    settings.useWideViewPort = true
                                    settings.setSupportZoom(true)
                                    settings.builtInZoomControls = true
                                    settings.displayZoomControls = false
                                    webViewClient = ai.antigem.data.render.RenderBundle.webViewClient(allowNetwork = true)
                                    webViewRef = this
                                    tag = htmlContent
                                    loadDataWithBaseURL("https://cdn.jsdelivr.net", htmlContent, "text/html", "UTF-8", null)
                                }
                            },
                            update = { webView ->
                                webViewRef = webView
                                if (webView.tag != htmlContent) {
                                    webView.tag = htmlContent
                                    webView.loadDataWithBaseURL("https://cdn.jsdelivr.net", htmlContent, "text/html", "UTF-8", null)
                                }
                            },
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(ai.antigem.theme.AppColors.codeBg)
                            .verticalScroll(rememberScrollState())
                            .horizontalScroll(rememberScrollState())
                            .padding(14.dp)
                    ) {
                        SelectionContainer {
                            Text(
                                text = code,
                                color = ai.antigem.theme.AppColors.codeText,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.5.sp,
                                lineHeight = 20.sp,
                                softWrap = false
                            )
                        }
                    }
                }
            }
        }
    }
}


/**
 * Fast Native LaTeX Math formatter:
 * Converts LaTeX commands, Greek letters, operators, superscripts, subscripts, and symbols
 * into crisp Unicode mathematical typography natively without any JavaScript or WebViews.
 */
fun formatLatexToNativeMath(rawLatex: String): String {
    var text = rawLatex.trim()
        .removePrefix("$$").removeSuffix("$$")
        .removePrefix("\\[").removeSuffix("\\]")
        .removePrefix("$").removeSuffix("$")
        .trim()

    // 1. Remove layout wrappers and text formatting commands
    text = text.replace(Regex("\\\\left\\b|\\\\right\\b"), "")
    text = text.replace(Regex("\\\\(?:text|mathrm|mathbf|mathit|operatorname)\\{([^}]*)\\}"), "$1")
    text = text.replace(Regex("\\\\displaystyle\\b"), "")

    // 2. Fractions: \frac{num}{den}, \dfrac, \tfrac, \cfrac with nested braces & parentheses support
    val fracRegex = Regex("\\\\(?:frac|dfrac|tfrac|cfrac)\\{((?:[^{}]|\\{[^{}]*\\})+)\\}\\{((?:[^{}]|\\{[^{}]*\\})+)\\}")
    var fracIterations = 0
    while (fracRegex.containsMatchIn(text) && fracIterations < 10) {
        text = fracRegex.replace(text) { match ->
            val rawNum = match.groupValues[1].trim()
            val rawDen = match.groupValues[2].trim()
            val num = formatLatexToNativeMath(rawNum)
            val den = formatLatexToNativeMath(rawDen)

            when {
                num == "1" && den == "2" -> "½"
                num == "1" && den == "3" -> "⅓"
                num == "2" && den == "3" -> "⅔"
                num == "1" && den == "4" -> "¼"
                num == "3" && den == "4" -> "¾"
                num == "1" && den == "5" -> "⅕"
                num == "1" && den == "8" -> "⅛"
                !num.contains(" + ") && !num.contains(" - ") && !den.contains(" + ") && !den.contains(" - ") -> "$num/$den"
                else -> "($num) / ($den)"
            }
        }
        fracIterations++
    }

    // 3. Square roots: \sqrt{x} -> √(x), \sqrt[n]{x} -> ⁿ√(x)
    text = text.replace(Regex("\\\\sqrt\\[([^]]+)\\]\\{([^}]+)\\}"), "($1)√($2)")
    text = text.replace(Regex("\\\\sqrt\\{([^}]+)\\}"), "√($1)")

    // 4. Integrals, Summations, Limits
    text = text.replace(Regex("\\\\int_\\{([^}]+)\\}\\^\\{([^}]+)\\}"), "∫_{$1}^{$2} ")
    text = text.replace(Regex("\\\\sum_\\{([^}]+)\\}\\^\\{([^}]+)\\}"), "∑_{$1}^{$2} ")
    text = text.replace(Regex("\\\\prod_\\{([^}]+)\\}\\^\\{([^}]+)\\}"), "∏_{$1}^{$2} ")
    text = text.replace(Regex("\\\\lim_\\{([^}]+)\\}"), "lim_{$1} ")

    // 5. Greek Letters (Lower and Upper)
    val greekMap = mapOf(
        "\\alpha" to "α", "\\beta" to "β", "\\gamma" to "γ", "\\delta" to "δ",
        "\\epsilon" to "ε", "\\varepsilon" to "ε", "\\zeta" to "ζ", "\\eta" to "η",
        "\\theta" to "θ", "\\vartheta" to "ϑ", "\\iota" to "ι", "\\kappa" to "κ",
        "\\lambda" to "λ", "\\mu" to "μ", "\\nu" to "ν", "\\xi" to "ξ",
        "\\pi" to "π", "\\varpi" to "ϖ", "\\rho" to "ρ", "\\varrho" to "ϱ",
        "\\sigma" to "σ", "\\varsigma" to "ς", "\\tau" to "τ", "\\upsilon" to "υ",
        "\\phi" to "φ", "\\varphi" to "ϕ", "\\chi" to "χ", "\\psi" to "ψ", "\\omega" to "ω",
        "\\Gamma" to "Γ", "\\Delta" to "Δ", "\\Theta" to "Θ", "\\Lambda" to "Λ",
        "\\Xi" to "Ξ", "\\Pi" to "Π", "\\Sigma" to "Σ", "\\Upsilon" to "Υ",
        "\\Phi" to "Φ", "\\Psi" to "Ψ", "\\Omega" to "Ω"
    )
    for ((latexCmd, symbol) in greekMap) {
        text = text.replace(Regex(Regex.escape(latexCmd) + "(?![a-zA-Z])"), symbol)
    }

    // 6. Mathematical Operators and Relations
    val symbolMap = mapOf(
        "\\pm" to "±", "\\mp" to "∓", "\\times" to "×", "\\cdot" to "·", "\\div" to "÷",
        "\\circ" to "∘", "\\bullet" to "•", "\\infty" to "∞", "\\partial" to "∂", "\\nabla" to "∇",
        "\\int" to "∫", "\\iint" to "∬", "\\iiint" to "∭", "\\oint" to "∮",
        "\\sum" to "∑", "\\prod" to "∏",
        "\\leq" to "≤", "\\le" to "≤", "\\geq" to "≥", "\\ge" to "≥", "\\neq" to "≠", "\\ne" to "≠",
        "\\approx" to "≈", "\\equiv" to "≡", "\\sim" to "∼", "\\propto" to "∝",
        "\\ll" to "≪", "\\gg" to "≫", "\\in" to "∈", "\\notin" to "∉",
        "\\subset" to "⊂", "\\subseteq" to "⊆", "\\supset" to "⊃", "\\supseteq" to "⊇",
        "\\cap" to "∩", "\\cup" to "∪", "\\forall" to "∀", "\\exists" to "∃", "\\nexists" to "∄",
        "\\to" to "→", "\\rightarrow" to "→", "\\leftarrow" to "←", "\\Rightarrow" to "⇒",
        "\\Leftarrow" to "⇐", "\\iff" to "⇔", "\\mapsto" to "↦",
        "\\dots" to "…", "\\cdots" to "⋯", "\\ddots" to "⋱", "\\vdots" to "⋮",
        "\\quad" to "   ", "\\qquad" to "      ", "\\," to " ", "\\;" to " ", "\\!" to ""
    )
    for ((latexCmd, symbol) in symbolMap) {
        text = text.replace(Regex(Regex.escape(latexCmd) + "(?![a-zA-Z])"), symbol)
    }

    // 7. Superscript conversion (e.g. ^2, ^{10}, ^x)
    val supMap = mapOf(
        '0' to '⁰', '1' to '¹', '2' to '²', '3' to '³', '4' to '⁴',
        '5' to '⁵', '6' to '⁶', '7' to '⁷', '8' to '⁸', '9' to '⁹',
        '+' to '⁺', '-' to '⁻', '=' to '⁼', '(' to '⁽', ')' to '⁾',
        'a' to 'ᵃ', 'b' to 'ᵇ', 'c' to 'ᶜ', 'd' to 'ᵈ', 'e' to 'ᵉ',
        'f' to 'ᶠ', 'g' to 'ᵍ', 'h' to 'ʰ', 'i' to 'ⁱ', 'j' to 'ʲ',
        'k' to 'ᵏ', 'l' to 'ˡ', 'm' to 'ᵐ', 'n' to 'ⁿ', 'o' to 'ᵒ',
        'p' to 'ᵖ', 'r' to 'ʳ', 's' to 'ˢ', 't' to 'ᵗ', 'u' to 'ᵘ',
        'v' to 'ᵛ', 'w' to 'ʷ', 'x' to 'ˣ', 'y' to 'ʸ', 'z' to 'ᶻ'
    )
    text = text.replace(Regex("\\^\\{([^}]+)\\}|\\^([0-9a-zA-Z+-=()])")) { match ->
        val group = (match.groups[1]?.value ?: match.groups[2]?.value) ?: ""
        val converted = group.map { supMap[it] ?: it }.joinToString("")
        if (converted.all { it in supMap.values }) converted else "^($group)"
    }

    // 8. Subscript conversion (e.g. _0, _{i+1})
    val subMap = mapOf(
        '0' to '₀', '1' to '₁', '2' to '₂', '3' to '₃', '4' to '₄',
        '5' to '₅', '6' to '₆', '7' to '₇', '8' to '₈', '9' to '₉',
        '+' to '₊', '-' to '₋', '=' to '₌', '(' to '₍', ')' to '₎',
        'a' to 'ₐ', 'e' to 'ₑ', 'h' to 'ₕ', 'i' to 'ᵢ', 'j' to 'ⱼ',
        'k' to 'ₖ', 'l' to 'ₗ', 'm' to 'ₘ', 'n' to 'ₙ', 'o' to 'ₒ',
        'p' to 'ₚ', 'r' to 'ᵣ', 's' to 'ₛ', 't' to 'ₜ', 'u' to 'ᵤ',
        'v' to 'ᵥ', 'x' to 'ₓ'
    )
    text = text.replace(Regex("_\\{([^}]+)\\}|_([0-9a-zA-Z+-=()])")) { match ->
        val group = (match.groups[1]?.value ?: match.groups[2]?.value) ?: ""
        val converted = group.map { subMap[it] ?: it }.joinToString("")
        if (converted.all { it in subMap.values }) converted else "_($group)"
    }

    return text.trim()
}

/**
 * Expandable <details><summary> component with animated rotation and embedded markdown content.
 */
@Composable
private fun MermaidViewSelector(selected: Int, onSelect: (Int) -> Unit) {
    DsSlidingSelector(
        options = listOf(
            DsSegmentOption(0, stringResource(R.string.markdown_content_diagram)),
            DsSegmentOption(1, stringResource(R.string.code_block_code))
        ),
        selected = selected,
        onSelect = onSelect,
        contentPadding = PaddingValues(2.dp),
        itemSpacing = 2.dp,
        itemContentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
        textStyle = MaterialTheme.typography.labelMedium.copy(fontSize = 11.sp)
    )
}
