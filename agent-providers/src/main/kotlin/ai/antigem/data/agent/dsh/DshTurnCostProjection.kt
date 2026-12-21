package ai.antigem.data.agent.dsh

import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import java.util.Locale

internal data class DshTurnCostContext(
    val currency: String,
    val language: String,
    val fallbackModelId: String?,
    val calendarLocale: Locale = Locale.getDefault(Locale.Category.FORMAT),
) {
    fun enrich(message: ChatMessage, now: () -> Long = System::currentTimeMillis): ChatMessage {
        if (message.role != MessageRole.ASSISTANT) return message
        val usage = message.tokenUsage ?: return message
        if (usage.costUsd != null || usage.isEstimated) return message
        val modelId = message.modelId?.takeIf { it.isNotBlank() }
            ?: usage.model?.takeIf { it.isNotBlank() }
            ?: fallbackModelId
            ?: return message
        val timestampMs = usage.updatedAtMs.takeIf { it > 0L }
            ?: message.createdAt.takeIf { it > 0L }
            ?: now()
        val estimate = DeepSeekTokenPricing.estimateCost(
            modelId, usage, timestampMs, currency, language, calendarLocale
        ) ?: return message
        return message.copy(tokenUsage = usage.copy(
            costUsd = estimate.cost,
            costCurrency = estimate.currency,
            costDetail = estimate.detail
        ))
    }
}

internal fun DshTranscript.DurableProjectionCache.enrichPrefix(
    pricing: DshTurnCostContext,
    now: () -> Long = System::currentTimeMillis,
): List<ChatMessage> {
    pricedPrefix?.takeIf { it.first == pricing }?.let { return it.second }
    // Only this immutable projection's prefix is reusable. Undated prices can cross peak boundaries.
    var usesWallClock = false
    var changed = false
    val enriched = prefixMessages.map { message ->
        pricing.enrich(message) {
            usesWallClock = true
            now()
        }.also { changed = changed || it !== message }
    }
    val result = if (changed) enriched else prefixMessages
    pricedPrefix = if (usesWallClock) null else pricing to result
    return result
}
