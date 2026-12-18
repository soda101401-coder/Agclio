package ai.antigem.data.preferences

import android.content.Context
import android.content.SharedPreferences
import android.util.AtomicFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream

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
        return rates.estimateCostUsd(
            inputTokens = bucket.inputTokens,
            outputTokens = bucket.outputTokens,
            reasoningTokens = bucket.reasoningTokens,
            cacheReadTokens = bucket.cacheReadTokens,
            cacheWriteTokens = bucket.cacheWriteTokens,
        )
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
            """\s*\((?:minimal|low|medium|high|max|xhigh|thinking|reasoning|fast|default|auto|standard|extended)\)\s*$""",
            RegexOption.IGNORE_CASE,
        )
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
            val out = LinkedHashSet<String>(3)
            out.add(norm)
            val dotToDash = DIGIT_DOT_DIGIT.replace(norm, "$1-$2")
            out.add(dotToDash)
            val dashToDot = DIGIT_DASH_DIGIT.replace(norm, "$1.$2")
            out.add(dashToDot)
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

/**
 * Automatic public model pricing catalog with 24h local cache and zero-API-key sync.
 *
 * Primary source: `https://models.dev/api.json` (structured per-1M USD rates across 200+ providers).
 * Fallback source: LiteLLM `model_prices_and_context_window.json` (per-token USD rates).
 */
object PublicModelPricingCatalog {

    private const val PREFS_NAME = "public_model_pricing_meta"
    private const val KEY_LAST_FETCH_MS = "last_fetch_ms"
    private const val KEY_ETAG = "etag"
    private const val KEY_SOURCE = "source"
    private const val KEY_FX_USD_TO_CNY = "fx_usd_to_cny"
    private const val KEY_FX_LAST_FETCH_MS = "fx_last_fetch_ms"
    private const val KEY_FX_DATE = "fx_date"
    private const val KEY_FX_SOURCE = "fx_source"
    private const val KEY_DISPLAY_CURRENCY = "display_currency"
    private const val CACHE_FILE_NAME = "public_model_pricing_v1.json"

    private const val SOURCE_MODELS_DEV = "models.dev"
    private const val SOURCE_LITELLM = "litellm"
    private const val SOURCE_FRANKFURTER = "frankfurter"
    private const val SOURCE_OPEN_ER_API = "open.er-api"
    private const val URL_MODELS_DEV = "https://models.dev/api.json"
    private const val URL_LITELLM =
        "https://raw.githubusercontent.com/BerriAI/litellm/main/model_prices_and_context_window.json"
    private const val URL_FX_FRANKFURTER = "https://api.frankfurter.app/latest?from=USD&to=CNY"
    private const val URL_FX_OPEN_ER_API = "https://open.er-api.com/v6/latest/USD"

    private const val REFRESH_INTERVAL_MS = 24L * 60L * 60L * 1000L
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 15_000
    private const val MAX_RESPONSE_BYTES = 16 * 1024 * 1024

    private val CANONICAL_PROVIDERS = setOf(
        "openai",
        "anthropic",
        "google",
        "deepseek",
        "xai",
        "mistral",
        "alibaba",
        "moonshotai",
        "zhipuai",
        "minimax",
        "cohere",
        "perplexity",
        "meta",
    )

    private val jsonParser = Json { ignoreUnknownKeys = true; isLenient = true }
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val initialized = AtomicBoolean(false)
    private val refreshing = AtomicBoolean(false)

    @Volatile
    private var cacheFile: AtomicFile? = null

    @Volatile
    private var metaPrefs: SharedPreferences? = null

    private val _snapshot = MutableStateFlow(ModelPricingSnapshot())
    val snapshot: StateFlow<ModelPricingSnapshot> = _snapshot.asStateFlow()

    private val _fxRate = MutableStateFlow(FxRateSnapshot())
    val fxRate: StateFlow<FxRateSnapshot> = _fxRate.asStateFlow()

    private val _displayCurrency = MutableStateFlow(CostDisplayCurrency.USD)
    val displayCurrency: StateFlow<CostDisplayCurrency> = _displayCurrency.asStateFlow()

