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
