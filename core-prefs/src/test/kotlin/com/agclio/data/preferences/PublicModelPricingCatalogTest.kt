package com.agclio.data.preferences

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PublicModelPricingCatalogTest {

    @Test
    fun parseBridgeFxJsonExtractsUsdToCnyRate() {
        val bridgeJson = """
            {
              "success": true,
              "fx": {
                "usdToCny": 7.21,
                "updatedAtMs": 1744000000000,
                "rateDate": "2026-04-06",
                "source": "frankfurter"
              }
            }
        """.trimIndent()

        val fx = PublicModelPricingCatalog.parseBridgeFxJson(bridgeJson)
        assertNotNull(fx)
        assertEquals(7.21, fx!!.usdToCny, 1e-6)
        assertEquals("2026-04-06", fx.rateDate)
        assertEquals("frankfurter", fx.source)
    }

    @Test
    fun nativePricingPublicationIsObservableWithoutAnExchangeRate() {
        val json = """{"success":true,"pricing":{"updatedAtMs":1744000000123,
            "scopedRates":{"openai/test":{"inputPerMillion":1.0,"outputPerMillion":2.0}}},"fx":{}}"""
        assertTrue(PublicModelPricingCatalog.applyBridgePricingJson(json))
        assertEquals(1744000000123L, PublicModelPricingCatalog.pricingUpdatedAtMs.value)
        // Same publication must not advance the StateFlow (no refresh loop).
        assertTrue(PublicModelPricingCatalog.applyBridgePricingJson(json))
        assertEquals(1744000000123L, PublicModelPricingCatalog.pricingUpdatedAtMs.value)
    }

    @Test
    fun formatCostRequiresPositiveFxRateForCnyAndNeverFabricatesDefault() {
        assertEquals("$10.00", TokenUsageStatsStore.formatCost(10.0, CostDisplayCurrency.USD, 0.0))
        assertNull(TokenUsageStatsStore.formatCost(10.0, CostDisplayCurrency.CNY, 0.0))
        assertEquals("¥72.50", TokenUsageStatsStore.formatCost(10.0, CostDisplayCurrency.CNY, 7.25))
        assertEquals("¥0.0073", TokenUsageStatsStore.formatCost(0.001, CostDisplayCurrency.CNY, 7.25))
        assertNull(TokenUsageStatsStore.formatCost(0.0, CostDisplayCurrency.CNY, 7.25))
        assertNull(TokenUsageStatsStore.formatCostUsd(0.0))
        assertEquals("<$0.0001", TokenUsageStatsStore.formatCostUsd(0.00004))
        assertEquals("$0.0012", TokenUsageStatsStore.formatCostUsd(0.0012))
        assertEquals("$12.38", TokenUsageStatsStore.formatCostUsd(12.375))
    }
}