    /** Persists the user's preferred Token Stats display currency (`USD` or `CNY`). */
    fun setDisplayCurrency(currency: CostDisplayCurrency) {
        if (_displayCurrency.value == currency) return
        _displayCurrency.value = currency
        metaPrefs?.edit()?.putString(KEY_DISPLAY_CURRENCY, currency.code)?.apply()
    }

    /** Idempotent initialization; loads persisted currency/FX immediately and pricing cache off-thread. */
    fun init(context: Context) {
        if (!initialized.compareAndSet(false, true)) return
        val app = context.applicationContext
        val file = AtomicFile(File(app.noBackupFilesDir, CACHE_FILE_NAME))
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        cacheFile = file
        metaPrefs = prefs

        _displayCurrency.value = CostDisplayCurrency.fromCode(prefs.getString(KEY_DISPLAY_CURRENCY, null))
        readCachedFxRate(prefs)?.let { _fxRate.value = it }

        ioScope.launch {
            val cached = readCachedSnapshot(file, prefs)
            if (cached != null && !cached.isEmpty) {
                _snapshot.value = cached
            }
        }
    }

    /**
     * Triggers an asynchronous background refresh if either the pricing table or the daily
     * USD->CNY exchange rate is missing or older than 24h. Safe to call from `LaunchedEffect`.
     */
    fun refreshIfStale(force: Boolean = false, nowMs: Long = System.currentTimeMillis()) {
        val prefs = metaPrefs ?: return
        val file = cacheFile ?: return
        val lastPricingFetch = prefs.getLong(KEY_LAST_FETCH_MS, 0L)
        val lastFxFetch = prefs.getLong(KEY_FX_LAST_FETCH_MS, 0L)
        val pricingStale = force || _snapshot.value.isEmpty || (nowMs - lastPricingFetch >= REFRESH_INTERVAL_MS)
        val fxStale = force || lastFxFetch == 0L || (nowMs - lastFxFetch >= REFRESH_INTERVAL_MS)
        if (!pricingStale && !fxStale) return
        if (!refreshing.compareAndSet(false, true)) return

        ioScope.launch {
            try {
                if (pricingStale) {
                    refreshPricingCatalog(file, prefs, force, lastPricingFetch, nowMs)
                }
                if (fxStale) {
                    refreshUsdToCnyRate(prefs, nowMs)
                }
            } catch (_: Throwable) {
                // Fail silently on offline/transient network failures; keep cached snapshot.
            } finally {
                refreshing.set(false)
            }
        }
    }

    private fun refreshPricingCatalog(
        file: AtomicFile,
        prefs: SharedPreferences,
        force: Boolean,
        lastFetch: Long,
        nowMs: Long,
    ) {
        // Ensure disk cache is loaded before deciding whether 304 is valid
        if (_snapshot.value.isEmpty) {
            readCachedSnapshot(file, prefs)?.takeIf { !it.isEmpty }?.let {
                _snapshot.value = it
                if (!force && nowMs - lastFetch < REFRESH_INTERVAL_MS) return
            }
        }

        val savedEtag = if (prefs.getString(KEY_SOURCE, null) == SOURCE_MODELS_DEV) {
            prefs.getString(KEY_ETAG, null)
        } else {
            null
        }

        // 1. Primary: models.dev/api.json (with ETag conditional request)
        val primary = runCatching { fetchUrl(URL_MODELS_DEV, ifNoneMatch = savedEtag) }.getOrNull()
        if (primary != null) {
            when {
                primary.notModified && !_snapshot.value.isEmpty -> {
                    prefs.edit().putLong(KEY_LAST_FETCH_MS, nowMs).apply()
                    return
                }
                primary.body != null -> {
                    val parsed = parseModelsDevJson(primary.body, updatedAtMs = nowMs)
                    if (!parsed.isEmpty) {
                        _snapshot.value = parsed
                        writeCachedSnapshot(file, prefs, parsed, primary.etag)
                        return
                    }
                }
            }
        }

        // 2. Fallback: LiteLLM model_prices_and_context_window.json
        val fallback = runCatching { fetchUrl(URL_LITELLM, ifNoneMatch = null) }.getOrNull()
        if (fallback?.body != null) {
            val parsed = parseLiteLLMJson(fallback.body, updatedAtMs = nowMs)
            if (!parsed.isEmpty) {
                _snapshot.value = parsed
                writeCachedSnapshot(file, prefs, parsed, fallback.etag)
            }
        }
    }

