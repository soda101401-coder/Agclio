package com.agclio.data.preferences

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

/**
 * Daily-synced USD -> CNY reference exchange rate snapshot from Rust `/api/v2/pricing`.
 * `usdToCny <= 0.0` indicates the live rate has not been loaded yet (never fabricates a hardcoded rate).
 */
data class FxRateSnapshot(
    val usdToCny: Double = 0.0,
    val updatedAtMs: Long = 0L,
    val rateDate: String = "",
    val source: String = "",
)
