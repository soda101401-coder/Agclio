package com.agclio.data.preferences

import android.content.Context
import android.content.SharedPreferences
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
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android host consumer for the Rust `/api/v2/pricing` SSOT catalog and FX rates.
 *
 * Online sync (`models.dev` / LiteLLM / FX), ETag 304, and disk caching live in Rust
 * (`services/pricing_catalog.rs`); Android retains only in-memory state and the host
 * [displayCurrency] preference.
 */
object PublicModelPricingCatalog {

    private const val PREFS_NAME = "public_model_pricing_meta"
    private const val KEY_DISPLAY_CURRENCY = "display_currency"
    private const val REFRESH_INTERVAL_MS = 24L * 60L * 60L * 1000L

    private val jsonParser = Json { ignoreUnknownKeys = true; isLenient = true }
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val initialized = AtomicBoolean(false)
    private val refreshing = AtomicBoolean(false)

    @Volatile
    private var metaPrefs: SharedPreferences? = null

    @Volatile
    private var bridgePricingFetcher: (suspend (force: Boolean) -> String?)? = null

    private val _snapshot = MutableStateFlow(ModelPricingSnapshot())
    val snapshot: StateFlow<ModelPricingSnapshot> = _snapshot.asStateFlow()

    private val _fxRate = MutableStateFlow(FxRateSnapshot())
    val fxRate: StateFlow<FxRateSnapshot> = _fxRate.asStateFlow()

    private val _displayCurrency = MutableStateFlow(CostDisplayCurrency.USD)
    val displayCurrency: StateFlow<CostDisplayCurrency> = _displayCurrency.asStateFlow()

    /** Registers the Rust `/api/v2/pricing` fetcher. */
    fun setBridgePricingFetcher(fetcher: (suspend (force: Boolean) -> String?)?) {
        bridgePricingFetcher = fetcher
    }

    /** Persists the user's preferred Token Stats display currency (`USD` or `CNY`). */
    fun setDisplayCurrency(currency: CostDisplayCurrency) {
        if (_displayCurrency.value == currency) return
        _displayCurrency.value = currency
        metaPrefs?.edit()?.putString(KEY_DISPLAY_CURRENCY, currency.code)?.apply()
    }

    /** Idempotent initialization; loads persisted host [displayCurrency]. */
    fun init(context: Context) {
        if (!initialized.compareAndSet(false, true)) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        metaPrefs = prefs
        _displayCurrency.value = CostDisplayCurrency.fromCode(prefs.getString(KEY_DISPLAY_CURRENCY, null))
    }

    /** Pulls the latest pricing and FX snapshot from the Rust `/api/v2/pricing` SSOT. */
    fun refreshIfStale(force: Boolean = false, nowMs: Long = System.currentTimeMillis()) {
        val fetcher = bridgePricingFetcher ?: return
        val pricingStale = force || _snapshot.value.isEmpty || (nowMs - _snapshot.value.updatedAtMs >= REFRESH_INTERVAL_MS)
        val fxStale = force || _fxRate.value.updatedAtMs == 0L || (nowMs - _fxRate.value.updatedAtMs >= REFRESH_INTERVAL_MS)
        if (!pricingStale && !fxStale) return
        if (!refreshing.compareAndSet(false, true)) return

        ioScope.launch {
            try {
                val raw = runCatching { fetcher(force) }.getOrNull()
                if (!raw.isNullOrBlank()) {
                    applyBridgePricingJson(raw, nowMs)
                }
            } finally {
                refreshing.set(false)
            }
        }
    }

    /**
     * Parses a Rust `GET /api/v2/pricing` JSON envelope (`{"success":true,"pricing":{...},"fx":{...}}`)
     * into `(ModelPricingSnapshot?, FxRateSnapshot?)`.
     */
    fun parseBridgePricingJson(rawJson: String): Pair<ModelPricingSnapshot?, FxRateSnapshot?> {
        val root = runCatching { jsonParser.parseToJsonElement(rawJson).jsonObject }.getOrNull()
            ?: return null to null
        val pricingSnap = (root["pricing"] as? JsonObject)?.let { p ->
            val scoped = decodeBridgeRateMap(p["scopedRates"] as? JsonObject)
            val bare = decodeBridgeRateMap(p["bareRates"] as? JsonObject)
            if (scoped.isEmpty() && bare.isEmpty()) {
                null
            } else {
                ModelPricingSnapshot(
                    scopedRates = scoped,
                    bareRates = bare,
                    updatedAtMs = (p["updatedAtMs"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L,
                    source = (p["source"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                )
            }
        }
        val fxSnap = (root["fx"] as? JsonObject)?.let { fx ->
            val rate = fx.optNonNegativeDouble("usdToCny")?.takeIf { it in 1.0..20.0 } ?: return@let null
            FxRateSnapshot(
                usdToCny = rate,
                updatedAtMs = (fx["updatedAtMs"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L,
                rateDate = (fx["rateDate"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                source = (fx["source"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
            )
        }
        return pricingSnap to fxSnap
    }

    /** Applies a Rust `GET /api/v2/pricing` response to in-memory state. */
    fun applyBridgePricingJson(rawJson: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val (pricingSnap, fxSnap) = parseBridgePricingJson(rawJson)
        var applied = false
        if (pricingSnap != null && !pricingSnap.isEmpty) {
            _snapshot.value = if (pricingSnap.updatedAtMs > 0L) pricingSnap else pricingSnap.copy(updatedAtMs = nowMs)
            applied = true
        }
        if (fxSnap != null) {
            _fxRate.value = if (fxSnap.updatedAtMs > 0L) fxSnap else fxSnap.copy(updatedAtMs = nowMs)
            applied = true
        }
        return applied
    }

    private fun decodeBridgeRateMap(obj: JsonObject?): Map<String, ModelTokenRates> {
        if (obj == null || obj.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, ModelTokenRates>(obj.size)
        for ((key, elem) in obj) {
            val r = elem as? JsonObject ?: continue
            val input = r.optNonNegativeDouble("inputPerMillion") ?: continue
            val output = r.optNonNegativeDouble("outputPerMillion") ?: continue
            if (input == 0.0 && output == 0.0) continue
            out[key] = ModelTokenRates(
                inputPerMillion = input,
                outputPerMillion = output,
                cacheReadPerMillion = r.optNonNegativeDouble("cacheReadPerMillion"),
                cacheWritePerMillion = r.optNonNegativeDouble("cacheWritePerMillion"),
                reasoningPerMillion = r.optNonNegativeDouble("reasoningPerMillion"),
            )
        }
        return out
    }

    private fun JsonObject.optNonNegativeDouble(key: String): Double? {
        val v = (this[key] as? JsonPrimitive)?.doubleOrNull ?: return null
        return if (v.isFinite() && v >= 0.0) v else null
    }
}
