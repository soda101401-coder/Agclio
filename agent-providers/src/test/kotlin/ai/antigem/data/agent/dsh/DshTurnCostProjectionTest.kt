package ai.antigem.data.agent.dsh

import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.TokenUsage
import ai.antigem.protocol.dsh.DshProtocol
import org.junit.Test

class DshTurnCostProjectionTest {
    private val pricing = DshTurnCostContext("USD", "en", "deepseek-flash")
    private val timestamp = 1_797_298_200_000L

    @Test
    fun pricedHistoryRetainsIdentityDuringAssistantDeltas() {
        val transcript = completedHistory()
        val historical = transcript.toChatMessagesImpl(pricing).single()
        check(historical.tokenUsage?.costUsd != null)
        repeat(4) {
            transcript.frame("""{"type":"assistant-stream","attemptId":"attempt","chunk":{"type":"text-delta","delta":"next "}}""")
            val messages = transcript.toChatMessagesImpl(pricing)
            check(messages.first() === historical) { "Streaming recalculated the completed turn estimate" }
            check(messages.last().isStreaming)
            check(messages.last().content == "next ".repeat(it + 1))
            check(transcript.toChatMessages().first().tokenUsage?.costUsd == null)
        }
    }

    @Test
    fun currencyLanguageFallbackAndDurableRevisionKeepPricesCurrent() {
        val transcript = completedHistory()
        val usd = transcript.toChatMessagesImpl(pricing).single()
        val cny = transcript.toChatMessagesImpl(pricing.copy(currency = "CNY", language = "zh")).single()
        val cnyUsage = checkNotNull(cny.tokenUsage)
        check(cnyUsage.costCurrency == "CNY")
        check(cnyUsage.costDetail?.contains("估算") == true)
        check(cnyUsage.costUsd != usd.tokenUsage?.costUsd)
        val pro = transcript.toChatMessagesImpl(pricing.copy(fallbackModelId = "deepseek-v4-pro")).single()
        check(pro.tokenUsage?.costUsd != usd.tokenUsage?.costUsd)

        transcript.frame("""{"type":"snapshot","events":[
            {"seq":1,"type":"turn/start","time":$timestamp},
            {"seq":2,"type":"assistant/message","time":$timestamp,"data":{"content":[{"type":"text","text":"revised"}],"usage":{"inputTokens":2048,"outputTokens":8}}},
            {"seq":3,"type":"turn/end","time":$timestamp}
        ]}""")
        val revised = transcript.toChatMessagesImpl(pricing).single()
        check(revised.content == "revised")
        check(revised.tokenUsage?.costUsd != usd.tokenUsage?.costUsd)
    }

    @Test
    fun absentTimestampIsNeverPermanentlyMemoized() {
        val raw = ChatMessage(
            conversationId = "history",
            role = MessageRole.ASSISTANT,
            content = "stream",
            createdAt = 0L,
            tokenUsage = TokenUsage(promptTokens = 120, outputTokens = 8)
        )
        val cached = DshTranscript.DurableProjectionCache(
            revision = 1,
            running = false,
            prefixMessages = listOf(raw),
            messagesWithoutDraft = listOf(raw),
            openTurn = null,
            openTurnAnchorSeq = null,
            lastCompletedTurnAssistantId = null,
            unresolvedImageIds = emptyList()
        )
        val peak = cached.enrichPrefix(pricing) { timestamp }.single()
        val offPeak = cached.enrichPrefix(pricing) { timestamp + 10 * 3_600_000L }.single()
        val peakCost = checkNotNull(peak.tokenUsage?.costUsd)
        val offPeakCost = checkNotNull(offPeak.tokenUsage?.costUsd)
        check(peakCost != offPeakCost)
    }

    private fun completedHistory() = DshTranscript("history").apply {
        frame("""{"type":"snapshot","projections":{"running":true},"events":[
            {"seq":1,"type":"turn/start","time":$timestamp},
            {"seq":2,"type":"assistant/message","time":$timestamp,"data":{"content":[{"type":"text","text":"complete"}],"usage":{"inputTokens":120,"outputTokens":8}}},
            {"seq":3,"type":"turn/end","time":$timestamp},
            {"seq":4,"type":"turn/start","time":$timestamp}
        ]}""")
    }

    private fun DshTranscript.frame(json: String) = applyFollowFrame(DshProtocol.json.parseToJsonElement(json))
}