    private fun refreshUsdToCnyRate(prefs: SharedPreferences, nowMs: Long) {
        // 1. Primary: Frankfurter (ECB daily reference rates, zero API key)
        val primary = runCatching { fetchUrl(URL_FX_FRANKFURTER, ifNoneMatch = null) }.getOrNull()
        val primaryParsed = primary?.body?.let { parseFrankfurterUsdToCny(it) }
        if (primaryParsed != null) {
            val next = FxRateSnapshot(
                usdToCny = primaryParsed.first,
                updatedAtMs = nowMs,
                rateDate = primaryParsed.second,
                source = SOURCE_FRANKFURTER,
            )
            _fxRate.value = next
            writeCachedFxRate(prefs, next)
            return
        }

        // 2. Fallback: open.er-api.com (daily updated, zero API key)
        val fallback = runCatching { fetchUrl(URL_FX_OPEN_ER_API, ifNoneMatch = null) }.getOrNull()
        val fallbackParsed = fallback?.body?.let { parseOpenErApiUsdToCny(it) }
        if (fallbackParsed != null) {
            val next = FxRateSnapshot(
                usdToCny = fallbackParsed.first,
                updatedAtMs = nowMs,
                rateDate = fallbackParsed.second,
                source = SOURCE_OPEN_ER_API,
            )
            _fxRate.value = next
            writeCachedFxRate(prefs, next)
        }
    }

