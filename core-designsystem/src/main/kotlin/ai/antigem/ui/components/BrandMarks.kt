package ai.antigem.ui.components

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ModelFamily

/**
 * Brand mark descriptor pointing to bundled transparent SVG assets under
 * `core-ui-resources/src/main/assets/marks/` (sourced from `@lobehub/icons-static-svg`, MIT).
 *
 * @property monoAsset Monochrome SVG slug (uses `fill="currentColor"`, suitable for theme-adaptive tinting).
 * @property colorAsset Optional authentic brand-color SVG slug (`*-color.svg`); null when the brand mark is
 *                      inherently monochrome (e.g. OpenAI, Anthropic, OpenCode, xAI, Ollama).
 */
data class BrandMarkSpec(
    val monoAsset: String,
    val colorAsset: String? = null
) {
    fun assetUri(preferBrandColor: Boolean): String {
        val slug = if (preferBrandColor && colorAsset != null) colorAsset else monoAsset
        return "file:///android_asset/marks/$slug.svg"
    }

    fun usesColorArtwork(preferBrandColor: Boolean): Boolean =
        preferBrandColor && colorAsset != null
}

/**
 * Unified brand identity registry separating Agents, Model Brands, and API Providers.
 *
 * Unknown brands intentionally return `null` so callers render the plain name without
 * decorative initial-letter badges or arbitrary accent colors.
 */
object BrandMarks {

    private val ANTIGRAVITY = BrandMarkSpec("antigravity", "antigravity-color")
    private val CLAUDE = BrandMarkSpec("claude", "claude-color")
    private val CODEX = BrandMarkSpec("codex", "codex-color")
    private val OPENCODE = BrandMarkSpec("opencode")
    val PASEO = BrandMarkSpec("paseo")

    private val ANTHROPIC = BrandMarkSpec("anthropic")
    private val OPENAI = BrandMarkSpec("openai")
    private val GEMINI = BrandMarkSpec("gemini", "gemini-color")
    private val GOOGLE = BrandMarkSpec("google", "google-color")
    private val DEEPSEEK = BrandMarkSpec("deepseek", "deepseek-color")
    private val QWEN = BrandMarkSpec("qwen", "qwen-color")
    private val KIMI = BrandMarkSpec("kimi", "kimi-color")
    private val MOONSHOT = BrandMarkSpec("moonshot")
    private val MINIMAX = BrandMarkSpec("minimax", "minimax-color")
    private val ZHIPU = BrandMarkSpec("zhipu", "zhipu-color")
    private val ZAI = BrandMarkSpec("zai")
    private val GROK = BrandMarkSpec("grok")
    private val XAI = BrandMarkSpec("xai")
    private val META = BrandMarkSpec("meta", "meta-color")
    private val MISTRAL = BrandMarkSpec("mistral", "mistral-color")
    private val COHERE = BrandMarkSpec("cohere", "cohere-color")
    private val PERPLEXITY = BrandMarkSpec("perplexity", "perplexity-color")
    private val STEPFUN = BrandMarkSpec("stepfun", "stepfun-color")
    private val SENSENOVA = BrandMarkSpec("sensenova", "sensenova-color")

    private val OPENROUTER = BrandMarkSpec("openrouter")
    private val OLLAMA = BrandMarkSpec("ollama")
    private val LMSTUDIO = BrandMarkSpec("lmstudio")
    private val VERCEL = BrandMarkSpec("vercel")
    private val BEDROCK = BrandMarkSpec("bedrock", "bedrock-color")
    private val AZURE = BrandMarkSpec("azure", "azure-color")
    private val CLOUDFLARE = BrandMarkSpec("cloudflare", "cloudflare-color")
    private val HUGGINGFACE = BrandMarkSpec("huggingface", "huggingface-color")
    private val NVIDIA = BrandMarkSpec("nvidia", "nvidia-color")
    private val GROQ = BrandMarkSpec("groq")
    private val TOGETHER = BrandMarkSpec("together", "together-color")
    private val FIREWORKS = BrandMarkSpec("fireworks", "fireworks-color")
    private val DEEPINFRA = BrandMarkSpec("deepinfra", "deepinfra-color")
    private val CEREBRAS = BrandMarkSpec("cerebras", "cerebras-color")
    private val SAMBANOVA = BrandMarkSpec("sambanova", "sambanova-color")
    private val SILICONCLOUD = BrandMarkSpec("siliconcloud", "siliconcloud-color")
    private val VOLCENGINE = BrandMarkSpec("volcengine", "volcengine-color")
    private val ALIBABA = BrandMarkSpec("alibaba", "alibaba-color")
    private val TENCENT = BrandMarkSpec("tencent", "tencent-color")
    private val MODELSCOPE = BrandMarkSpec("modelscope", "modelscope-color")
    private val POE = BrandMarkSpec("poe")
    private val NOVITA = BrandMarkSpec("novita", "novita-color")
    private val NEBIUS = BrandMarkSpec("nebius")
    private val AIHUBMIX = BrandMarkSpec("aihubmix", "aihubmix-color")
    private val AI302 = BrandMarkSpec("ai302", "ai302-color")
    private val ZENMUX = BrandMarkSpec("zenmux")
    private val QINIU = BrandMarkSpec("qiniu", "qiniu-color")
    private val GITHUB = BrandMarkSpec("github")
    private val COPILOT = BrandMarkSpec("copilot", "copilot-color")

