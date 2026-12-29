package com.agclio.data.adb

import org.junit.Assert.*
import org.junit.Test

class DisplayAudioMuteLedgerTest {
    private val owner = Any()
    private val app = DisplayAudioTarget("com.example.target", 10123)

    private class Fake {
        var modes = DisplayAudioModes(DisplayAudioMode.ALLOW, null, DisplayAudioMode.ALLOW)
        var readFails = false
        var failWrites = false
        var failReadAfterWrite = false
        val writes = mutableListOf<Triple<DisplayAudioTarget, DisplayAudioScope, DisplayAudioMode>>()
        val ledger = DisplayAudioMuteLedger(
            read = { if (readFails) null else modes },
            write = { target, scope, value ->
                writes += Triple(target, scope, value)
                if (!failWrites) {
                    modes = if (scope == DisplayAudioScope.PACKAGE) modes.copy(packageMode = value)
                        else modes.copy(uidMode = value.takeUnless { it == modes.platformDefault })
                }
                if (failReadAfterWrite) readFails = true
            },
        )
    }

    @Test fun shellParserSeparatesBothModesAndUsesObservedDefault() {
        assertEquals(DisplayAudioModes(DisplayAudioMode.DEFAULT, DisplayAudioMode.FOREGROUND, DisplayAudioMode.ALLOW),
            parseDisplayAudioModes("Uid mode: PLAY_AUDIO: foreground\nPLAY_AUDIO: default; time=+1s ago", DisplayAudioMode.ALLOW))
        assertEquals(DisplayAudioModes(null, null, DisplayAudioMode.ALLOW),
            parseDisplayAudioModes("No operations.\nDefault mode: allow", null))
        assertNull(parseDisplayAudioModes("Error: permission denied", DisplayAudioMode.ALLOW))
        assertNull(parseDisplayAudioModes("PLAY_AUDIO: mode=99", DisplayAudioMode.ALLOW))
        assertNull(parseDisplayAudioModes("PLAY_AUDIO: allow\nPLAY_AUDIO: ignore", DisplayAudioMode.ALLOW))
        assertNull(parseDisplayAudioModes("No operations.", null))
        assertNull(parseDisplayAudioModes("No operations.\\nallow", null))
    }

    @Test fun packageOriginalDefaultModeIsRestoredExactlyWithoutWritingUid() {
        val f = Fake()
        f.modes = DisplayAudioModes(DisplayAudioMode.DEFAULT, null, DisplayAudioMode.ALLOW)
        assertTrue(f.ledger.mute(owner, app, null))
        f.ledger.restoreOwner(owner)
        assertEquals(DisplayAudioMode.DEFAULT, f.modes.packageMode)
        assertEquals(listOf(Triple(app, DisplayAudioScope.PACKAGE, DisplayAudioMode.IGNORE),
            Triple(app, DisplayAudioScope.PACKAGE, DisplayAudioMode.DEFAULT)), f.writes)
        assertEquals(0, f.ledger.pendingCount)
    }

    @Test fun explicitUidModeWinsAndPackageIsNeverOverwritten() {
        val f = Fake()
        f.modes = DisplayAudioModes(DisplayAudioMode.DEFAULT, DisplayAudioMode.FOREGROUND, DisplayAudioMode.ALLOW)
        assertTrue(f.ledger.mute(owner, app, null))
        f.ledger.restoreAll()
        assertEquals(DisplayAudioMode.DEFAULT, f.modes.packageMode)
        assertEquals(DisplayAudioMode.FOREGROUND, f.modes.uidMode)
        assertEquals(listOf(DisplayAudioScope.UID, DisplayAudioScope.UID), f.writes.map { it.second })
    }

    @Test fun existingIgnoreAndDenyAreNotOwnedOrTouched() {
        for (existing in listOf(DisplayAudioMode.IGNORE, DisplayAudioMode.DENY)) {
            val f = Fake()
            f.modes = DisplayAudioModes(existing, null, DisplayAudioMode.ALLOW)
            assertTrue(f.ledger.mute(owner, app, null))
            f.ledger.restoreAll()
            assertTrue(f.writes.isEmpty())
        }
    }

    @Test fun concurrentUserModeChangeIsNotRolledBack() {
        val f = Fake()
        assertTrue(f.ledger.mute(owner, app, null))
        f.modes = f.modes.copy(packageMode = DisplayAudioMode.FOREGROUND)
        f.ledger.restoreAll()
        assertEquals(DisplayAudioMode.FOREGROUND, f.modes.packageMode)
        assertEquals(1, f.writes.size)
        assertEquals(0, f.ledger.pendingCount)
    }

    @Test fun failedRestoreKeepsOriginalForRetryAndNeverOverwritesItOnNewOwner() {
        val f = Fake()
        f.modes = DisplayAudioModes(DisplayAudioMode.DEFAULT, null, DisplayAudioMode.ALLOW)
        assertTrue(f.ledger.mute(owner, app, null))
        f.failWrites = true
        f.ledger.restoreOwner(owner)
        assertEquals(1, f.ledger.pendingCount)
        assertFalse(f.ledger.mute(Any(), app, null))
        f.failWrites = false
        f.ledger.restoreAll()
        assertEquals(DisplayAudioMode.DEFAULT, f.modes.packageMode)
        assertEquals(0, f.ledger.pendingCount)
    }