    /** Parses Frankfurter response `{"base":"USD","date":"YYYY-MM-DD","rates":{"CNY":7.24}}`. */
    fun parseFrankfurterUsdToCny(rawJson: String): Pair<Double, String>? {
        val root = runCatching { jsonParser.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return null
        val rates = root["rates"] as? JsonObject ?: return null
        val cny = rates.optNonNegativeDouble("CNY")?.takeIf { it in 1.0..20.0 } ?: return null
        val date = (root["date"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        return cny to date
    }

    /** Parses open.er-api.com response `{"result":"success","rates":{"CNY":7.24,...}}`. */
    fun parseOpenErApiUsdToCny(rawJson: String): Pair<Double, String>? {
        val root = runCatching { jsonParser.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return null
        val result = (root["result"] as? JsonPrimitive)?.contentOrNull
        if (result != null && !result.equals("success", ignoreCase = true)) return null
        val rates = root["rates"] as? JsonObject ?: return null
        val cny = rates.optNonNegativeDouble("CNY")?.takeIf { it in 1.0..20.0 } ?: return null
        val date = (root["time_last_update_utc"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        return cny to date
    }

    private fun readCachedFxRate(prefs: SharedPreferences): FxRateSnapshot? {
        val rawRate = prefs.getString(KEY_FX_USD_TO_CNY, null)?.toDoubleOrNull()
            ?.takeIf { it.isFinite() && it in 1.0..20.0 }
            ?: return null
        return FxRateSnapshot(
            usdToCny = rawRate,
            updatedAtMs = prefs.getLong(KEY_FX_LAST_FETCH_MS, 0L),
            rateDate = prefs.getString(KEY_FX_DATE, null).orEmpty(),
            source = prefs.getString(KEY_FX_SOURCE, null).orEmpty(),
        )
    }

    private fun writeCachedFxRate(prefs: SharedPreferences, fx: FxRateSnapshot) {
        prefs.edit()
            .putString(KEY_FX_USD_TO_CNY, fx.usdToCny.toString())
            .putLong(KEY_FX_LAST_FETCH_MS, fx.updatedAtMs)
            .putString(KEY_FX_DATE, fx.rateDate)
            .putString(KEY_FX_SOURCE, fx.source)
            .apply()
    }

    /** Parses `https://models.dev/api.json` (USD per 1M tokens) into a [ModelPricingSnapshot]. */
    fun parseModelsDevJson(rawJson: String, updatedAtMs: Long = 0L): ModelPricingSnapshot {
        val root = runCatching { jsonParser.parseToJsonElement(rawJson).jsonObject }.getOrNull()
            ?: return ModelPricingSnapshot()
        val scoped = LinkedHashMap<String, ModelTokenRates>(1024)
        val bare = LinkedHashMap<String, ModelTokenRates>(1024)
        val barePriority = HashMap<String, Int>(1024)

        for ((rawProviderId, providerElem) in root) {
            val providerObj = providerElem as? JsonObject ?: continue
            val modelsObj = providerObj["models"] as? JsonObject ?: continue
            val provider = ModelPricingSnapshot.canonicalProvider(rawProviderId)
                ?: rawProviderId.trim().lowercase(Locale.ROOT)
            val priority = if (provider in CANONICAL_PROVIDERS) 2 else 1

            for ((rawModelKey, modelElem) in modelsObj) {
                val modelObj = modelElem as? JsonObject ?: continue
                val costObj = modelObj["cost"] as? JsonObject ?: continue
                val rates = extractModelsDevRates(costObj) ?: continue

                val (_, bodyFromKey) = ModelPricingSnapshot.splitProviderPrefix(rawModelKey)
                val normKey = ModelPricingSnapshot.normalizeModelToken(bodyFromKey)
                if (normKey.isEmpty()) continue

                scoped.putIfAbsent("$provider/$normKey", rates)
                if (priority >= (barePriority[normKey] ?: 0)) {
                    bare[normKey] = rates
                    barePriority[normKey] = priority
                }

                // Also index explicit `id` field when it differs from map key
                val idField = (modelObj["id"] as? JsonPrimitive)?.contentOrNull
                if (!idField.isNullOrBlank()) {
                    val (_, bodyFromId) = ModelPricingSnapshot.splitProviderPrefix(idField)
                    val normId = ModelPricingSnapshot.normalizeModelToken(bodyFromId)
                    if (normId.isNotEmpty() && normId != normKey) {
                        scoped.putIfAbsent("$provider/$normId", rates)
                        if (priority >= (barePriority[normId] ?: 0)) {
                            bare[normId] = rates
                            barePriority[normId] = priority
                        }
                    }
                }
            }
        }

        return ModelPricingSnapshot(
            scopedRates = scoped,
            bareRates = bare,
            updatedAtMs = updatedAtMs,
            source = SOURCE_MODELS_DEV,
        )
    }

    /** Parses LiteLLM `model_prices_and_context_window.json` (USD per token) into a [ModelPricingSnapshot]. */
    fun parseLiteLLMJson(rawJson: String, updatedAtMs: Long = 0L): ModelPricingSnapshot {
        val root = runCatching { jsonParser.parseToJsonElement(rawJson).jsonObject }.getOrNull()
            ?: return ModelPricingSnapshot()
        val scoped = LinkedHashMap<String, ModelTokenRates>(1024)
        val bare = LinkedHashMap<String, ModelTokenRates>(1024)
        val barePriority = HashMap<String, Int>(1024)

        for ((rawKey, entryElem) in root) {
            if (rawKey == "sample_spec") continue
            val entryObj = entryElem as? JsonObject ?: continue
            val mode = (entryObj["mode"] as? JsonPrimitive)?.contentOrNull?.lowercase(Locale.ROOT)
            if (mode != null && mode != "chat" && mode != "responses" && mode != "completion") {
                continue
            }
            val rates = extractLiteLLMRates(entryObj) ?: continue

            val (prefixProvider, body) = ModelPricingSnapshot.splitProviderPrefix(rawKey)
            val litellmProvider = ModelPricingSnapshot.canonicalProvider(
                (entryObj["litellm_provider"] as? JsonPrimitive)?.contentOrNull,
            )
            val provider = prefixProvider ?: litellmProvider
            val norm = ModelPricingSnapshot.normalizeModelToken(body)
            if (norm.isEmpty()) continue

            val priority = when {
                prefixProvider == null -> 3
                provider != null && provider in CANONICAL_PROVIDERS -> 2
                else -> 1
            }

            if (provider != null) {
                scoped.putIfAbsent("$provider/$norm", rates)
            }
            if (priority >= (barePriority[norm] ?: 0)) {
                bare[norm] = rates
                barePriority[norm] = priority
            }
        }

        return ModelPricingSnapshot(
            scopedRates = scoped,
            bareRates = bare,
            updatedAtMs = updatedAtMs,
            source = SOURCE_LITELLM,
        )
    }

    private fun extractModelsDevRates(costObj: JsonObject): ModelTokenRates? {
        val input = costObj.optNonNegativeDouble("input")
        val output = costObj.optNonNegativeDouble("output")
        if (input == null && output == null) return null
        val safeIn = input ?: 0.0
        val safeOut = output ?: 0.0
        // Skip free/placeholder entries where both input and output are 0 so paid tiers aren't shadowed.
        if (safeIn <= 0.0 && safeOut <= 0.0) return null
        return ModelTokenRates(
            inputPerMillion = safeIn,
            outputPerMillion = safeOut,
            cacheReadPerMillion = costObj.optNonNegativeDouble("cache_read"),
            cacheWritePerMillion = costObj.optNonNegativeDouble("cache_write"),
            reasoningPerMillion = costObj.optNonNegativeDouble("reasoning"),
        )
    }

    private fun extractLiteLLMRates(entryObj: JsonObject): ModelTokenRates? {
        val inputTok = entryObj.optNonNegativeDouble("input_cost_per_token")
        val outputTok = entryObj.optNonNegativeDouble("output_cost_per_token")
        if (inputTok == null && outputTok == null) return null
        val safeIn = (inputTok ?: 0.0) * 1_000_000.0
        val safeOut = (outputTok ?: 0.0) * 1_000_000.0
        if (safeIn <= 0.0 && safeOut <= 0.0) return null
        return ModelTokenRates(
            inputPerMillion = safeIn,
            outputPerMillion = safeOut,
            cacheReadPerMillion = entryObj.optNonNegativeDouble("cache_read_input_token_cost")?.times(1_000_000.0),
            cacheWritePerMillion = entryObj.optNonNegativeDouble("cache_creation_input_token_cost")?.times(1_000_000.0),
            reasoningPerMillion = entryObj.optNonNegativeDouble("output_cost_per_reasoning_token")?.times(1_000_000.0),
        )
    }

    private fun JsonObject.optNonNegativeDouble(key: String): Double? {
        val d = (this[key] as? JsonPrimitive)?.doubleOrNull ?: return null
        return d.takeIf { it.isFinite() && it >= 0.0 }
    }

    /** Serializes a slim local cache containing only numeric rates (drops descriptions/modalities). */
    internal fun serializeSlimCache(snapshot: ModelPricingSnapshot): String {
        val root = buildJsonObject {
            put("v", 1)
            put("u", snapshot.updatedAtMs)
            put("src", snapshot.source)
            put("s", buildRatesObject(snapshot.scopedRates))
            put("b", buildRatesObject(snapshot.bareRates))
        }
        return root.toString()
    }

    internal fun deserializeSlimCache(raw: String): ModelPricingSnapshot? {
        return runCatching {
            val root = jsonParser.parseToJsonElement(raw).jsonObject
            val updatedAtMs = (root["u"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L
            val source = (root["src"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val scoped = parseRatesObject(root["s"] as? JsonObject)
            val bare = parseRatesObject(root["b"] as? JsonObject)
            ModelPricingSnapshot(
                scopedRates = scoped,
                bareRates = bare,
                updatedAtMs = updatedAtMs,
                source = source,
            )
        }.getOrNull()
    }

    private fun buildRatesObject(map: Map<String, ModelTokenRates>): JsonObject = buildJsonObject {
        for ((key, r) in map) {
            put(
                key,
                buildJsonObject {
                    put("i", r.inputPerMillion)
                    put("o", r.outputPerMillion)
                    r.cacheReadPerMillion?.let { put("cr", it) }
                    r.cacheWritePerMillion?.let { put("cw", it) }
                    r.reasoningPerMillion?.let { put("r", it) }
                },
            )
        }
    }

    private fun parseRatesObject(obj: JsonObject?): Map<String, ModelTokenRates> {
        if (obj == null) return emptyMap()
        val out = LinkedHashMap<String, ModelTokenRates>(obj.size)
        for ((key, elem) in obj) {
            val r = elem as? JsonObject ?: continue
            val input = r.optNonNegativeDouble("i") ?: continue
            val output = r.optNonNegativeDouble("o") ?: continue
            out[key] = ModelTokenRates(
                inputPerMillion = input,
                outputPerMillion = output,
                cacheReadPerMillion = r.optNonNegativeDouble("cr"),
                cacheWritePerMillion = r.optNonNegativeDouble("cw"),
                reasoningPerMillion = r.optNonNegativeDouble("r"),
            )
        }
        return out
    }

    private fun readCachedSnapshot(file: AtomicFile, prefs: SharedPreferences): ModelPricingSnapshot? {
        if (!file.baseFile.exists()) return null
        return runCatching {
            val raw = file.readFully().toString(Charsets.UTF_8)
            val parsed = deserializeSlimCache(raw) ?: return null
            if (parsed.updatedAtMs == 0L) {
                parsed.copy(
                    updatedAtMs = prefs.getLong(KEY_LAST_FETCH_MS, 0L),
                    source = prefs.getString(KEY_SOURCE, null).orEmpty(),
                )
            } else {
                parsed
            }
        }.getOrNull()
    }

    private fun writeCachedSnapshot(
        file: AtomicFile,
        prefs: SharedPreferences,
        snapshot: ModelPricingSnapshot,
        etag: String?,
    ) {
        runCatching {
            val bytes = serializeSlimCache(snapshot).toByteArray(Charsets.UTF_8)
            val out = file.startWrite()
            try {
                out.write(bytes)
                out.flush()
                file.finishWrite(out)
            } catch (t: Throwable) {
                file.failWrite(out)
                throw t
            }
            prefs.edit()
                .putLong(KEY_LAST_FETCH_MS, snapshot.updatedAtMs)
                .putString(KEY_SOURCE, snapshot.source)
                .apply {
                    if (!etag.isNullOrBlank()) putString(KEY_ETAG, etag) else remove(KEY_ETAG)
                }
                .apply()
        }
    }

    private data class FetchResult(
        val body: String? = null,
        val etag: String? = null,
        val notModified: Boolean = false,
    )

    private fun fetchUrl(urlString: String, ifNoneMatch: String?): FetchResult {
        val conn = (URL(urlString).openConnection() as? HttpURLConnection) ?: return FetchResult()
        return try {
            conn.requestMethod = "GET"
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("Accept-Encoding", "gzip")
            conn.setRequestProperty("User-Agent", "Agclio-Android/1.0")
            if (!ifNoneMatch.isNullOrBlank()) {
                conn.setRequestProperty("If-None-Match", ifNoneMatch)
            }
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_NOT_MODIFIED) {
                return FetchResult(notModified = true, etag = ifNoneMatch)
            }
            if (code !in 200..299) {
                return FetchResult()
            }
            val etag = conn.getHeaderField("ETag")
            val isGzip = conn.contentEncoding?.equals("gzip", ignoreCase = true) == true
            val stream: InputStream = if (isGzip) GZIPInputStream(conn.inputStream) else conn.inputStream
            val body = stream.use { readBoundedUtf8(it, MAX_RESPONSE_BYTES) }
            FetchResult(body = body, etag = etag)
        } finally {
            conn.disconnect()
        }
    }

    private fun readBoundedUtf8(input: InputStream, maxBytes: Int): String? {
        val out = ByteArrayOutputStream(64 * 1024)
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) return null
            out.write(buf, 0, n)
        }
        return out.toString(Charsets.UTF_8.name())
    }
}
