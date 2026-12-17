package ai.antigem.ui.chat

import ai.antigem.data.agent.AgentNativeQuotaBucket
import ai.antigem.data.agent.AgentQuotaStatus
import ai.antigem.domain.model.ModelQuota
import ai.antigem.domain.model.QuotaGroup
import ai.antigem.domain.model.QuotaPillWindow
import ai.antigem.domain.model.QuotaWindowUi
import java.time.Instant

internal fun agyAcpQuotaGroups(quota: AgentQuotaStatus?, now: Long): List<QuotaGroup> {
    val observed = quota?.observedAtMs ?: return emptyList()
    if (now - observed !in 0L..AgentQuotaStatus.NATIVE_FRESHNESS_MS) return emptyList()
    return quota.nativeBuckets
        .filter { it.nativeGroupId != null && it.nativeWindow != null && it.hasLiveFraction(observed, now) }
        .groupBy { checkNotNull(it.nativeGroupId) }
        .mapNotNull { (id, buckets) ->
            val title = buckets.map { it.group }.distinct().singleOrNull() ?: return@mapNotNull null
            val short = buckets.filter { it.nativeWindow == "5h" }.singleOrNull()?.toWindow("5h")
            val weekly = buckets.filter { it.nativeWindow == "weekly" }.map { it.toWindow("7d") }
            if (short == null && weekly.isEmpty()) null else QuotaGroup(id, title, short, weekly)
        }
}

internal fun List<QuotaGroup>.agyAcpRing(modelId: String, groupId: String?, window: QuotaPillWindow): ModelQuota? =
    firstOrNull { it.id == groupId }?.toModelQuota(modelId, window)

internal fun AgentQuotaStatus.nextAgyAcpQuotaExpiry(now: Long): Long? {
    val observed = observedAtMs ?: return null
    if (now - observed !in 0L..AgentQuotaStatus.NATIVE_FRESHNESS_MS) return null
    val freshness = observed + AgentQuotaStatus.NATIVE_FRESHNESS_MS + 1
    return nativeBuckets.asSequence()
        .filter { it.nativeGroupId != null && it.nativeWindow != null && it.hasLiveFraction(observed, now) }
        .map { bucket ->
            val reset = bucket.resetIso?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }
                ?: bucket.resetInSeconds?.takeIf { it in 0L..(AgentQuotaStatus.NATIVE_FRESHNESS_MS / 1000) }
                    ?.let { observed + it * 1000 }
            minOf(freshness, reset ?: freshness)
        }.filter { it > now }.minOrNull()
}

private fun AgentNativeQuotaBucket.hasLiveFraction(observed: Long, now: Long): Boolean =
    disabled != true && remainingFraction?.let { it.isFinite() && it in 0f..1f } == true && !isExpired(observed, now)

private fun AgentNativeQuotaBucket.toWindow(label: String) =
    QuotaWindowUi(label, checkNotNull(remainingFraction), resetIso, oneDecimal = true)