    @Test fun unknownAfterWriteKeepsPendingReceiptAndUnknownBeforeWriteDoesNotMutate() {
        val f = Fake()
        f.readFails = true
        assertFalse(f.ledger.mute(owner, app, null))
        assertTrue(f.writes.isEmpty())
        f.readFails = false
        f.failReadAfterWrite = true
        assertFalse(f.ledger.mute(owner, app, null))
        assertEquals(1, f.ledger.pendingCount)
        f.failReadAfterWrite = false
        f.readFails = false
        f.ledger.restoreAll()
        assertEquals(DisplayAudioMode.ALLOW, f.modes.packageMode)
        assertEquals(0, f.ledger.pendingCount)
    }

    @Test fun foregroundSameUidNeverGetsMutedAndExistingUidLeaseCanBeRestored() {
        val f = Fake()
        f.modes = DisplayAudioModes(DisplayAudioMode.ALLOW, DisplayAudioMode.FOREGROUND, DisplayAudioMode.ALLOW)
        assertFalse(f.ledger.mute(owner, app, app.uid))
        assertTrue(f.writes.isEmpty())
        assertTrue(f.ledger.mute(owner, app, null))
        f.ledger.restoreForeground("com.example.sibling", app.uid)
        assertEquals(DisplayAudioMode.FOREGROUND, f.modes.uidMode)
        assertEquals(0, f.ledger.pendingCount)
    }
    @Test fun crashJournalIsWrittenBeforeMutationAndRecoveredByNewLedger() {
        val target = DisplayAudioTarget("com.example.target", 10123, 456L)
        var modes = DisplayAudioModes(DisplayAudioMode.DEFAULT, null, DisplayAudioMode.ALLOW)
        var journal = emptyList<DisplayAudioRecord>()
        var failCommit = true
        var failRestore = false
        fun ledger() = DisplayAudioMuteLedger(
            read = { modes },
            write = { _, _, value -> if (value == DisplayAudioMode.IGNORE || !failRestore) {
                assertTrue(journal.isNotEmpty())
                modes = modes.copy(packageMode = value)
            } },
            persist = { if (failCommit) false else { journal = it; true } },
        )
        assertFalse(ledger().mute(owner, target, null))
        assertEquals(DisplayAudioMode.DEFAULT, modes.packageMode)
        failCommit = false
        assertTrue(ledger().mute(owner, target, null))
        assertEquals(DisplayAudioMode.IGNORE, modes.packageMode)
        val persisted = DisplayAudioRecord.decode(DisplayAudioRecord.encode(journal))!!
        failRestore = true
        ledger().recover(persisted)
        assertEquals(persisted, journal)
        failRestore = false
        ledger().recover(persisted)
        assertEquals(DisplayAudioMode.DEFAULT, modes.packageMode)
        assertTrue(journal.isEmpty())
    }

    @Test fun crashRecoveryDoesNotUndoExternalModeOrReplacedInstall() {
        val target = DisplayAudioTarget("com.example.target", 10123, 456L)
        val record = DisplayAudioRecord(target, DisplayAudioScope.PACKAGE, DisplayAudioMode.ALLOW)
        var writes = 0
        val ledger = DisplayAudioMuteLedger(
            read = { DisplayAudioModes(DisplayAudioMode.FOREGROUND, null, DisplayAudioMode.ALLOW) },
            write = { _, _, _ -> writes++ },
        )
        ledger.recover(listOf(record))
        assertEquals(0, writes)
        assertEquals(0, ledger.pendingCount)
        val replaced = DisplayAudioMuteLedger(read = { null }, write = { _, _, _ -> writes++ })
        replaced.recover(listOf(record))
        assertEquals(0, writes)
        assertEquals(1, replaced.pendingCount)
        val confirmedReplacement = DisplayAudioMuteLedger(read = { null }, write = { _, _, _ -> writes++ }, replaced = { true })
        confirmedReplacement.recover(listOf(record))
        assertEquals(0, confirmedReplacement.pendingCount)
        assertEquals(0, writes)
        assertNull(DisplayAudioRecord.decode("com.example.target\t10123\t0\tPACKAGE\tALLOW"))
    }
    @Test fun modeChangedWhilePersistingNeverGetsOverwritten() {
        var current = DisplayAudioMode.ALLOW
        var writes = 0
        val ledger = DisplayAudioMuteLedger(
            read = { DisplayAudioModes(current, null, DisplayAudioMode.ALLOW) },
            write = { _, _, _ -> writes++ },
            persist = { current = DisplayAudioMode.FOREGROUND; true },
        )
        assertFalse(ledger.mute(owner, app, null))
        assertEquals(DisplayAudioMode.FOREGROUND, current)
        assertEquals(0, writes)
    }
}
