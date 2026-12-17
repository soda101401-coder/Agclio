package ai.antigem.ui.chat

import ai.antigem.data.agent.AgentNativeQuotaBucket
import ai.antigem.data.agent.AgentQuotaStatus
import ai.antigem.domain.model.QuotaPillWindow
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AgyAcpQuotaPillTest {
    private val observed = Instant.parse("2026-12-16T05:00:00Z").toEpochMilli()

    @Test fun onlyExplicitLiveGroupProducesRingInChosenWindow() {
        val quota = AgentQuotaStatus(observedAtMs = observed, nativeBuckets = listOf(
            bucket("gemini", "5h", .6f), bucket("gemini", "weekly", .3f), bucket("claude", "5h", .85f),
        ))
        val groups = agyAcpQuotaGroups(quota, observed)
        assertNull(groups.agyAcpRing("gemini-4", null, QuotaPillWindow.FIVE_HOUR))
        assertNull(groups.agyAcpRing("gemini-4", "missing", QuotaPillWindow.FIVE_HOUR))
        assertEquals(.6f, checkNotNull(groups.agyAcpRing("gemini-4", "gemini", QuotaPillWindow.FIVE_HOUR)?.pillRemaining), .00001f)
        assertEquals(.3f, checkNotNull(groups.agyAcpRing("gemini-4", "gemini", QuotaPillWindow.WEEKLY)?.pillRemaining), .00001f)
    }

    @Test fun unknownExpiredAndDisabledBucketsNeverTurnIntoZero() {
        val quota = AgentQuotaStatus(observedAtMs = observed, nativeBuckets = listOf(
            bucket("unknown", "5h", null).copy(remainingAmount = "4"),
            bucket("expired", "5h", .8f).copy(resetIso = "2026-12-16T04:59:00Z"),
            bucket("disabled", "5h", 1f).copy(disabled = true),
            bucket("exhausted", "5h", 0f),
        ))
        val groups = agyAcpQuotaGroups(quota, observed)
        assertEquals(listOf("exhausted"), groups.map { it.id })
        assertEquals(0f, checkNotNull(groups.agyAcpRing("model", "exhausted", QuotaPillWindow.FIVE_HOUR)?.pillRemaining), .00001f)
        assertEquals(emptyList<String>(), agyAcpQuotaGroups(quota, observed + 300_001L).map { it.id })
    }

    @Test fun schedulesExpiryOnlyForPublishedUsableWindows() {
        val quota = AgentQuotaStatus(observedAtMs = observed, nativeBuckets = listOf(
            bucket("first", "5h", .5f).copy(resetInSeconds = 30),
            bucket("second", "weekly", .7f).copy(resetInSeconds = 75),
        ))
        assertEquals(observed + 30_000, quota.nextAgyAcpQuotaExpiry(observed))
        assertEquals(observed + 75_000, quota.nextAgyAcpQuotaExpiry(observed + 30_000))
        assertNull(quota.nextAgyAcpQuotaExpiry(observed + 300_001))
    }

    private fun bucket(groupId: String, window: String, remaining: Float?) = AgentNativeQuotaBucket(
        group = groupId, id = "$groupId-$window", label = window, remainingFraction = remaining,
        remainingAmount = null, resetIso = null, resetInSeconds = null, disabled = false,
        nativeGroupId = groupId, nativeWindow = window,
    )
}
