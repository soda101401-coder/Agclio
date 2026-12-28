package com.agclio.data.preferences

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate

class PublicModelPricingCatalogTest {

    @Test
    fun parsesModelsDevPreferringCanonicalProvidersAndSkippingZeroCostEntries() {
        val sampleJson = """
            {
              "openrouter": {
                "models": {
                  "anthropic/claude-sonnet-4-5": {
                    "id": "anthropic/claude-sonnet-4-5",
                    "cost": { "input": 3.5, "output": 16.0, "cache_read": 0.4, "cache_write": 4.0 }
                  },
                  "google/gemini-2.5-flash:free": {
                    "id": "google/gemini-2.5-flash:free",
                    "cost": { "input": 0.0, "output": 0.0 }
                  }
                }
              },
              "anthropic": {
                "models": {
                  "claude-sonnet-4-5": {
                    "id": "claude-sonnet-4-5",
                    "cost": { "input": 3.0, "output": 15.0, "cache_read": 0.3, "cache_write": 3.75 }
                  },
                  "claude-opus-4-6-20260205": {
                    "id": "claude-opus-4-6-20260205",
                    "cost": { "input": 5.0, "output": 25.0, "cache_read": 0.5, "cache_write": 6.25 }
                  }
                }
              },
              "google": {
                "models": {
                  "gemini-2.5-pro": {
                    "id": "gemini-2.5-pro",
                    "cost": { "input": 1.25, "output": 10.0, "cache_read": 0.3125 }
                  }
                }
              }
            }
        """.trimIndent()

        val snapshot = PublicModelPricingCatalog.parseModelsDevJson(sampleJson, updatedAtMs = 1_700_000_000_000L)
        assertEquals("models.dev", snapshot.source)

        // Canonical anthropic rates must win over openrouter reseller rates
        val sonnet = snapshot.resolve("claude", "claude-sonnet-4-5")
        assertNotNull(sonnet)
        assertEquals(3.0, sonnet!!.inputPerMillion, 1e-6)
        assertEquals(15.0, sonnet.outputPerMillion, 1e-6)
        assertEquals(0.3, sonnet.cacheReadPerMillion!!, 1e-6)
        assertEquals(3.75, sonnet.cacheWritePerMillion!!, 1e-6)

        // Free zero-cost aggregator entry must be skipped
        assertNull(snapshot.resolve("agy", "gemini-2.5-flash:free"))

        // Slim cache round-trip preserves exact rates
        val serialized = PublicModelPricingCatalog.serializeSlimCache(snapshot)
        val restored = PublicModelPricingCatalog.deserializeSlimCache(serialized)
        assertNotNull(restored)
        assertEquals(snapshot.scopedRates, restored!!.scopedRates)
        assertEquals(snapshot.bareRates, restored.bareRates)
        assertEquals(snapshot.updatedAtMs, restored.updatedAtMs)
        assertEquals(snapshot.source, restored.source)
    }

    @Test
    fun parsesLiteLLMPerTokenRatesAndSkipsNonChatModes() {
        val sampleJson = """
            {
              "sample_spec": {
                "input_cost_per_token": 0.00001,
                "output_cost_per_token": 0.00002
              },
              "text-embedding-3-large": {
                "mode": "embedding",
                "input_cost_per_token": 0.00000013,
                "output_cost_per_token": 0.0
              },
              "deepseek/deepseek-reasoner": {
                "mode": "chat",
                "litellm_provider": "deepseek",
                "input_cost_per_token": 0.00000055,
                "output_cost_per_token": 0.00000219,
                "cache_read_input_token_cost": 0.00000014,
                "output_cost_per_reasoning_token": 0.00000219
              }
            }
        """.trimIndent()

        val snapshot = PublicModelPricingCatalog.parseLiteLLMJson(sampleJson, updatedAtMs = 42L)
        assertEquals("litellm", snapshot.source)
        assertNull(snapshot.resolve("openai", "text-embedding-3-large"))

        val ds = snapshot.resolve("dsh", "deepseek-reasoner")
        assertNotNull(ds)
        assertEquals(0.55, ds!!.inputPerMillion, 1e-6)
        assertEquals(2.19, ds.outputPerMillion, 1e-6)
        assertEquals(0.14, ds.cacheReadPerMillion!!, 1e-6)
        assertEquals(2.19, ds.reasoningPerMillion!!, 1e-6)
    }

