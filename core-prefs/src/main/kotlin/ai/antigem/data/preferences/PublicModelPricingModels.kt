package ai.antigem.data.preferences

import java.util.Locale

/** Display currency for equivalent API cost in Token Stats. */
enum class CostDisplayCurrency(val symbol: String, val code: String) {
    USD("$", "USD"),
    CNY("¥", "CNY"),
    ;

    companion object {
        fun fromCode(code: String?): CostDisplayCurrency =
            if (code.equals("CNY", ignoreCase = true)) CNY else USD
    }
}

/** Daily-synced USD -> CNY reference exchange rate snapshot. */
data class FxRateSnapshot(
    val usdToCny: Double = DEFAULT_USD_TO_CNY,
    val updatedAtMs: Long = 0L,
    val rateDate: String = "",
    val source: String = "default",
) {
    companion object {
        const val DEFAULT_USD_TO_CNY = 7.25
    }
}

/**
 * Per-1M-token USD pricing rates for a single model.
 * Null optional rates fall back during cost estimation:
 * - [cacheReadPerMillion] -> [inputPerMillion]
 * - [cacheWritePerMillion] -> [inputPerMillion]
 * - [reasoningPerMillion] -> [outputPerMillion]
 */
data class ModelTokenRates(
    val inputPerMillion: Double,
    val outputPerMillion: Double,
    val cacheReadPerMillion: Double? = null,
    val cacheWritePerMillion: Double? = null,
    val reasoningPerMillion: Double? = null,
) {
    /** Computes equivalent API cost in USD from disjoint 5-dimension token counts. */
    fun estimateCostUsd(
        inputTokens: Long,
        outputTokens: Long,
        reasoningTokens: Long = 0L,
        cacheReadTokens: Long = 0L,
        cacheWriteTokens: Long = 0L,
    ): Double {
        val safeIn = inputTokens.coerceAtLeast(0L)
        val safeOut = outputTokens.coerceAtLeast(0L)
        val safeReason = reasoningTokens.coerceAtLeast(0L)
        val safeCacheRead = cacheReadTokens.coerceAtLeast(0L)
        val safeCacheWrite = cacheWriteTokens.coerceAtLeast(0L)
        val rCacheRead = cacheReadPerMillion ?: inputPerMillion
        val rCacheWrite = cacheWritePerMillion ?: inputPerMillion
        val rReason = reasoningPerMillion ?: outputPerMillion
        val total = (
            safeIn * inputPerMillion +
                safeCacheRead * rCacheRead +
                safeCacheWrite * rCacheWrite +
                safeOut * outputPerMillion +
                safeReason * rReason
            ) / 1_000_000.0
        return if (total.isFinite() && total >= 0.0) total else 0.0
    }

    internal fun estimateCostUsd(bucket: TokenUsageBucket): Double = estimateCostUsd(
        inputTokens = bucket.inputTokens,
        outputTokens = bucket.outputTokens,
        reasoningTokens = bucket.reasoningTokens,
        cacheReadTokens = bucket.cacheReadTokens,
        cacheWriteTokens = bucket.cacheWriteTokens,
    )
}

/**
 * Immutable snapshot of parsed public model pricing rates.
 *
 * [scopedRates] keys are `"<canonical_provider>/<normalized_model_id>"` (e.g. `"anthropic/claude-sonnet-4-5"`).
 * [bareRates] keys are `"<normalized_model_id>"` (preferring canonical first-party providers over resellers).
 */
