package ai.antigem.data.preferences

import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SshConnectionSettingsTest {
    @Test
    fun defaultsMatchExistingPreferenceReaders() {
        val settings = AuthPreferences.decodeSshSettings(emptyPreferences())
        assertEquals("127.0.0.1", settings.host)
        assertEquals(8022, settings.port)
        assertEquals("root", settings.user)
        assertEquals("root", settings.password)
        assertFalse(settings.useSshTerminal)
    }

    @Test
    fun savedTargetPreservesValuesAndRedactsPassword() {
        val settings = AuthPreferences.decodeSshSettings(preferencesOf(
            AuthPreferences.TERMUX_SSH_HOST to " host ",
            AuthPreferences.TERMUX_SSH_PORT to "2222",
            AuthPreferences.TERMUX_SSH_USER to " user ",
            AuthPreferences.TERMUX_SSH_PASS to "test-secret",
            AuthPreferences.USE_SSH_TERMINAL to true
        ))
        assertEquals(" host ", settings.host)
        assertEquals(2222, settings.port)
        assertEquals(" user ", settings.user)
        assertEquals("test-secret", settings.password)
        assertTrue(settings.useSshTerminal)
        assertFalse(settings.toString().contains("test-secret"))
    }

    @Test
    fun invalidPortAndBlankPasswordRetainExistingSemantics() {
        val settings = AuthPreferences.decodeSshSettings(preferencesOf(
            AuthPreferences.TERMUX_SSH_PORT to "invalid",
            AuthPreferences.TERMUX_SSH_PASS to ""
        ))
        assertEquals(8022, settings.port)
        assertEquals("", settings.password)
    }
}