    private val LINUX_DISTROS = mapOf(
        "ubuntu" to BrandMarkSpec("linux-ubuntu"),
        "debian" to BrandMarkSpec("linux-debian"),
        "alpine" to BrandMarkSpec("linux-alpinelinux"),
        "fedora" to BrandMarkSpec("linux-fedora"),
        "rocky" to BrandMarkSpec("linux-rockylinux")
    )

    /** Canonical distribution IDs, including LinuxTerminalRuntime enum names. */
    fun forLinuxDistro(distroId: String): BrandMarkSpec? =
        LINUX_DISTROS[when (val key = normalizeKey(distroId)) {
            "alpinelinux" -> "alpine"
            "rockylinux" -> "rocky"
            else -> key
        }]

    /** 1. Agent brand mapping. */
    fun forAgent(agent: AgentKind): BrandMarkSpec = when (agent) {
        AgentKind.AGY -> ANTIGRAVITY
        AgentKind.CLAUDE -> CLAUDE
        AgentKind.CODEX -> CODEX
        AgentKind.OPENCODE -> OPENCODE
        AgentKind.DSH -> DEEPSEEK
    }

    /** Bundled ACP agent identities; use the Registry icon for other known agents. */
    fun forAcpAgent(registryId: String?): BrandMarkSpec? = when (registryId?.trim()?.lowercase()) {
        "agy", "antigravity-acp" -> ANTIGRAVITY
        "claude", "claude-acp" -> CLAUDE
        "codex", "codex-acp" -> CODEX
        "opencode", "opencode-v2" -> OPENCODE
        "dsh", "deepseek-harness" -> DEEPSEEK
        "gemini" -> GEMINI
        "qwen-code" -> QWEN
        "kimi", "kimi-code" -> KIMI
        "github-copilot", "github-copilot-cli" -> COPILOT
        else -> null
    }

    /**
     * 2. Model brand mapping (prefers explicit model id / display name, then falls back to [family]).
     * Returns `null` when the model brand is unknown.
     */
    fun forModel(
        modelId: String,
        displayName: String = "",
        family: ModelFamily? = null
    ): BrandMarkSpec? {
        val rawId = modelId.trim().lowercase()
        val idTail = rawId.substringAfterLast('/').substringAfterLast(':')
        val name = displayName.trim().lowercase()

        fun matches(vararg tokens: String): Boolean =
            tokens.any { t -> idTail.startsWith(t) || idTail.contains(t) || name.startsWith(t) || name.contains(t) }

        return when {
            matches("claude", "sonnet", "opus", "haiku") -> CLAUDE
            matches("gemini", "gemma") -> GEMINI
            matches("codex") -> CODEX
            matches("gpt-", "gpt4", "gpt5", "chatgpt", "o1-", "o3-", "o4-", "openai") ||
                idTail in setOf("o1", "o3", "o4", "o1-mini", "o3-mini", "o4-mini") -> OPENAI
            matches("deepseek") -> DEEPSEEK
            matches("qwen", "qwq") -> QWEN
            matches("kimi") -> KIMI
            matches("moonshot") -> MOONSHOT
            matches("minimax", "abab") -> MINIMAX
            matches("glm-", "glm4", "glm5", "chatglm", "zhipu") -> ZHIPU
            matches("grok") -> GROK
            matches("llama", "meta-llama") -> META
            matches("mistral", "mixtral", "codestral", "pixtral", "devstral") -> MISTRAL
            matches("command-r", "cohere") -> COHERE
            matches("sonar", "perplexity") -> PERPLEXITY
            matches("step-", "stepfun") -> STEPFUN
            matches("sensenova") -> SENSENOVA
            matches("nemotron", "nvidia") -> NVIDIA
            matches("doubao", "seed-") -> VOLCENGINE
            matches("hunyuan") -> TENCENT
            rawId.contains('/') -> forProvider(rawId.substringBefore('/'))
            rawId.contains(':') -> forProvider(rawId.substringBefore(':'))
            family == ModelFamily.CLAUDE -> CLAUDE
            family == ModelFamily.GEMINI -> GEMINI
            else -> null
        }
    }