data class ModelPricingSnapshot(
    val scopedRates: Map<String, ModelTokenRates> = emptyMap(),
    val bareRates: Map<String, ModelTokenRates> = emptyMap(),
    val updatedAtMs: Long = 0L,
    val source: String = "",
) {
    val isEmpty: Boolean
        get() = bareRates.isEmpty() && scopedRates.isEmpty()

    /**
     * Resolves [ModelTokenRates] for `(engineId, modelId)` using 4-tier automatic normalization:
     * 1. Exact provider-scoped or bare normalized match (including `.` <-> `-` version variants)
     * 2. Stripped effort parentheses (`(Medium)`, `(High)`, `(Thinking)`...) & separator normalization
     * 3. Stripped date/release suffixes (`-YYYYMMDD`, `-YYYY-MM-DD`, `-MMDD`, `-latest`, `-preview`, `-exp`...)
     * 4. Longest token-boundary prefix match (within provider first, then global bare catalog)
     *
     * Returns `null` when the model is unknown or absent from the catalog (never fakes `$0.00`).
     */
    fun resolve(engineId: String, modelId: String): ModelTokenRates? {
        if (isEmpty) return null
        val rawTrimmed = modelId.trim()
        if (rawTrimmed.isEmpty() ||
            rawTrimmed.equals("unknown", ignoreCase = true) ||
            rawTrimmed.equals("unknown model", ignoreCase = true)
        ) {
            return null
        }

        val (explicitProvider, rawBody) = splitProviderPrefix(rawTrimmed)
        val providerHint = explicitProvider ?: inferProviderHint(engineId, rawBody)
        val baseNorm = normalizeModelToken(rawBody)
        if (baseNorm.isEmpty()) return null

        // Tier 1 & 2: Exact normalized match (plus dot/dash version variants)
        lookupExact(providerHint, baseNorm)?.let { return it }

        // Tier 3: Strip trailing date / release / channel tags iteratively
        val stripped = stripTrailingVersionTags(baseNorm)
        if (stripped != baseNorm && stripped.isNotEmpty()) {
            lookupExact(providerHint, stripped)?.let { return it }
        }

        // Tier 4: Longest token-boundary prefix match
        val candidates = buildVariantList(baseNorm, stripped)
        if (providerHint != null) {
            val prefix = "$providerHint/"
            findLongestPrefixMatch(
                candidates = candidates,
                entries = scopedRates,
                keyTransform = { key -> if (key.startsWith(prefix)) key.removePrefix(prefix) else null },
            )?.let { return it }
        }
        return findLongestPrefixMatch(
            candidates = candidates,
            entries = bareRates,
            keyTransform = { it },
        )
    }

    /** Estimates equivalent API USD cost for a single [TokenUsageBucket], or `null` if model is unpriced. */
    fun estimateBucketCostUsd(bucket: TokenUsageBucket): Double? {
        if (bucket.totalTokens <= 0L) return null
        val rates = resolve(bucket.engineId, bucket.modelId) ?: return null
        return rates.estimateCostUsd(bucket)
    }

    private fun lookupExact(providerHint: String?, norm: String): ModelTokenRates? {
        val variants = buildVersionVariants(norm)
        if (providerHint != null) {
            for (v in variants) {
                scopedRates["$providerHint/$v"]?.let { return it }
            }
        }
        for (v in variants) {
            bareRates[v]?.let { return it }
        }
        return null
    }

    companion object {
        private val EFFORT_PAREN_REGEX = Regex(
            """\s*\((?:minimal|low|medium|high|max|xhigh|thinking|non-thinking|reasoning|fast|default|auto|standard|extended|preview)\)\s*$""",
            RegexOption.IGNORE_CASE,
        )
        private val CLAUDE_VER_FIRST_REGEX = Regex("""^claude-(\d+(?:[.-]\d+)?)-(opus|sonnet|haiku)(.*)$""")
        private val CLAUDE_TIER_FIRST_REGEX = Regex("""^claude-(opus|sonnet|haiku)-(\d+(?:[.-]\d+)?)(.*)$""")
        private val TRAILING_TAG_PATTERNS = listOf(
            Regex("""-(?:20\d{2}-\d{2}-\d{2})$"""),
            Regex("""-(?:20\d{6})$"""),
            Regex("""-(?:0\d|1[0-2])(?:[0-2]\d|3[01])$"""),
            Regex("""-(?:latest|preview|exp|experimental|beta|alpha|stable|thinking)$"""),
            Regex(""":(?:free|beta|extended|thinking)$"""),
        )
        private val MULTI_DASH_REGEX = Regex("""-+""")
        private val DIGIT_DOT_DIGIT = Regex("""(\d)\.(\d)""")
        private val DIGIT_DASH_DIGIT = Regex("""(\d)-(\d)""")

        internal fun canonicalProvider(raw: String?): String? {
            val p = raw?.trim()?.lowercase(Locale.ROOT)?.ifEmpty { null } ?: return null
            return when (p) {
                "openai", "codex" -> "openai"
                "anthropic", "claude" -> "anthropic"
                "google", "gemini", "google-ai", "google-gemini" -> "google"
                "deepseek", "dsh" -> "deepseek"
                "xai", "x-ai" -> "xai"
                "mistral", "mistralai" -> "mistral"
                "qwen", "alibaba", "dashscope" -> "alibaba"
                "moonshot", "moonshotai", "kimi" -> "moonshotai"
                "zhipu", "zhipuai", "glm" -> "zhipuai"
                "minimax" -> "minimax"
                "cohere" -> "cohere"
                "perplexity" -> "perplexity"
                "meta", "meta-llama" -> "meta"
                "models" -> null
                else -> p
            }
        }

        internal fun splitProviderPrefix(rawModelId: String): Pair<String?, String> {
            val slashIdx = rawModelId.indexOf('/')
            if (slashIdx > 0 && slashIdx < rawModelId.length - 1) {
                val head = rawModelId.substring(0, slashIdx)
                val tail = rawModelId.substring(slashIdx + 1)
                if (head.equals("models", ignoreCase = true)) {
                    return null to tail
                }
                return canonicalProvider(head) to tail
            }
            val colonIdx = rawModelId.indexOf(':')
            if (colonIdx > 0 && colonIdx < rawModelId.length - 1) {
                val head = rawModelId.substring(0, colonIdx)
                val tail = rawModelId.substring(colonIdx + 1)
                // Only treat `<provider>:<model>` as a provider prefix when the suffix isn't a tag like `:free`
                if (tail.length > 4 && !tail.equals("latest", ignoreCase = true)) {
                    return canonicalProvider(head) to tail
                }
            }
            return null to rawModelId
        }

        internal fun inferProviderHint(engineId: String, rawBody: String): String? {
            val lowerBody = rawBody.lowercase(Locale.ROOT)
            when {
                lowerBody.startsWith("claude") -> return "anthropic"
                lowerBody.startsWith("gemini") -> return "google"
                lowerBody.startsWith("deepseek") -> return "deepseek"
                lowerBody.startsWith("grok") -> return "xai"
                lowerBody.startsWith("gpt") ||
                    lowerBody.startsWith("chatgpt") ||
                    lowerBody.startsWith("o1") ||
                    lowerBody.startsWith("o3") ||
                    lowerBody.startsWith("o4") -> return "openai"
                lowerBody.startsWith("qwen") -> return "alibaba"
                lowerBody.startsWith("kimi") || lowerBody.startsWith("moonshot") -> return "moonshotai"
                lowerBody.startsWith("glm") -> return "zhipuai"
                lowerBody.startsWith("mistral") || lowerBody.startsWith("codestral") -> return "mistral"
            }
            val lowerEngine = engineId.trim().lowercase(Locale.ROOT)
            return when {
                lowerEngine == "claude" -> "anthropic"
                lowerEngine == "codex" -> "openai"
                lowerEngine == "dsh" -> "deepseek"
                lowerEngine.startsWith("acp:") -> canonicalProvider(lowerEngine.substringAfter(':'))
                else -> null
            }
        }

        internal fun normalizeModelToken(rawBody: String): String {
            var s = rawBody.trim()
            while (EFFORT_PAREN_REGEX.containsMatchIn(s)) {
                s = EFFORT_PAREN_REGEX.replace(s, "").trim()
            }
            s = s.lowercase(Locale.ROOT)
                .replace(' ', '-')
                .replace('_', '-')
            s = MULTI_DASH_REGEX.replace(s, "-").trim('-')
            return s
        }

        internal fun stripTrailingVersionTags(norm: String): String {
            var current = norm
            repeat(4) {
                var changed = false
                for (regex in TRAILING_TAG_PATTERNS) {
                    val next = regex.replace(current, "").trimEnd('-')
                    if (next != current && next.length >= 3) {
                        current = next
                        changed = true
                    }
                }
                if (!changed) return current
            }
            return current
        }

        private fun buildVersionVariants(norm: String): List<String> {
            val seeds = LinkedHashSet<String>(2)
            seeds.add(norm)
            CLAUDE_VER_FIRST_REGEX.matchEntire(norm)?.let { m ->
                seeds.add("claude-${m.groupValues[2]}-${m.groupValues[1]}${m.groupValues[3]}")
            }
            CLAUDE_TIER_FIRST_REGEX.matchEntire(norm)?.let { m ->
                seeds.add("claude-${m.groupValues[2]}-${m.groupValues[1]}${m.groupValues[3]}")
            }
            val out = LinkedHashSet<String>(6)
            for (seed in seeds) {
                out.add(seed)
                out.add(DIGIT_DOT_DIGIT.replace(seed, "$1-$2"))
                out.add(DIGIT_DASH_DIGIT.replace(seed, "$1.$2"))
            }
            return out.toList()
        }

        private fun buildVariantList(baseNorm: String, stripped: String): List<String> {
            val out = LinkedHashSet<String>(6)
            out.addAll(buildVersionVariants(baseNorm))
            if (stripped != baseNorm && stripped.isNotEmpty()) {
                out.addAll(buildVersionVariants(stripped))
            }
            return out.toList()
        }

        private fun findLongestPrefixMatch(
            candidates: List<String>,
            entries: Map<String, ModelTokenRates>,
            keyTransform: (String) -> String?,
        ): ModelTokenRates? {
            var bestLen = 0
            var bestRates: ModelTokenRates? = null
            for ((rawKey, rates) in entries) {
                val k = keyTransform(rawKey) ?: continue
                if (k.length < 5) continue
                val kStripped = stripTrailingVersionTags(k)
                for (candidate in candidates) {
                    val forwardPrefix =
                        candidate.length > k.length &&
                            candidate.startsWith(k) &&
                            (candidate[k.length] == '-' || candidate[k.length] == '.')
                    val datedCatalogVariant =
                        k.length > candidate.length &&
                            kStripped == candidate
                    if (forwardPrefix || datedCatalogVariant) {
                        val score = if (datedCatalogVariant) candidate.length + 100 else k.length
                        if (score > bestLen) {
                            bestLen = score
                            bestRates = rates
                        }
                    }
                }
            }
            return bestRates
        }
    }
}
