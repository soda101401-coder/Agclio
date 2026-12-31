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
 * Android host consumer for the Rust `/api/v2/pricing` SSOT FX rates and host
 * [displayCurrency] preference.
 *
 * Model pricing matching, equivalent USD cost calculation, online sync
 * (`models.dev` / LiteLLM / FX), ETag 304, and disk caching all live in Rust
 * (`services/pricing_catalog.rs` and `services/usage_ledger/`).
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

    private val _fxRate = MutableStateFlow(FxRateSnapshot())
    val fxRate: StateFlow<FxRateSnapshot> = _fxRate.asStateFlow()
    private val _pricingUpdatedAtMs = MutableStateFlow(0L)
    /** A real native catalog publication, independent of exchange-rate availability. */
    val pricingUpdatedAtMs: StateFlow<Long> = _pricingUpdatedAtMs.asStateFlow()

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

    /** Pulls the latest FX snapshot from the Rust `/api/v2/pricing` SSOT. */
    fun refreshIfStale(force: Boolean = false, nowMs: Long = System.currentTimeMillis()) {
        val fetcher = bridgePricingFetcher ?: return
        val fxStale = force || _fxRate.value.updatedAtMs == 0L || (nowMs - _fxRate.value.updatedAtMs >= REFRESH_INTERVAL_MS)
        val pricingStale = _pricingUpdatedAtMs.value == 0L ||
            nowMs - _pricingUpdatedAtMs.value >= REFRESH_INTERVAL_MS
        if (!fxStale && !pricingStale) return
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
     * Parses a Rust `GET /api/v2/pricing` JSON envelope (`{"success":true,"fx":{...}}`)
     * into [FxRateSnapshot].
     */
    fun parseBridgeFxJson(rawJson: String): FxRateSnapshot? {
        val root = runCatching { jsonParser.parseToJsonElement(rawJson).jsonObject }.getOrNull()
            ?: return null
        return parseFx(root)
    }

    private fun parseFx(root: JsonObject): FxRateSnapshot? {
        val fx = root["fx"] as? JsonObject ?: return null
        val rate = fx.optNonNegativeDouble("usdToCny")?.takeIf { it in 1.0..20.0 } ?: return null
        return FxRateSnapshot(
            usdToCny = rate,
            updatedAtMs = (fx["updatedAtMs"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L,
            rateDate = (fx["rateDate"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
            source = (fx["source"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
        )
    }

    /** Applies a Rust `GET /api/v2/pricing` response to in-memory FX state. */
    fun applyBridgePricingJson(rawJson: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val root = runCatching { jsonParser.parseToJsonElement(rawJson).jsonObject }.getOrNull()
            ?: return false
        val pricing = root["pricing"] as? JsonObject
        val pricingAt = (pricing?.get("updatedAtMs") as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
            ?.takeIf { it > 0L }
        if (pricingAt != null) _pricingUpdatedAtMs.value = pricingAt
        val fxSnap = parseFx(root)
        if (fxSnap != null) _fxRate.value = if (fxSnap.updatedAtMs > 0L) fxSnap else fxSnap.copy(updatedAtMs = nowMs)
        return pricingAt != null || fxSnap != null
    }

    private fun JsonObject.optNonNegativeDouble(key: String): Double? {
        val prim = this[key] as? JsonPrimitive ?: return null
        val value = prim.doubleOrNull ?: prim.contentOrNull?.toDoubleOrNull() ?: return null
        return value.takeIf { it.isFinite() && it >= 0.0 }
    }
}
