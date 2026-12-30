package com.agclio.data.local

import com.agclio.domain.model.AgentKind
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class EnabledStartupAccountReceiptTest {
    @Test fun agyReusesOneAggregateReceiptPinnedToActualProfileAndGenerationEvenSignedOut() {
        for (loggedIn in listOf(false, true)) {
            val paths = mutableListOf<String>()
            val observed = readStartupAccountReceipt(AgentKind.AGY, "agy", "work",
                "profile=work&runtimeId=app%3Alinux%3Aubuntu", 73L) { path, body, timeout, headers ->
                paths += path
                assertNull(body)
                assertEquals(30L, timeout)
                assertEquals("work", headers["X-Agclio-Persistence-Environment"])
                JSONObject().put("success",true).put("account",JSONObject().put("isLoggedIn",loggedIn))
            }
            assertTrue(observed)
            assertEquals(listOf("/api/v2/agy/account?profile=work&runtimeId=app%3Alinux%3Aubuntu&generation=73"), paths)
        }
    }

    @Test fun malformedAgyReceiptFailsHonestlyAndOtherProvidersKeepTheirNativeAuthRead() {
        val malformed = runCatching {
            readStartupAccountReceipt(AgentKind.AGY, "agy", "work", "profile=work&runtimeId=rt", 1L) { _, _, _, _ ->
                JSONObject().put("success", true).put("account", JSONObject())
            }
        }
        assertTrue(malformed.isFailure)
        for (source in listOf("native","atRestCached")) {
            val observed = readStartupAccountReceipt(AgentKind.CODEX,"codex","work","profile=work&runtimeId=rt",null) {
                    path, body, timeout, headers ->
                assertEquals("/api/v2/auth/status?profile=work&runtimeId=rt",path)
                assertEquals("codex",body!!.getString("provider"))
                assertTrue(body.getBoolean("probeOnly"))
                assertEquals(30L, timeout)
                assertTrue(headers.isEmpty())
                JSONObject().put("source", source)
            }
            assertEquals(source == "native", observed)
        }
    }
}