    @Test
    fun normalizesDisplayNamesEffortTagsDateSuffixesWithoutFalseMiniMatch() {
        val snapshot = ModelPricingSnapshot(
            scopedRates = mapOf(
                "google/gemini-2.5-pro" to ModelTokenRates(1.25, 10.0, cacheReadPerMillion = 0.3125),
                "anthropic/claude-opus-4-6-20260205" to ModelTokenRates(5.0, 25.0, cacheReadPerMillion = 0.5, cacheWritePerMillion = 6.25),
                "openai/gpt-4o-mini" to ModelTokenRates(0.15, 0.60, cacheReadPerMillion = 0.075),
            ),
            bareRates = mapOf(
                "gemini-2.5-pro" to ModelTokenRates(1.25, 10.0, cacheReadPerMillion = 0.3125),
                "claude-opus-4-6-20260205" to ModelTokenRates(5.0, 25.0, cacheReadPerMillion = 0.5, cacheWritePerMillion = 6.25),
                "gpt-4o-mini" to ModelTokenRates(0.15, 0.60, cacheReadPerMillion = 0.075),
            ),
        )

        // Display name with spaces & effort parentheses
        assertNotNull(snapshot.resolve("agy", "Gemini 2.5 Pro (Medium)"))
        // models/ prefix + preview date suffix
        assertNotNull(snapshot.resolve("agy", "models/gemini-2.5-pro-preview-06-05"))
        // Dot-vs-dash version variant + dated catalog entry
        assertNotNull(snapshot.resolve("claude", "Claude Opus 4.6 (Thinking)"))
        // Must NOT match gpt-4o to gpt-4o-mini
        assertNull(snapshot.resolve("codex", "gpt-4o"))
        // Unknown models must return null, never $0.00
        assertNull(snapshot.resolve("agy", "Unknown Model"))
        assertNull(snapshot.resolve("agy", "unknown"))
        assertNull(snapshot.resolve("agy", ""))
    }

    @Test
    fun estimatesFiveDimensionEquivalentApiCostAndPreservesNativeCostInAggregate() {
        val sonnetRates = ModelTokenRates(
            inputPerMillion = 3.0,
            outputPerMillion = 15.0,
            cacheReadPerMillion = 0.30,
            cacheWritePerMillion = 3.75,
            reasoningPerMillion = null, // falls back to output rate (15.0)
        )
        val snapshot = ModelPricingSnapshot(
            scopedRates = mapOf("anthropic/claude-sonnet-4-5" to sonnetRates),
            bareRates = mapOf("claude-sonnet-4-5" to sonnetRates),
        )

        val subscriptionBucket = TokenUsageBucket(
            dayKey = "2026-12-17",
            hour = 14,
            engineId = "claude",
            modelId = "claude-sonnet-4-5-20250929",
            inputTokens = 1_000_000L, // $3.00
            cacheReadTokens = 10_000_000L, // $3.00
            cacheWriteTokens = 500_000L, // $1.875
            outputTokens = 200_000L, // $3.00
            reasoningTokens = 100_000L, // $1.50 (falls back to output rate)
            requestCount = 12,
            costUsd = 0.0, // Subscription account reports 0
        )
        val nativePaidBucket = TokenUsageBucket(
            dayKey = "2026-12-17",
            hour = 15,
            engineId = "dsh",
            modelId = "deepseek-chat",
            inputTokens = 500_000L,
            outputTokens = 100_000L,
            requestCount = 5,
            costUsd = 0.42, // Native cost reported by provider
        )
        val unpricedBucket = TokenUsageBucket(
            dayKey = "2026-12-17",
            hour = 16,
            engineId = "agy",
            modelId = "Unknown Model",
            inputTokens = 100_000L,
            requestCount = 1,
            costUsd = 0.0,
        )

        val expectedSubCost = 3.0 + 3.0 + 1.875 + 3.0 + 1.5
        assertEquals(expectedSubCost, snapshot.estimateBucketCostUsd(subscriptionBucket)!!, 1e-6)
        assertNull(snapshot.estimateBucketCostUsd(unpricedBucket))

        val slice = TokenUsageStatsStore.aggregatePeriod(
            buckets = listOf(subscriptionBucket, nativePaidBucket, unpricedBucket),
            period = TokenStatsPeriod.DAY,
            offset = 0,
            today = LocalDate.of(2026, 12, 17),
            pricing = snapshot,
        )

        assertEquals(expectedSubCost + 0.42, slice.totals.costUsd, 1e-6)
        assertEquals(expectedSubCost, slice.slots[14].costUsd, 1e-6)
        assertEquals(0.42, slice.slots[15].costUsd, 1e-6)
        assertEquals(0.0, slice.slots[16].costUsd, 1e-6)

        val sonnetRow = slice.modelRows.first { it.modelId == "claude-sonnet-4-5-20250929" }
        assertEquals(expectedSubCost, sonnetRow.costUsd, 1e-6)
        val dsRow = slice.modelRows.first { it.modelId == "deepseek-chat" }
        assertEquals(0.42, dsRow.costUsd, 1e-6)
        val unknownRow = slice.modelRows.first { it.modelId == "Unknown Model" }
        assertEquals(0.0, unknownRow.costUsd, 1e-6)

        // Cost formatting checks
        assertNull(TokenUsageStatsStore.formatCostUsd(0.0))
        assertEquals("<$0.0001", TokenUsageStatsStore.formatCostUsd(0.00004))
        assertEquals("$0.0012", TokenUsageStatsStore.formatCostUsd(0.0012))
        assertEquals("$12.38", TokenUsageStatsStore.formatCostUsd(12.375))
    }

