package com.agclio.data.session

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DraftControlCwdPromotionTest {
    private val hostRoot = "/data/user/0/com.agclio/files/home/projects"
    private val guestRoot = "/opt/agclio/projects"

    /** Same host mount mapping supplied to Codex before thread/start. */
    private fun runtimePath(path: String): String =
        if (path == hostRoot || path.startsWith("$hostRoot/"))
            guestRoot + path.removePrefix(hostRoot)
        else path

    @Test fun nativeFirstTurnReceiptMatchesTheSameSharedDirectory() {
        // Explicit project choice starts with the Android host path; the exact
        // Native thread/start receipt returns that project's Linux guest alias.
        val requested = "$hostRoot/Agclio"
        val resolved = runtimePath(requested)
        assertTrue(matchesDraftControlCwd(requested, resolved, "$guestRoot/Agclio"))
        assertTrue(matchesDraftControlCwd(requested, resolved, requested))
    }

    @Test fun differentDirectoriesAndUnmappedRemotePathsStillFail() {
        val requested = "$hostRoot/Agclio"
        assertFalse(matchesDraftControlCwd(requested, runtimePath(requested), "$guestRoot/Another"))
        assertFalse(matchesDraftControlCwd(requested, null, "$guestRoot/Agclio"))
        assertFalse(matchesDraftControlCwd(null, null, guestRoot))
        assertTrue(matchesDraftControlCwd("/unchanged", null, "/unchanged"))
    }
}
