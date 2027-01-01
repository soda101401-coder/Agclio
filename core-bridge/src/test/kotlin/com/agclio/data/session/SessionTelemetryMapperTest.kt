package com.agclio.data.session

import com.agclio.domain.model.MetricSource
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionTelemetryMapperTest {

    /** A populated transcript that fails the test if the summary inspects it. */
    private fun unreadableTranscript(): List<SessionMessage> = object : AbstractList<SessionMessage>() {
        override val size: Int = 1
        override fun get(index: Int): SessionMessage = error("Canonical summary unexpectedly inspected transcript")
    }

    private fun completeCanonicalUsage() = UsageSummary(
        inputTokens = 4L,
        outputTokens = 5L,
        reasoningTokens = 6L,
        cachedInputTokens = 7L,
        cacheWriteInputTokens = 8L,
        totalTokens = 30L,
        totalDurationMs = 1200L,
        totalRequests = 2,
        costUsd = .03,
        costCurrency = "USD",
        equivalentCostUsd = .03,
        equivalentCostCny = .21,
        modelRecords = listOf(SessionModelUsageRecord(
            modelId = "observed-model", requestCount = 2,
            inputTokens = 4L, outputTokens = 5L, reasoningTokens = 6L,
            cacheReadTokens = 7L, cacheWriteTokens = 8L, costUsd = .03, costCurrency = "USD",
        )),
    )

    private fun usageReceipt(key: SessionKey, pricesComplete: Boolean = true) = CanonicalUsageProjection(
        version = 1, key = key, bridgeEpoch = 7, revision = 3,
        observedAtMs = 120L, pricesComplete = pricesComplete, runtimeId = "rt",
    )

    @Test fun rustReceiptDistinguishesUnknownCountersAndPriceFromLegacyMissingData() {
        val key = SessionKey("default", ProviderId.CLAUDE, "rust-receipt")
        val snap = SessionSnapshot(
            key = key, bridgeEpoch = 7, revision = 8, updatedAtMs = 800L,
            canonicalMeta = SessionCanonicalMeta(runtimeId = "rt", usageProjection = usageReceipt(key)),
            historyWindow = HistoryWindow(20, "visible"), // store projected before transport paging
            messages = unreadableTranscript(),
            nativeExt = buildJsonObject { put("cost", buildJsonObject { put("amount", .9); put("currency", "USD") }) },
            usage = UsageSummary(totalTokens = 23L),
        )
        val sum = snap.toSessionUsageSummary()
        assertEquals(23L, sum.totalTokens)
        assertEquals(null, sum.reportedInputTokens)
        assertEquals(null, sum.reportedOutputTokens)
        assertEquals(0, sum.totalRequests)
        assertEquals(0L, sum.totalDurationMs)
        assertEquals(null, sum.totalCostUsd)
        assertEquals(null, sum.equivalentApiUsd)
        assertEquals(null, sum.equivalentApiCny)
        assertTrue(sum.modelRecords.isEmpty())
        assertEquals(120L, sum.updatedAtMs)
        // costUsd explicitly names a denomination even on a receipt without a currency string.
        val explicitUsd = snap.copy(usage = UsageSummary(totalTokens = 23L, costUsd = .2)).toSessionUsageSummary()
        assertEquals(.2, requireNotNull(explicitUsd.totalCostUsd), 1e-9)
        assertEquals("USD", explicitUsd.costCurrency)
    }

    @Test fun partialPriceProofUsesOnlyThatFallbackAndKeepsRustCountersAndModelIdentity() {
        val key = SessionKey("default", ProviderId.CLAUDE, "price-only")
        val msg = SessionMessage("row", "assistant", "answer", meta = buildJsonObject {
            put("turnUsage", buildJsonObject {
                put("model", "different-model")
                put("inputTokens", 23)
                put("totalTokens", 23)
                put("durationMs", 500L)
                put("requestCount", 2)
                put("costUsd", .05)
                put("costCurrency", "USD")
                put("equivalentCostUsd", .05)
            })
        })
        val snap = SessionSnapshot(
            key = key, bridgeEpoch = 7, revision = 3, messages = listOf(msg),
            canonicalMeta = SessionCanonicalMeta(runtimeId = "rt", usageProjection = usageReceipt(key, pricesComplete = false)),
            nativeExt = buildJsonObject { put("cost", buildJsonObject { put("amount", 20.0) }) },
            usage = UsageSummary(totalTokens = 23),
        )
        val sum = snap.toSessionUsageSummary()
        assertEquals(23L, sum.totalTokens)
        assertEquals(null, sum.reportedInputTokens)
        assertEquals(0, sum.totalRequests)
        assertEquals(0L, sum.totalDurationMs)
        assertEquals(.05, requireNotNull(sum.totalCostUsd), 1e-9)
        assertEquals(.05, requireNotNull(sum.equivalentApiUsd), 1e-9)
        assertTrue(sum.modelRecords.isEmpty())
    }

    @Test fun wrongOwnerEpochRevisionOrVersionCannotSuppressRealLegacyReceipts() {
        val key = SessionKey("default", ProviderId.ACP, "identity")
        val msg = SessionMessage("m", "assistant", "answer", meta = buildJsonObject {
            put("turnUsage", buildJsonObject { put("inputTokens", 23); put("totalTokens", 23) })
        })
        val correct = usageReceipt(key)
        val snap = SessionSnapshot(
            key = key, bridgeEpoch = 7, revision = 3, messages = listOf(msg),
            usage = UsageSummary(totalTokens = 23),
        )
        for (receipt in listOf(
            correct.copy(key = key.copy(conversationId = "other")),
            correct.copy(bridgeEpoch = 8),
            correct.copy(revision = 4),
            correct.copy(runtimeId = "other-runtime"),
            correct.copy(version = 2),
        )) {
            val sum = snap.copy(canonicalMeta = SessionCanonicalMeta(runtimeId = "rt", usageProjection = receipt))
                .toSessionUsageSummary()
            assertEquals(23L, sum.reportedInputTokens)
        }
    }

    @Test fun sameRevisionNativeReceiptInvalidationAndLateRefreshRemainAuthoritative() {
        val key = SessionKey("default", ProviderId.ACP, "late")
        val receipt = usageReceipt(key)
        val base = SessionSnapshot(key = key, bridgeEpoch = 7, revision = 3,
            canonicalMeta = SessionCanonicalMeta(runtimeId = "rt", usageProjection = receipt),
            usage = UsageSummary(totalTokens = 23))
        val msg = SessionMessage("m", "assistant", "answer", meta = buildJsonObject {
            put("turnUsage", buildJsonObject { put("inputTokens", 23); put("totalTokens", 23) })
        })
        val changed = base.applyEnvelope(SessionEventEnvelope(key = key, bridgeEpoch = 7, revision = 4, tsMs = 300,
            delta = SessionDelta.MessageUpsert(msg), canonicalMeta = base.canonicalMeta.copy(usageProjection = null)))
        assertEquals(null, changed.canonicalMeta.usageProjection)
        assertEquals(23L, changed.toSessionUsageSummary().reportedInputTokens)
        val refreshed = changed.applyEnvelope(SessionEventEnvelope(key = key, bridgeEpoch = 7, revision = 5, tsMs = 400,
            delta = SessionDelta.UsageUpdated(UsageSummary(totalTokens = 23, outputTokens = 23)),
            canonicalMeta = base.canonicalMeta.copy(usageProjection = receipt.copy(revision = 5, observedAtMs = 400))))
        val sum = refreshed.copy(messages = unreadableTranscript()).toSessionUsageSummary()
        assertEquals(null, sum.reportedInputTokens)
        assertEquals(23L, sum.reportedOutputTokens)
        assertEquals(400L, sum.updatedAtMs)
    }

    @Test fun completeCanonicalSummaryNeverReadsTranscript() {
        val snap = SessionSnapshot(
            key = SessionKey("default", ProviderId.CLAUDE, "complete"),
            messages = unreadableTranscript(),
            usage = completeCanonicalUsage(),
        )
        val sum = snap.toSessionUsageSummary()
        assertEquals(4L, sum.totalInputTokens)
        assertEquals(5L, sum.totalOutputTokens)
        assertEquals(6L, sum.totalReasoningTokens)
        assertEquals(7L, sum.totalCacheReadTokens)
        assertEquals(8L, sum.totalCacheWriteTokens)
        assertEquals(30L, sum.totalTokens)
        assertEquals(1200L, sum.totalDurationMs)
        assertEquals(2, sum.totalRequests)
        assertEquals(.03, requireNotNull(sum.totalCostUsd), 1e-9)
        assertEquals(.03, requireNotNull(sum.equivalentApiUsd), 1e-9)
        assertEquals(.21, requireNotNull(sum.equivalentApiCny), 1e-9)
        assertEquals("observed-model", sum.modelRecords.single().modelId)
    }

    @Test fun paginatedCanonicalCountsDoNotScanForImpossiblePriceFallback() {
        val snap = SessionSnapshot(
            key = SessionKey("default", ProviderId.CODEX, "paged-canonical"),
            historyWindow = HistoryWindow(1, "visible"),
            messages = unreadableTranscript(),
            usage = completeCanonicalUsage().copy(costUsd = null, equivalentCostUsd = null, equivalentCostCny = null),
        )
        val sum = snap.toSessionUsageSummary()
        assertEquals(30L, sum.totalTokens)
        assertEquals(null, sum.totalCostUsd)
        assertEquals(null, sum.equivalentApiUsd)
        assertEquals(null, sum.equivalentApiCny)
        assertEquals(2, sum.totalRequests)
        assertEquals("observed-model", sum.modelRecords.single().modelId)
    }

    @Test fun missingLegacyFieldsStillUseNativeTurnReceipts() {
        val msg = SessionMessage(id = "old", role = "assistant", text = "reply", meta = buildJsonObject {
            put("turnUsage", buildJsonObject {
                put("model", "historical-model")
                put("inputTokens", 100L)
                put("outputTokens", 20L)
                put("cachedTokens", 10L)
                put("reasoningTokens", 5L)
                put("cacheCreationTokens", 5L)
                put("totalTokens", 140L)
                put("durationMs", 300L)
                put("requestCount", 3)
                put("costUsd", .01)
                put("costCurrency", "USD")
                put("equivalentCostUsd", .01)
                put("equivalentCostCny", .07)
            })
        })
        val snap = SessionSnapshot(
            key = SessionKey("default", ProviderId.ACP, "legacy"),
            messages = listOf(msg),
            usage = UsageSummary(inputTokens = 100L, outputTokens = 20L, cachedInputTokens = 10L, totalTokens = 140L),
        )
        val sum = snap.toSessionUsageSummary("unrelated-selected-model")
        assertEquals(140L, sum.totalTokens)
        assertEquals(5L, sum.totalReasoningTokens)
        assertEquals(5L, sum.totalCacheWriteTokens)
        assertEquals(300L, sum.totalDurationMs)
        assertEquals(3, sum.totalRequests)
        assertEquals(.01, requireNotNull(sum.totalCostUsd), 1e-9)
        assertEquals(.07, requireNotNull(sum.equivalentApiCny), 1e-9)
        assertEquals("historical-model", sum.modelRecords.single().modelId)
    }

    @Test fun timingOnlyTurnReceiptKeepsActualFirstTextAndNativeRate() {
        val message = SessionMessage(id = "timed", role = "assistant", text = "reply", meta = buildJsonObject {
            put("turnUsage", buildJsonObject {
                put("firstTokenLatencyMs", 0L)
                put("firstTokenLatencySource", "bridge-observed-native-dispatch")
                put("durationMs", 120L)
                put("requestCount", 1)
                put("tokensPerSecond", 25.0)
                put("tokensPerSecondSource", "native")
            })
        })
        val usage = requireNotNull(message.extractTurnUsage())
        assertEquals(0L, usage.firstTokenLatencyMs)
        assertEquals(25.0, requireNotNull(usage.tokensPerSecond), 0.0)
        assertEquals(120L, usage.durationMs)
        assertEquals(1, usage.requestCount)
        assertEquals(0, usage.totalTokens)
    }

    @Test fun partialHistoryWithoutNativeTotalCannotBecomeSessionPrice() {
        val snap = SessionSnapshot(SessionKey("default", ProviderId.CODEX, "paged"),
            historyWindow = HistoryWindow(1, "visible"),
            messages = listOf(SessionMessage(id = "visible", role = "assistant", text = "reply", meta = buildJsonObject {
                put("turnUsage", buildJsonObject {
                    put("outputTokens", 12)
                    put("totalTokens", 12)
                    put("costUsd", 0.02)
                    put("costCurrency", "USD")
                    put("equivalentCostUsd", 0.02)
                    put("equivalentCostCny", 0.14)
                })
            })))
        val summary = snap.toSessionUsageSummary()
        assertEquals(null, summary.totalCostUsd)
        assertEquals(null, summary.equivalentCostUsd)
        assertEquals(null, summary.equivalentCostCny)
    }

    @Test fun durationAndRequestReceiptsAreNotDiscardedWithoutTokenCounters() {
        val key = SessionKey("default", ProviderId.AGY, "observed")
        val duration = SessionSnapshot(key, usage = UsageSummary(totalDurationMs = 1234L)).toSessionUsageSummary()
        assertTrue(duration.hasAnyData)
        assertEquals(1234L, duration.totalDurationMs)
        assertEquals("observed", duration.conversationId)
        val requests = SessionSnapshot(key, usage = UsageSummary(totalRequests = 2)).toSessionUsageSummary()
        assertTrue(requests.hasAnyData)
        assertEquals(2, requests.totalRequests)
        assertEquals(null, requests.reportedInputTokens)
    }

    @Test
    fun mapsPerTurnUsageCostAndQuotaDeltaOntoChatMessage() {
        val message = SessionMessage(
            id = "m-1",
            role = "assistant",
            text = "Completed analysis",
            turnId = "turn-1",
            meta = buildJsonObject {
                put("replyFinal", true)
                put("responseDurationMs", 12_500L)
                put("turnUsage", buildJsonObject {
                    put("inputTokens", 4_200L)
                    put("outputTokens", 850L)
                    put("reasoningTokens", 300L)
                    put("cachedTokens", 12_600L)
                    put("cacheCreationTokens", 100L)
                    put("totalTokens", 18_050L)
                    put("model", "gpt-5.4")
                    put("durationMs", 12_500L)
                    put("tokensPerSecond", 92.0)
                    put("tokensPerSecondSource", "native")
                    put("requestCount", 2)
                    put("costUsd", 0.0425)
                    put("costCurrency", "USD")
                    put("costEstimated", true)
                    put("equivalentCostUsd", 0.0425)
                    put("equivalentCostCny", 0.306)
                    put("costDetail", "≈¥0.3060")
                    put("quotaDeltaLabel", "5h -1.2% · 7d -0.3%")
                    put("updatedAtMs", 1_700_000_000_000L)
                })
            },
            updatedAtMs = 1_700_000_000_000L,
        )

        val chat = message.toChatMessage("conv-1", provider = ProviderId.CODEX)
        val usage = chat.tokenUsage
        assertNotNull(usage)
        assertEquals(4_200, usage!!.promptTokens)
        assertEquals(850, usage.outputTokens)
        assertEquals(300, usage.reasoningTokens)
        assertEquals(12_600, usage.cachedTokens)
        assertEquals(100, usage.cacheCreationTokens)
        assertEquals("gpt-5.4", usage.model)
        assertEquals(0.0425, usage.costUsd!!, 1e-6)
        assertEquals("USD", usage.costCurrency)
        assertTrue(usage.isEstimated)
        assertEquals("≈¥0.3060", usage.costDetail)
        assertEquals("5h -1.2% · 7d -0.3%", usage.quotaDeltaLabel)
        assertEquals(92.0, usage.tokensPerSecond!!, 1e-6)
        assertEquals(12_500L, chat.responseDurationMs)
        assertEquals("gpt-5.4", chat.modelId)
        assertNotNull(chat.turnUsage)
        assertEquals("turn-1", chat.turnUsage!!.turnId)
        assertEquals(MetricSource.ESTIMATED, usage.source)
        assertEquals(MetricSource.ESTIMATED, chat.turnUsage!!.source)
        assertEquals(.0425, chat.turnUsage!!.equivalentCostUsd!!, 1e-8)
        assertEquals(.306, chat.turnUsage!!.equivalentCostCny!!, 1e-8)
    }

    @Test
    fun mapsCumulativeSessionUsageAndPerModelContextWindow() {
        val snap = SessionSnapshot(
            key = SessionKey("default", ProviderId.CODEX, "conv-2"),
            messages = listOf(
                SessionMessage(
                    id = "m-1",
                    role = "assistant",
                    text = "Reply 1",
                    turnId = "t-1",
                    meta = buildJsonObject {
                        put("turnUsage", buildJsonObject {
                            put("inputTokens", 1_000L)
                            put("outputTokens", 400L)
                            put("reasoningTokens", 100L)
                            put("cachedTokens", 3_000L)
                            put("totalTokens", 4_500L)
                            put("model", "gpt-5.4")
                            put("durationMs", 5_000L)
                            put("costUsd", 0.015)
                            put("costCurrency", "USD")
                            put("costEstimated", true)
                            put("quotaDeltaLabel", "5h -0.8%")
                        })
                    },
                    updatedAtMs = 100L,
                )
            ),
            contextState = ContextWindowState(
                usedTokens = 45_000L,
                maxTokens = 272_000L,
                percent = 16.54f,
                modelId = "gpt-5.4",
                maxTokensEstimated = true,
            ),
            usage = UsageSummary(
                inputTokens = 1_000L,
                outputTokens = 400L,
                cachedInputTokens = 3_000L,
                totalTokens = 4_500L,
                reasoningTokens = 100L,
                totalDurationMs = 5_000L,
                totalRequests = 1,
                costUsd = 0.015,
                costCurrency = "USD",
                costEstimated = true,
                quotaDeltaLabel = "5h -0.8%",
            ),
            updatedAtMs = 100L,
        )

        val ctx = snap.toContextWindowState()
        assertEquals(45_000, ctx.currentTokens.value)
        assertEquals(272_000, ctx.maxContextTokens.value)
        assertEquals(MetricSource.ESTIMATED, ctx.maxContextTokens.source)
        assertEquals("gpt-5.4", ctx.modelId)

        val summary = snap.toSessionUsageSummary()
        assertEquals(1_000L, summary.totalInputTokens)
        assertEquals(400L, summary.totalOutputTokens)
        assertEquals(100L, summary.totalReasoningTokens)
        assertEquals(3_000L, summary.totalCacheReadTokens)
        assertEquals(4_500L, summary.totalTokens)
        assertEquals(5_000L, summary.totalDurationMs)
        assertEquals(0.015, summary.totalCostUsd!!, 1e-6)
        assertEquals("5h -0.8%", summary.quotaDeltaLabel)
        assertEquals(MetricSource.ESTIMATED, summary.source)
        assertEquals(1, summary.modelRecords.size)
        assertEquals("gpt-5.4", summary.modelRecords[0].modelId)
    }

    @Test
    fun fallsBackToSelectedModelWindowWhenSnapshotHasNoMaxTokensYet() {
        val snap = SessionSnapshot(
            key = SessionKey("default", ProviderId.CLAUDE, "conv-3"),
            contextState = ContextWindowState(usedTokens = 10_000L, maxTokens = 0L),
            updatedAtMs = 200L,
        )
        val ctx = snap.toContextWindowState(fallbackModelId = "claude-opus-4-6", fallbackMaxTokens = 200_000)
        assertEquals(10_000, ctx.currentTokens.value)
        assertEquals(200_000, ctx.maxContextTokens.value)
        assertEquals(MetricSource.ESTIMATED, ctx.maxContextTokens.source)
        assertEquals("claude-opus-4-6", ctx.modelId)
        assertEquals(0.05f, ctx.usageFraction!!, 0.001f)
    }

    @Test fun totalOnlyReceiptDoesNotManufactureRequestsOrCumulativeQuota() {
        val msg = SessionMessage(id = "a", role = "assistant", text = "answer", turnId = "t", meta = buildJsonObject {
            put("turnUsage", buildJsonObject { put("totalTokens", 900L); put("quotaDeltaLabel", "5h -1.2%") })
        })
        val snap = SessionSnapshot(SessionKey("default", ProviderId.ACP, "acp"), messages = listOf(msg),
            usage = UsageSummary(totalTokens = 900L))
        val sum = snap.toSessionUsageSummary("new-unrelated-model")
        assertEquals(900L, sum.totalTokens)
        assertEquals(0, sum.totalRequests)
        assertEquals(null, sum.reportedInputTokens)
        assertEquals(null, sum.reportedOutputTokens)
        assertEquals(null, sum.quotaDeltaLabel)
        assertTrue(sum.modelRecords.isEmpty())
    }

    @Test fun originalCurrencyAndCostBasisAreNeverMixedInFallback() {
        fun message(id: String, currency: String, cost: Double, estimate: Boolean) =
            SessionMessage(id = id, role = "assistant", text = "answer", turnId = id, meta = buildJsonObject {
                put("turnUsage", buildJsonObject {
                    put("model", "model")
                    put("inputTokens", 5)
                    put("costUsd", cost)
                    put("costCurrency", currency)
                    put("costEstimated", estimate)
                })
            })
        val mixed = SessionSnapshot(SessionKey("default", ProviderId.ACP, "acp"), messages = listOf(
            message("a", "CNY", 2.0, false), message("b", "USD", 1.0, true)))
        val sum = mixed.toSessionUsageSummary()
        assertEquals(null, sum.totalCostUsd)
        assertEquals(null, sum.modelRecords.single().costUsd)
        val authoritative = mixed.copy(usage = UsageSummary(costUsd = 4.0, costCurrency = "USD",
            equivalentCostUsd = .4, equivalentCostCny = 2.9)).toSessionUsageSummary()
        assertEquals(4.0, authoritative.totalCostUsd!!, 1e-8)
        assertEquals(MetricSource.EXACT, authoritative.source)
        assertEquals(.4, authoritative.equivalentApiUsd!!, 1e-8)
        assertEquals(2.9, authoritative.equivalentApiCny!!, 1e-8)
    }

    @Test fun selectedNewModelCannotSupplyOldModelContextLimit() {
        val snap = SessionSnapshot(SessionKey("default", ProviderId.CODEX, "ctx"),
            contextState = ContextWindowState(usedTokens = 15000L, modelId = "old"))
        val ctx = snap.toContextWindowState("new", 200000)
        assertEquals("old", ctx.modelId)
        assertEquals(null, ctx.maxContextTokens.value)
        assertEquals(null, ctx.usageFraction)
    }

    @Test fun partialTranscriptCannotInventCumulativeEquivalentCost() {
        val snap = SessionSnapshot(SessionKey("default", ProviderId.CODEX, "paged"),
            usage = UsageSummary(totalTokens = 9000L),
            messages = listOf(SessionMessage(id = "one", role = "assistant", text = "answer", meta = buildJsonObject {
                put("turnUsage", buildJsonObject {
                    put("inputTokens", 500)
                    put("outputTokens", 100)
                    put("totalTokens", 600)
                    put("costUsd", .2)
                    put("costEstimated", true)
                    put("equivalentCostUsd", .2)
                    put("equivalentCostCny", 1.4)
                })
            })))
        val summary = snap.toSessionUsageSummary()
        assertEquals(9000L, summary.totalTokens)
        assertEquals(null, summary.totalCostUsd)
        assertEquals(null, summary.equivalentApiUsd)
        assertEquals(null, summary.equivalentApiCny)
    }

    @Test fun prefersRustAuthoritativeModelRecordsDirectlyWithoutRescanningMessages() {
        val snap = SessionSnapshot(
            key = SessionKey("default", ProviderId.CLAUDE, "rust-usage"),
            usage = UsageSummary(
                inputTokens = 1500L,
                outputTokens = 400L,
                totalTokens = 1900L,
                totalRequests = 2,
                costUsd = 0.15,
                costCurrency = "USD",
                modelRecords = listOf(
                    SessionModelUsageRecord(
                        modelId = "claude-sonnet-4-6",
                        requestCount = 2,
                        inputTokens = 1500L,
                        outputTokens = 400L,
                        costUsd = 0.15,
                        costCurrency = "USD",
                        costEstimated = false,
                    )
                ),
            ),
        )
        val summary = snap.toSessionUsageSummary()
        assertEquals(1, summary.modelRecords.size)
        val rec = summary.modelRecords.single()
        assertEquals("claude-sonnet-4-6", rec.modelId)
        assertEquals(2, rec.requestCount)
        assertEquals(1500, rec.inputTokens)
        assertEquals(400, rec.outputTokens)
        assertEquals(0.15, rec.costUsd!!, 1e-9)
    }
}
