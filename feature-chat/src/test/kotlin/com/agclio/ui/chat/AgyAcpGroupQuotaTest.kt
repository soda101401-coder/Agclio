package com.agclio.ui.chat

import com.agclio.data.session.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class AgyAcpGroupQuotaTest {
    private val auth = ProviderAuthStatus(ProviderId.AGY, "work", AuthPhase.SIGNED_IN,
        email = "owner@example.invalid", runtimeId = "linux-a", updatedAtMs = 123_000L, quotaObservedAtMs = 123_000L,
        nativeExt = buildJsonObject {
            put("generation", 9)
            put("agyQuotaSummary", buildJsonObject {
                put("groups", buildJsonArray {
                    add(buildJsonObject {
                        put("groupId","gemini"); put("groupName","Gemini")
                        put("fiveHour",buildJsonObject { put("remainingFraction",0.625);put("resetTime","2030-01-01T12:00:00Z") })
                    })
                })
            })
        })
    @Test fun modelGroupsUseExactProfileRuntimeAccountAndGeneration() {
        val quota = projectAgyAcpGroupQuota(auth,"work","linux-a","owner@example.invalid","9")!!
        val groups = quota.displayGroups(123_001L)
        assertTrue(quota.displayGroups(423_001L).isEmpty())
        assertEquals("Gemini",groups.single().label)
        assertEquals(0.625f,groups.single().windows.single().remaining,0.001f)
        assertEquals("2030-01-01T12:00:00Z",groups.single().windows.single().resetIso)
        assertNull(projectAgyAcpGroupQuota(auth,"other","linux-a","owner@example.invalid","9"))
        assertNull(projectAgyAcpGroupQuota(auth,"work","linux-b","owner@example.invalid","9"))
        assertNull(projectAgyAcpGroupQuota(auth,"work","linux-a","other@example.invalid","9"))
        assertNull(projectAgyAcpGroupQuota(auth,"work","linux-a",null,"9"))
        assertNull(projectAgyAcpGroupQuota(auth,"work","linux-a","owner@example.invalid","10"))
        assertNull(projectAgyAcpGroupQuota(auth.copy(phase=AuthPhase.SIGNED_OUT),"work","linux-a","owner@example.invalid","9"))
        assertNull(projectAgyAcpGroupQuota(auth.copy(provider=ProviderId.ACP),"work","linux-a","owner@example.invalid","9"))
    }
    @Test fun absentFractionIsNotInventedAsFullQuota() {
        val ext = Json.parseToJsonElement("""{"generation":9,"agyQuotaSummary":{"groups":[{"groupId":"gemini","groupName":"Gemini","fiveHour":{"resetTime":"2030-01-01T12:00:00Z"}}]}}""")
        assertNull(projectAgyAcpGroupQuota(auth.copy(nativeExt=ext),"work","linux-a","owner@example.invalid","9"))
    }
    @Test fun observedZeroQuotaRemainsVisible() {
        val ext = Json.parseToJsonElement("""{"generation":9,"agyQuotaSummary":{"groups":[{"groupId":"gemini","groupName":"Gemini","fiveHour":{"remainingFraction":0.0}}]}}""")
        val quota = projectAgyAcpGroupQuota(auth.copy(nativeExt=ext),"work","linux-a","owner@example.invalid","9")!!
        assertEquals(0f, quota.displayGroups(123_001L).single().windows.single().remaining, 0f)
    }
    @Test fun quickPanelHidesClaudeGroupAndDoesNotFabricateMissingNativeWindow() {
        val ext = Json.parseToJsonElement("""{"generation":9,"agyQuotaSummary":{"groups":[
            {"groupId":"claude_gpt","groupName":"Claude / GPT","fiveHour":{"remainingFraction":0.99}},
            {"groupId":"gemini","groupName":"Gemini","fiveHour":{"remainingFraction":0.0},"weekly":{"resetTime":"2030-01-01T12:00:00Z"}},
            {"groupId":"argon","groupName":"Argon","fiveHour":{"remainingFraction":0.25}}
        ]}}""")
        val row = auth.copy(nativeExt=ext)
        val quota = projectAgyAcpGroupQuota(row,"work","linux-a","owner@example.invalid","9")!!
        assertEquals(listOf("Gemini","Argon"),quota.displayGroups(123_001L).map { it.label })
        assertEquals(3,projectScopedAgyQuotaSummary(row,"9",null,null)?.groups?.size)
        val gemini = com.agclio.domain.model.AiModel("gemini","Gemini")
        val windows = agyQuickModelWindows(row,"9",gemini,emptyMap())
        assertEquals(1,windows.size); assertEquals(0f,windows.single().remaining,0f)
        assertEquals(123_000L, windows.single().observedAtMs!!)
        assertTrue(agyQuickModelWindows(row,"9",com.agclio.domain.model.AiModel("claude","Claude"),emptyMap()).isEmpty())
        assertTrue(agyQuickModelWindows(row,"9",com.agclio.domain.model.AiModel("unknown","Unknown"),emptyMap()).isEmpty())
        assertTrue(agyQuickModelWindows(row,"10",gemini,emptyMap()).isEmpty())
    }
    @Test fun acpAccountSelectionNeverGuessesAmongMultipleIdentities() {
        fun status(accounts:String)=Json.parseToJsonElement("""{"state":"authenticated","accounts":$accounts}""")
        assertEquals("b@example.invalid",nativeAcpAccountEmail(status("""[{"email":"a@example.invalid"},{"email":"b@example.invalid","active":true}]""")))
        assertNull(nativeAcpAccountEmail(status("""[{"email":"a@example.invalid"},{"email":"b@example.invalid"}]""")))
        assertNull(nativeAcpAccountEmail(status("""[{"email":"a@example.invalid","active":true},{"email":"b@example.invalid","active":true}]""")))
        assertNull(nativeAcpAccountEmail(Json.parseToJsonElement("""{"state":"unauthenticated","accounts":[{"email":"a@example.invalid"}]}""")))
    }
}
