package ai.antigem.data.agent.openai

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test
import java.util.Date

class SiwcProtocolTest {
    @Test fun authorizationUsesPkceAndIssuedClient() {
        val verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", SiwcProtocol.challenge(verifier))
        val url = SiwcProtocol.authorize("oaiapp_test", "urn:uuid:test", "http://127.0.0.1:1234/auth/callback",
            "state", "nonce", verifier).toHttpUrl()
        assertEquals("oaiapp_test", url.queryParameter("client_id"))
        assertNull(url.queryParameter("agent_name_hint"))
        assertEquals("S256", url.queryParameter("code_challenge_method"))
        assertEquals(SiwcProtocol.RESOURCE, url.queryParameter("resource"))
        assertEquals("http://127.0.0.1:1234/auth/callback", url.queryParameter("redirect_uri"))
        assertNull(url.queryParameter("prompt"))
        val consent = SiwcProtocol.authorize("oaiapp_test", "urn:uuid:test", "http://127.0.0.1:1234/auth/callback",
            "state", "nonce", verifier, requestConsent = true).toHttpUrl()
        assertEquals("consent", consent.queryParameter("prompt"))
    }

    @Test fun modelCatalogAndStatelessRequest() {
        val data = Json.parseToJsonElement("""{"models":[{"slug":"a","display_name":"A","visibility":"list"},{"slug":"hidden","visibility":"hide"}]}""") as JsonObject
        assertEquals(listOf(SiwcModel("a","A")), SiwcProtocol.parseModels(data))
        val body = SiwcProtocol.requestBody("a", listOf(SiwcMessage("user","hello")), null)
        assertEquals(JsonPrimitive(false), body["store"])
        assertEquals(JsonPrimitive(true), body["stream"])
        assertFalse(body.containsKey("tools"))
        assertFalse(body.containsKey("previous_response_id"))
    }