    /**
     * 3. API Provider mapping (prefers canonical provider id, then falls back to provider display name).
     * Returns `null` when the provider is unknown.
     */
    fun forProvider(
        providerId: String,
        providerName: String = ""
    ): BrandMarkSpec? {
        val candidates = listOf(providerId, providerName)
            .map { normalizeKey(it) }
            .filter { it.isNotEmpty() }

        for (key in candidates) {
            PROVIDER_EXACT[key]?.let { return it }
        }
        for (key in candidates) {
            when {
                key.contains("anthropic") -> return ANTHROPIC
                key.contains("claude") -> return CLAUDE
                key.contains("copilot") -> return COPILOT
                key.contains("github") -> return GITHUB
                key.contains("openai") || key.contains("chatgpt") -> return OPENAI
                key.contains("codex") -> return CODEX
                key.contains("opencode") -> return OPENCODE
                key.contains("paseo") -> return PASEO
                key.contains("antigravity") -> return ANTIGRAVITY
                key.contains("gemini") -> return GEMINI
                key.contains("google") || key.contains("vertex") -> return GOOGLE
                key.contains("openrouter") -> return OPENROUTER
                key.contains("deepseek") -> return DEEPSEEK
                key.contains("kimi") -> return KIMI
                key.contains("moonshot") -> return MOONSHOT
                key.contains("qwen") || key.contains("dashscope") || key.contains("alibaba") || key.contains("aliyun") -> return ALIBABA
                key.contains("minimax") -> return MINIMAX
                key.contains("zhipu") || key.contains("bigmodel") -> return ZHIPU
                key == "zai" || key.contains("z.ai") -> return ZAI
                key.contains("grok") -> return GROK
                key.contains("xai") -> return XAI
                key.contains("mistral") -> return MISTRAL
                key.contains("meta") -> return META
                key.contains("cohere") -> return COHERE
                key.contains("perplexity") -> return PERPLEXITY
                key.contains("ollama") -> return OLLAMA
                key.contains("lmstudio") -> return LMSTUDIO
                key.contains("vercel") -> return VERCEL
                key.contains("bedrock") || key.contains("aws") -> return BEDROCK
                key.contains("azure") -> return AZURE
                key.contains("cloudflare") -> return CLOUDFLARE
                key.contains("huggingface") -> return HUGGINGFACE
                key.contains("nvidia") -> return NVIDIA
                key.contains("groq") -> return GROQ
                key.contains("together") -> return TOGETHER
                key.contains("fireworks") -> return FIREWORKS
                key.contains("deepinfra") -> return DEEPINFRA
                key.contains("cerebras") -> return CEREBRAS
                key.contains("sambanova") -> return SAMBANOVA
                key.contains("siliconflow") || key.contains("siliconcloud") -> return SILICONCLOUD
                key.contains("volcengine") || key.contains("ark") || key.contains("doubao") -> return VOLCENGINE
                key.contains("tencent") || key.contains("hunyuan") -> return TENCENT
                key.contains("modelscope") -> return MODELSCOPE
                key.contains("stepfun") -> return STEPFUN
                key.contains("sensenova") -> return SENSENOVA
                key.contains("poe") -> return POE
                key.contains("novita") -> return NOVITA
                key.contains("nebius") -> return NEBIUS
                key.contains("aihubmix") -> return AIHUBMIX
                key.contains("302ai") || key.contains("ai302") -> return AI302
                key.contains("zenmux") -> return ZENMUX
                key.contains("qiniu") -> return QINIU
            }
        }
        return null
    }

