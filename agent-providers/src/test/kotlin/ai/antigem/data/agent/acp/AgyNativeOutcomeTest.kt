package ai.antigem.data.agent.acp

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class AgyNativeOutcomeTest {
    @Test fun quotaAndRateLimitAreDistinct() {
        val plain = AgyNativeOutcomeReader.rpc(Json.parseToJsonElement("""{"code":429,"message":"rate limited"}"""), 0)
        assertEquals(AgyFailureKind.RATE_LIMIT, plain.kind)
        val quota = AgyNativeOutcomeReader.stop("ERROR", JsonPrimitive("RESOURCE_EXHAUSTED (code 429): quota exhausted. Resets in 1m2.1s."), 0)
        assertEquals(AgyFailureKind.QUOTA, quota?.kind)
        assertEquals(Instant.ofEpochSecond(63), quota?.resetAt)
    }
    @Test fun nativeLimitsAreCaseInsensitiveAndDoNotBecomeQuotaOrSuccess() {
        for (reason in listOf("MAX_INVOCATIONS", "max_forced_invocations", " Max_Steps_Exceeded ")) {
            assertEquals(AgyFailureKind.INTERRUPTED, AgyNativeOutcomeReader.stop(reason, null, 0)?.kind)
            assertEquals(AgyFailureKind.INTERRUPTED, AgyNativeOutcomeReader.stop(reason, buildJsonObject { put("present", true) }, 0)?.kind)
        }
        assertEquals(AgyFailureKind.TOKEN_LIMIT, AgyNativeOutcomeReader.stop("max_token_budget_exceeded", null, 0)?.kind)
        assertEquals(AgyFailureKind.CANCELLED, AgyNativeOutcomeReader.stop(" user_canceled ", JsonPrimitive("error"), 0)?.kind)
        assertNull(AgyNativeOutcomeReader.stop("TERMINAL_CUSTOM_HOOK", null, 0))
        val structured = Json.parseToJsonElement("""{"code":429,"status":"resource_exhausted","details":[{"reason":"quota_exhausted","metadata":{"quotaResetDelay":"1m2.1s"}}]}""")
        val quota = AgyNativeOutcomeReader.stop("MAX_INVOCATIONS", structured, 0)
        assertEquals(AgyFailureKind.QUOTA, quota?.kind)
        assertEquals(Instant.ofEpochSecond(63), quota?.resetAt)
        assertEquals(AgyFailureKind.RATE_LIMIT, AgyNativeOutcomeReader.stop("ERROR",
            Json.parseToJsonElement("""{"code":429,"metadata":{"retryDelay":"2s"}}"""), 0)?.kind)
        assertEquals(AgyFailureKind.RATE_LIMIT, AgyNativeOutcomeReader.stop("ERROR",
            Json.parseToJsonElement("""{"reason":"rate_limit_exceeded"}"""), 0)?.kind)
    }
    @Test fun permissionDoesNotLogOutAndUnknownRefusalIsNotQuota() {
        assertEquals(AgyFailureKind.PERMISSION, AgyNativeOutcomeReader.rpc(Json.parseToJsonElement("""{"code":403}"""), 0).kind)
        assertEquals(AgyFailureKind.AUTH, AgyNativeOutcomeReader.rpc(Json.parseToJsonElement("""{"code":-32000}"""), 0).kind)
        assertEquals(AgyFailureKind.SESSION, AgyNativeOutcomeReader.rpc(Json.parseToJsonElement("""{"code":-32002}"""), 0).kind)
        assertEquals(AgyFailureKind.INTERRUPTED, AgyNativeOutcomeReader.stop("refusal", null, 0)?.kind)
        assertEquals(AgyFailureKind.TOKEN_LIMIT, AgyNativeOutcomeReader.stop("max_tokens", null, 0)?.kind)
        assertNull(AgyNativeOutcomeReader.stop("end_turn", null, 0))
    }
}
