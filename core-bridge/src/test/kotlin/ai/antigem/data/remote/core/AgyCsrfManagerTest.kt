package ai.antigem.data.remote.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class AgyCsrfManagerTest {
    @After
    fun reset() = AgyCsrfManager.clearToken()

    @Test
    fun blankStatusDoesNotReplaceCachedToken() {
        AgyCsrfManager.setCachedToken("valid")
        AgyCsrfManager.setCachedToken("")
        AgyCsrfManager.setCachedToken(" ")
        assertEquals("valid", AgyCsrfManager.token)
    }

    @Test
    fun staleCleanupDoesNotClearNewToken() {
        AgyCsrfManager.setCachedToken("old")
        AgyCsrfManager.setCachedToken("new")
        AgyCsrfManager.clearIfCurrent("old")
        assertEquals("new", AgyCsrfManager.token)
        AgyCsrfManager.clearIfCurrent(String(charArrayOf('n', 'e', 'w')))
        assertEquals("", AgyCsrfManager.token)
    }
}
