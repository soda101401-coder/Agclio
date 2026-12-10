package ai.antigem.ui.settings

import ai.antigem.data.agent.agy.AgyNativePluginManager
import java.net.URL

/**
 * Resolves colorful official brand logos (from AGY official/partner catalogs or official website favicons)
 * for plugins and MCP servers across Claude Code, AGY, and other catalogs.
 */
internal object CatalogLogoResolver {
    private val GENERIC_HOSTS = setOf(
        "github.com", "www.github.com", "raw.githubusercontent.com",
        "gitlab.com", "www.gitlab.com",
        "npmjs.com", "www.npmjs.com", "pypi.org", "localhost", "127.0.0.1"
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
        listOf("raycast") to "raycast.com",
        listOf("obsidian") to "obsidian.md",
        listOf("brave") to "search.brave.com",
        listOf("perplexity") to "perplexity.ai",
        listOf("aws", "amazon") to "aws.amazon.com",
        listOf("azure", "microsoft") to "azure.microsoft.com"
    )

    fun resolve(
        name: String,
        officialLogos: Map<String, String> = emptyMap(),
        extraUrl: String? = null,
        extraCandidates: List<String> = emptyList(),
    ): String? {
        val allCandidates = (listOf(name) + extraCandidates)
            .map { it.substringBefore('@').trim() }
            .filter { it.isNotEmpty() }

        for (raw in allCandidates) {
            val key = AgyNativePluginManager.normalizeCatalogKey(raw)
            if (key.isNotEmpty()) {
                officialLogos[key]?.let { return it }
            }
        }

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
                return faviconUrl(domain)
            }
        }

        if (!extraUrl.isNullOrBlank()) {
            val host = runCatching { URL(extraUrl).host.lowercase() }.getOrNull()
            if (!host.isNullOrBlank() && host !in GENERIC_HOSTS) {
                val root = host
                    .removePrefix("mcp.")
                    .removePrefix("api.")
                    .removePrefix("docs.")
                    .removePrefix("www.")
                if (root.isNotBlank()) return faviconUrl(root)
            }
        }

        return null
    }

    private fun faviconUrl(domain: String): String =
        "https://www.google.com/s2/favicons?domain=$domain&sz=128"
}