    @Test
    fun parsesDailyUsdToCnyRatesAndFormatsBothCurrencies() {
        val frankfurter = """{"amount":1.0,"base":"USD","date":"2026-12-18","rates":{"CNY":7.245}}"""
        val parsedPrimary = PublicModelPricingCatalog.parseFrankfurterUsdToCny(frankfurter)
        assertNotNull(parsedPrimary)
        assertEquals(7.245, parsedPrimary!!.first, 1e-6)
        assertEquals("2026-12-18", parsedPrimary.second)

        val openEr = """{"result":"success","time_last_update_utc":"Fri, 18 Dec 2026 00:00:01 +0000","rates":{"CNY":7.26}}"""
        val parsedFallback = PublicModelPricingCatalog.parseOpenErApiUsdToCny(openEr)
        assertNotNull(parsedFallback)
        assertEquals(7.26, parsedFallback!!.first, 1e-6)

        val failedEr = """{"result":"error","rates":{"CNY":7.26}}"""
        assertNull(PublicModelPricingCatalog.parseOpenErApiUsdToCny(failedEr))

        assertEquals("$10.00", TokenUsageStatsStore.formatCost(10.0, CostDisplayCurrency.USD, 7.25))
        assertEquals("¥72.50", TokenUsageStatsStore.formatCost(10.0, CostDisplayCurrency.CNY, 7.25))
        assertEquals("¥0.0073", TokenUsageStatsStore.formatCost(0.001, CostDisplayCurrency.CNY, 7.25))
        assertNull(TokenUsageStatsStore.formatCost(0.0, CostDisplayCurrency.CNY, 7.25))
    }

    @Test
    fun resolvesClaudeVersionFirstDisplayNamesAndNonThinkingSuffix() {
        val rates = ModelTokenRates(inputPerMillion = 15.0, outputPerMillion = 75.0)
        val snap = ModelPricingSnapshot(
            scopedRates = mapOf("anthropic/claude-opus-4-6" to rates, "anthropic/claude-sonnet-4-5" to rates),
            bareRates = mapOf("claude-opus-4-6" to rates, "claude-sonnet-4-5" to rates),
        )
        assertNotNull(snap.resolve("agy", "Claude 4.6 Opus (Thinking)"))
        assertNotNull(snap.resolve("agy", "Claude 4.5 Sonnet (Non-Thinking)"))
        assertNotNull(snap.resolve("agy", "Claude Opus 4.6 (Preview)"))
    }

    @Test
    fun parsesRustBridgePricingEnvelopeWithCacheRatesAndFx() {
        val bridgeJson = """
            {
              "success": true,
              "pricing": {
                "scopedRates": {
                  "anthropic/claude-sonnet-4-5": {
                    "inputPerMillion": 3.0,
                    "outputPerMillion": 15.0,
                    "cacheReadPerMillion": 0.3,
                    "cacheWritePerMillion": 3.75
                  }
                },
                "bareRates": {
                  "claude-sonnet-4-5": {
                    "inputPerMillion": 3.0,
                    "outputPerMillion": 15.0,
                    "cacheReadPerMillion": 0.3,
                    "cacheWritePerMillion": 3.75
                  }
                },
                "updatedAtMs": 1700000000000,
                "source": "models.dev"
              },
              "fx": {
                "usdToCny": 7.24,
                "updatedAtMs": 1700000000000,
                "rateDate": "2026-12-28",
                "source": "frankfurter"
              }
            }
        """.trimIndent()
        val (pricing, fx) = PublicModelPricingCatalog.parseBridgePricingJson(bridgeJson)
        assertNotNull(pricing)
        assertEquals("models.dev", pricing!!.source)
        val rates = pricing.resolve("claude", "claude-sonnet-4-5")
        assertNotNull(rates)
        assertEquals(3.0, rates!!.inputPerMillion, 1e-6)
        assertEquals(0.3, rates.cacheReadPerMillion!!, 1e-6)
        assertEquals(3.75, rates.cacheWritePerMillion!!, 1e-6)
        assertNotNull(fx)
        assertEquals(7.24, fx!!.usdToCny, 1e-6)
        assertEquals("2026-12-28", fx.rateDate)
        assertEquals("frankfurter", fx.source)
    }
}