    @Test fun inlineAttachmentsAndReasoningWithoutToolsOrFilesApi() {
        val image = ai.antigem.domain.model.ChatAttachment(name = "photo.png", path = "", isImage = true,
            mimeType = "image/png", size = 3, base64 = "YWJj")
        val pdf = ai.antigem.domain.model.ChatAttachment(name = "notes.pdf", path = "",
            mimeType = "application/pdf", size = 3, base64 = "ZGVm")
        val body = SiwcProtocol.requestBody("m", listOf(SiwcMessage("user", "Read", listOf(image, pdf)),
            SiwcMessage("assistant", "Answer"), SiwcMessage("user", "Follow-up")), null, SiwcReasoning("low", true))
        val parts = body["input"]!!.jsonArray[0].jsonObject["content"]!!.jsonArray
        assertEquals("input_text", parts[0].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("data:image/png;base64,YWJj", parts[1].jsonObject["image_url"]!!.jsonPrimitive.content)
        assertEquals("notes.pdf", parts[2].jsonObject["filename"]!!.jsonPrimitive.content)
        assertEquals("data:application/pdf;base64,ZGVm", parts[2].jsonObject["file_data"]!!.jsonPrimitive.content)
        assertEquals("low", body["reasoning"]!!.jsonObject["effort"]!!.jsonPrimitive.content)
        assertFalse(body.containsKey("tools"))
        assertFalse(body.containsKey("previous_response_id"))
        assertFalse(body.toString().contains("file_id"))
    }

    @Test fun catalogOnlyUsesExplicitCapabilities() {
        val catalog = SiwcProtocol.parseModels(Json.parseToJsonElement("""{"models":[{"slug":"a","visibility":"list","supported_reasoning_efforts":[{"effort":"low"},"high","future-effort","not an identifier"],"input_modalities":["text","image"],"supports_reasoning_summaries":true},{"slug":"b","visibility":"list"}]}""").jsonObject)
        assertEquals(listOf("low", "high", "future-effort"), catalog[0].reasoningEfforts)
        assertEquals("future-effort", SiwcProtocol.requestBody("a", listOf(SiwcMessage("user", "hi")), null,
            SiwcReasoning("future-effort", false))["reasoning"]!!.jsonObject["effort"]!!.jsonPrimitive.content)
        assertEquals(true, catalog[0].supportsImages)
        assertTrue(catalog[0].supportsReasoningSummary)
        assertTrue(catalog[1].reasoningEfforts.isEmpty())
        assertNull(catalog[1].supportsImages)
        assertFalse(SiwcProtocol.requestBody("b", listOf(SiwcMessage("user", "hi")), null).containsKey("reasoning"))
    }

    @Test fun directAdmissionAndResponseErrorsKeepSafeDiagnostics() {
        val response = okhttp3.Response.Builder()
            .request(okhttp3.Request.Builder().url("https://api.openai.com/v1/responses").build())
            .protocol(okhttp3.Protocol.HTTP_1_1).code(400).message("Bad Request")
            .header("x-request-id", "req_test").build()
        val failure = SiwcProtocol.httpError(response, Json.parseToJsonElement(
            """{"error":{"code":"subscription_sharing_unsupported_capability","param":"tools[0].type"}}"""
        ).jsonObject)
        assertEquals("subscription_sharing_unsupported_capability", failure.code)
        assertEquals(400, failure.httpStatus)
        assertEquals("tools[0].type", failure.parameter)
        assertEquals("req_test", failure.requestId)
        val admission = SiwcProtocol.httpError(response.newBuilder().code(403).build(),
            Json.parseToJsonElement("""{"detail":"arbitrary text not retained"}""").jsonObject)
        assertEquals("http_403", admission.code)
        assertTrue(admission.admissionDetail)
        assertTrue(admission.diagnostic.contains("arbitrary text"))
        assertFalse(admission.message.orEmpty().contains("arbitrary text"))
        val event = SiwcProtocol.eventError(Json.parseToJsonElement(
            """{"type":"response.failed","response":{"error":{"code":"invalid_request_error","param":"reasoning.effort"}}}"""
        ).jsonObject, null, "req_stream")
        assertEquals("invalid_request_error", event.code)
        assertEquals("reasoning.effort", event.parameter)
        assertEquals("req_stream", event.requestId)
    }

    @Test fun onlyTerminalRefreshFailuresInvalidateCredentials() {
        for (code in listOf("invalid_grant", "invalid_refresh_token", "token_expired",
            "refresh_token_expired", "refresh_token_invalidated", "refresh_token_reused")) {
            assertTrue(code, SiwcProtocol.terminalRefreshError(code))
        }
        for (code in listOf("invalid_client", "http_503", "subscription_sharing_usage_limit_exceeded",
            "subscription_sharing_invalid_user")) {
            assertFalse(code, SiwcProtocol.terminalRefreshError(code))
        }
    }

    @Test fun verifiesSignatureAudienceIssuerAndNonce() {
        val key = RSAKeyGenerator(2048).keyID("test").generate()
        val now = System.currentTimeMillis()
        val jwt = SignedJWT(JWSHeader.Builder(JWSAlgorithm.RS256).keyID("test").build(),
            JWTClaimsSet.Builder().issuer(SiwcProtocol.ISSUER).subject("account")
                .audience("oaiapp_test").issueTime(Date(now)).expirationTime(Date(now + 60_000))
                .claim("nonce", "expected").build())
        jwt.sign(RSASSASigner(key))
        val raw = jwt.serialize()
        val keys = JWKSet(key.toPublicJWK())
        assertEquals("account", SiwcProtocol.validateIdentity(raw, "oaiapp_test", "expected", keys, now).subject)
        assertTrue(runCatching { SiwcProtocol.validateIdentity(raw, "other", "expected", keys, now) }.isFailure)
        assertTrue(runCatching { SiwcProtocol.validateIdentity(raw, "oaiapp_test", "wrong", keys, now) }.isFailure)
        assertTrue(runCatching { SiwcProtocol.validateIdentity(raw, "oaiapp_test", "expected", keys, now + 120_000) }.isFailure)
    }
}
