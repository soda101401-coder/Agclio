package com.agclio.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.decode.SvgDecoder
import coil.request.ImageRequest
import com.agclio.ui.designsystem.DsSquircleShape
import com.agclio.ui.designsystem.dsGroupedCardColor
import com.agclio.ui.designsystem.dsReadableForeground
import java.net.URI

/**
 * Resolves real brand logos for MCP servers and plugins with multi-source fallback:
 * 1. Explicit logo URL / official catalog logo
 * 2. Official brand domain mapping (60+ common services)
 * 3. Root domain extracted from remote server URL
 * Each domain yields multiple favicon endpoints (Google S2 -> DuckDuckGo -> direct origin)
 * so icons load reliably even without proxy access.
 */
object BrandLogoResolver {
    private val GENERIC_HOSTS = setOf(
        "github.com", "www.github.com", "raw.githubusercontent.com",
        "gitlab.com", "www.gitlab.com",
        "npmjs.com", "www.npmjs.com", "pypi.org", "localhost", "127.0.0.1", "::1"
    )

    private val BRAND_DOMAINS: List<Pair<List<String>, String>> = listOf(
        listOf("github") to "github.com",
        listOf("gitlab") to "gitlab.com",
        listOf("linear") to "linear.app",
        listOf("notion") to "notion.so",
        listOf("figma") to "figma.com",
        listOf("slack") to "slack.com",
        listOf("sentry") to "sentry.io",
        listOf("supabase") to "supabase.com",
        listOf("stripe") to "stripe.com",
        listOf("vercel") to "vercel.com",
        listOf("netlify") to "netlify.com",
        listOf("cloudflare") to "cloudflare.com",
        listOf("atlassian", "jira", "confluence") to "atlassian.com",
        listOf("playwright") to "playwright.dev",
        listOf("firebase") to "firebase.google.com",
        listOf("stitch") to "stitch.withgoogle.com",
        listOf("context7") to "context7.com",
        listOf("asana") to "asana.com",
        listOf("posthog") to "posthog.com",
        listOf("datadog") to "datadoghq.com",
        listOf("mongodb", "mongo") to "mongodb.com",
        listOf("postgres", "postgresql") to "postgresql.org",
        listOf("sqlite") to "sqlite.org",
        listOf("redis") to "redis.io",
        listOf("prisma") to "prisma.io",
        listOf("docker") to "docker.com",
        listOf("kubernetes", "k8s") to "kubernetes.io",
        listOf("tavily") to "tavily.com",
        listOf("exa") to "exa.ai",
        listOf("huggingface", "hugging-face") to "huggingface.co",
        listOf("pinecone") to "pinecone.io",
        listOf("n8n") to "n8n.io",
        listOf("zapier") to "zapier.com",
        listOf("twilio") to "twilio.com",
        listOf("shopify") to "shopify.com",
        listOf("expo") to "expo.dev",
        listOf("canva") to "canva.com",
        listOf("postman") to "postman.com",
        listOf("mobbin") to "mobbin.com",
        listOf("greptile") to "greptile.com",
        listOf("laravel") to "laravel.com",
        listOf("typescript") to "typescriptlang.org",
        listOf("pyright", "python") to "python.org",
        listOf("rust-analyzer", "rust") to "rust-lang.org",
        listOf("gopls", "golang") to "go.dev",
        listOf("swift") to "swift.org",
        listOf("kotlin") to "kotlinlang.org",
        listOf("flutter", "dart") to "flutter.dev",
        listOf("android") to "developer.android.com",
        listOf("chrome", "puppeteer") to "developer.chrome.com",
        listOf("google-drive", "google-calendar", "google-docs", "google-sheets", "google-slides", "gmail", "google-maps", "gemini") to "ai.google.dev",
        listOf("claude", "anthropic") to "claude.ai",
        listOf("openai", "codex") to "openai.com",
        listOf("deepseek", "dsh") to "deepseek.com",
        listOf("feishu", "lark") to "feishu.cn",
        listOf("dingtalk") to "dingtalk.com",
        listOf("wechat", "weixin") to "weixin.qq.com",
        listOf("raycast") to "raycast.com",
        listOf("obsidian") to "obsidian.md",
        listOf("brave") to "search.brave.com",
        listOf("perplexity") to "perplexity.ai",
        listOf("aws", "amazon") to "aws.amazon.com",
        listOf("azure", "microsoft") to "azure.microsoft.com",
        listOf("aliyun", "alibaba", "qwen", "dashscope") to "aliyun.com",
        listOf("minimax") to "minimaxi.com",
        listOf("volcengine", "doubao") to "volcengine.com",
    )

    private fun normalizeKey(raw: String): String =
        raw.lowercase().replace(Regex("[^a-z0-9]+"), "")

    fun resolveDomain(
        name: String,
        extraUrl: String? = null,
        extraCandidates: List<String> = emptyList(),
    ): String? {
        val allCandidates = (listOf(name) + extraCandidates)
            .map { it.substringBefore('@').trim() }
            .filter { it.isNotEmpty() }

        val lowerTokens = allCandidates.map { it.lowercase() }
        for ((keywords, domain) in BRAND_DOMAINS) {
            if (lowerTokens.any { token ->
                    keywords.any { kw ->
                        token == kw ||
                            token.startsWith("$kw-") ||
                            token.endsWith("-$kw") ||
                            token.contains("-$kw-") ||
                            token.startsWith("${kw}_") ||
                            token.endsWith("_$kw") ||
                            token.contains(kw)
                    }
                }
            ) {
                return domain
            }
        }

        if (!extraUrl.isNullOrBlank()) {
            val host = runCatching { URI(extraUrl.trim()).host?.lowercase()?.trim('[', ']') }.getOrNull()
            if (!host.isNullOrBlank() && host !in GENERIC_HOSTS &&
                !host.startsWith("10.") && !host.startsWith("192.168.") && !host.endsWith(".local")
            ) {
                val root = host
                    .removePrefix("mcp.")
                    .removePrefix("api.")
                    .removePrefix("docs.")
                    .removePrefix("www.")
                if (root.isNotBlank() && '.' in root) return root
            }
        }
        return null
    }