    internal fun allReferencedAssets(): Set<String> = buildSet {
        listOf(
            ANTIGRAVITY, CLAUDE, CODEX, OPENCODE, PASEO,
            ANTHROPIC, OPENAI, GEMINI, GOOGLE, DEEPSEEK, QWEN, KIMI, MOONSHOT, MINIMAX,
            ZHIPU, ZAI, GROK, XAI, META, MISTRAL, COHERE, PERPLEXITY, STEPFUN, SENSENOVA,
            OPENROUTER, OLLAMA, LMSTUDIO, VERCEL, BEDROCK, AZURE, CLOUDFLARE, HUGGINGFACE,
            NVIDIA, GROQ, TOGETHER, FIREWORKS, DEEPINFRA, CEREBRAS, SAMBANOVA, SILICONCLOUD,
            VOLCENGINE, ALIBABA, TENCENT, MODELSCOPE, POE, NOVITA, NEBIUS, AIHUBMIX, AI302,
            ZENMUX, QINIU, GITHUB, COPILOT
        ).plus(LINUX_DISTROS.values).forEach { spec ->
            add(spec.monoAsset)
            spec.colorAsset?.let(::add)
        }
    }

    private fun normalizeKey(raw: String): String =
        raw.trim().lowercase().replace(Regex("[^a-z0-9.]"), "")

    private val PROVIDER_EXACT: Map<String, BrandMarkSpec> = mapOf(
        "anthropic" to ANTHROPIC,
        "claude" to CLAUDE,
        "claudeagent" to CLAUDE,
        "claudecode" to CLAUDE,
        "openai" to OPENAI,
        "chatgpt" to OPENAI,
        "codex" to CODEX,
        "opencode" to OPENCODE,
        "opencodego" to OPENCODE,
        "opencodezen" to OPENCODE,
        "paseo" to PASEO,
        "antigravity" to ANTIGRAVITY,
        "agy" to ANTIGRAVITY,
        "google" to GOOGLE,
        "googlevertex" to GOOGLE,
        "vertex" to GOOGLE,
        "gemini" to GEMINI,
        "github" to GITHUB,
        "githubcopilot" to COPILOT,
        "copilot" to COPILOT,
        "openrouter" to OPENROUTER,
        "deepseek" to DEEPSEEK,
        "qwen" to QWEN,
        "alibaba" to ALIBABA,
        "alibabacloud" to ALIBABA,
        "dashscope" to ALIBABA,
        "kimi" to KIMI,
        "moonshot" to MOONSHOT,
        "moonshotai" to MOONSHOT,
        "minimax" to MINIMAX,
        "zhipu" to ZHIPU,
        "zhipuai" to ZHIPU,
        "zai" to ZAI,
        "z.ai" to ZAI,
        "xai" to XAI,
        "grok" to GROK,
        "meta" to META,
        "mistral" to MISTRAL,
        "cohere" to COHERE,
        "perplexity" to PERPLEXITY,
        "ollama" to OLLAMA,
        "lmstudio" to LMSTUDIO,
        "vercel" to VERCEL,
        "bedrock" to BEDROCK,
        "amazonbedrock" to BEDROCK,
        "azure" to AZURE,
        "azureopenai" to AZURE,
        "cloudflare" to CLOUDFLARE,
        "huggingface" to HUGGINGFACE,
        "nvidia" to NVIDIA,
        "groq" to GROQ,
        "together" to TOGETHER,
        "togetherai" to TOGETHER,
        "fireworks" to FIREWORKS,
        "fireworksai" to FIREWORKS,
        "deepinfra" to DEEPINFRA,
        "cerebras" to CEREBRAS,
        "sambanova" to SAMBANOVA,
        "siliconcloud" to SILICONCLOUD,
        "siliconflow" to SILICONCLOUD,
        "volcengine" to VOLCENGINE,
        "tencent" to TENCENT,
        "modelscope" to MODELSCOPE,
        "stepfun" to STEPFUN,
        "sensenova" to SENSENOVA,
        "poe" to POE,
        "novita" to NOVITA,
        "nebius" to NEBIUS,
        "aihubmix" to AIHUBMIX,
        "ai302" to AI302,
        "302ai" to AI302,
        "zenmux" to ZENMUX,
        "qiniu" to QINIU
    )
}
