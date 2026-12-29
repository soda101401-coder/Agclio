package com.agclio.data.preferences

import org.junit.Assert.*
import org.junit.Test

class AuthHostSecretMigrationTest {
    private val keys = arrayOf("key", "passphrase")

    @Test fun migrationKeepsExactPairIncludingWhitespace() {
        val original = mapOf("key" to "line1\nline2\n", "passphrase" to "  keep spaces  ")
        assertEquals("line1\nline2\n" to "  keep spaces  ", migrationPair(keys, original, null, false))
        assertEquals("line1\nline2\n" to "  keep spaces  ", migrationPair(keys, original, "line1\nline2\n" to "  keep spaces  ", true))
    }

    @Test fun unreadableOrConflictingEncryptedRecordDoesNotAuthorizeScrubbingLegacy() {
        val old = mapOf("key" to "old", "passphrase" to "old pass")
        assertNull(migrationPair(keys, old, null, true))
        assertNull(migrationPair(keys, old, "new key" to "new pass", true))
        assertNull(migrationPair(keys, emptyMap(), null, false))
    }
}
