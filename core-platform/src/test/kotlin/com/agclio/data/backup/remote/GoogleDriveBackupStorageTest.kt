package com.agclio.data.backup.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GoogleDriveBackupStorageTest {

    @Test
    fun buildsMinimalNonSensitiveDriveFilePkceAuthorizationUrl() {
        val url = GoogleDriveOAuth.buildAuthorizationUrl(
            clientId = "123456-demo.apps.googleusercontent.com",
            redirectUri = "http://127.0.0.1:43210/oauth2/callback",
            codeChallenge = "abc_challenge_123",
            state = "state_xyz",
        )
        assertTrue(url.startsWith("https://accounts.google.com/o/oauth2/v2/auth?"))
        assertTrue(url.contains("scope=https%3A%2F%2Fwww.googleapis.com%2Fauth%2Fdrive.file"))
        assertTrue(url.contains("code_challenge_method=S256"))
        assertTrue(url.contains("access_type=offline"))
        assertTrue(url.contains("state=state_xyz"))
        assertFalse(url.contains("auth%2Fdrive&"))
    }

    @Test
    fun parsesLoopbackCallbackQueryCleanly() {
        val ok = GoogleDriveOAuth.parseCallbackQuery(
            "GET /oauth2/callback?state=st_1&code=4%2F0AfJohX_demo&scope=https%3A%2F%2Fwww.googleapis.com%2Fauth%2Fdrive.file HTTP/1.1",
        )
        assertEquals("4/0AfJohX_demo", ok.code)
        assertEquals("st_1", ok.state)
        assertNull(ok.error)

        val denied = GoogleDriveOAuth.parseCallbackQuery(
            "GET /oauth2/callback?error=access_denied&state=st_1 HTTP/1.1",
        )
        assertNull(denied.code)
        assertEquals("access_denied", denied.error)
        assertEquals("st_1", denied.state)
    }

    @Test
    fun validatesGoogleDriveRemoteBackupProfileAndConstructsStorage() {
        val incomplete = RemoteBackupProfile(
            provider = RemoteBackupProvider.GOOGLE_DRIVE,
            usernameOrAccessKey = "123-demo.apps.googleusercontent.com",
            sessionToken = "",
        )
        assertFalse(incomplete.isConfigured())

        val ready = incomplete.copy(sessionToken = "1//0g_demo_refresh_token", directory = "Agclio")
        assertTrue(ready.isConfigured())
        assertTrue(ready.toStorage() is GoogleDriveBackupStorage)
    }

    @Test
    fun computesRfc7636PkceS256CodeChallenge() {
        // RFC 7636 Appendix B official test vector
        val verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        assertEquals(
            "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM",
            GoogleDriveOAuth.codeChallengeS256(verifier),
        )
    }
}