    fun faviconCandidates(domain: String): List<String> = listOf(
        "https://www.google.com/s2/favicons?domain=$domain&sz=128",
        "https://icons.duckduckgo.com/ip3/$domain.ico",
        "https://$domain/favicon.ico",
    )

    fun resolveUrls(
        name: String,
        officialLogos: Map<String, String> = emptyMap(),
        explicitLogoUrl: String? = null,
        extraUrl: String? = null,
        extraCandidates: List<String> = emptyList(),
    ): List<String> {
        val urls = LinkedHashSet<String>()
        explicitLogoUrl?.trim()?.takeIf { it.startsWith("https://") || it.startsWith("http://") }?.let {
            urls.add(it)
        }
        val allCandidates = (listOf(name) + extraCandidates)
            .map { it.substringBefore('@').trim() }
            .filter { it.isNotEmpty() }
        for (raw in allCandidates) {
            val key = normalizeKey(raw)
            if (key.isNotEmpty()) {
                officialLogos[key]?.trim()?.takeIf { it.isNotEmpty() }?.let { urls.add(it) }
            }
        }
        resolveDomain(name, extraUrl, extraCandidates)?.let { domain ->
            urls.addAll(faviconCandidates(domain))
        }
        return urls.toList()
    }
}

private val BrandBadgePalette = listOf(
    Color(0xFF4F46E5),
    Color(0xFF0EA5E9),
    Color(0xFF10B981),
    Color(0xFFF59E0B),
    Color(0xFFEC4899),
    Color(0xFF8B5CF6),
    Color(0xFF14B8A6),
    Color(0xFFEF4444),
)

private fun brandAccentColor(seed: String): Color {
    val clean = seed.trim().lowercase()
    if (clean.isEmpty()) return BrandBadgePalette.first()
    val hash = clean.fold(0) { acc, c -> acc * 31 + c.code }
    return BrandBadgePalette[(hash and Int.MAX_VALUE) % BrandBadgePalette.size]
}

private fun brandMonogramInitial(name: String): String {
    val trimmed = name.trim()
    val unwrapped = if (trimmed.startsWith("@") && trimmed.contains("/")) {
        trimmed.substringAfter("/").ifBlank { trimmed.removePrefix("@") }
    } else {
        trimmed.removePrefix("@")
    }
    val ch = unwrapped.firstOrNull { it.isLetterOrDigit() } ?: trimmed.firstOrNull() ?: 'M'
    return ch.uppercaseChar().toString()
}

@Composable
fun BrandMonogramBadge(
    name: String,
    seed: String = name,
    size: Dp = 36.dp,
    cornerRadius: Dp = 10.dp,
    modifier: Modifier = Modifier,
) {
    val accent = remember(seed) { brandAccentColor(seed) }
    val initial = remember(name) { brandMonogramInitial(name) }
    val fill = accent.copy(alpha = 0.14f).compositeOver(dsGroupedCardColor())
    Box(
        modifier = modifier
            .size(size)
            .clip(DsSquircleShape(cornerRadius))
            .background(fill),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = initial,
            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
            color = dsReadableForeground(fill, accent),
        )
    }
}

/**
 * Real brand icon container with automatic multi-URL fallback (official SVG/PNG -> favicons -> vector icon or monogram).
 */
@Composable
fun BrandLogoBadge(
    displayName: String,
    logoUrls: List<String>,
    fallbackSeed: String = displayName,
    fallbackIcon: ImageVector? = null,
    size: Dp = 36.dp,
    cornerRadius: Dp = 10.dp,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val cleanUrls = remember(logoUrls) { logoUrls.map { it.trim() }.filter { it.isNotEmpty() }.distinct() }
    var candidateIndex by remember(cleanUrls) { mutableIntStateOf(0) }
    val currentUrl = cleanUrls.getOrNull(candidateIndex)
    if (currentUrl != null) {
        val innerSize = (size * 0.66f).coerceAtLeast(20.dp)
        val innerCorner = (cornerRadius - 4.dp).coerceAtLeast(4.dp)
        Box(
            modifier = modifier
                .size(size)
                .clip(DsSquircleShape(cornerRadius))
                .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f)),
            contentAlignment = Alignment.Center,
        ) {
            val request = remember(context, currentUrl) {
                ImageRequest.Builder(context)
                    .data(currentUrl)
                    .decoderFactory(SvgDecoder.Factory())
                    .crossfade(false)
                    .build()
            }
            AsyncImage(
                model = request,
                contentDescription = displayName,
                contentScale = ContentScale.Fit,
                onError = { candidateIndex += 1 },
                modifier = Modifier
                    .size(innerSize)
                    .clip(DsSquircleShape(innerCorner)),
            )
        }
    } else if (fallbackIcon != null) {
        Box(
            modifier = modifier.size(size),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = fallbackIcon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(22.dp),
            )
        }
    } else {
        BrandMonogramBadge(
            name = displayName,
            seed = fallbackSeed,
            size = size,
            cornerRadius = cornerRadius,
            modifier = modifier,
        )
    }
}
