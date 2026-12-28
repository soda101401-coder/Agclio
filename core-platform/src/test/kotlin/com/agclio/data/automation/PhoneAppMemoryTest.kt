package com.agclio.data.automation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class PhoneAppMemoryTest {
    @Test
    fun saveListDeduplicateAndEvictPastLimit() {
        val dir = Files.createTempDirectory("phone-app-notes-test").toFile()
        try {
            var now = 1_000L
            val store = PhoneAppNoteStore(dir, { "8.0.54" }, { now += 10; now })
            val n1 = store.save("com.tencent.mm", "  Top search -> contact -> send  ")
            val dup = store.save("com.tencent.mm", "Top search -> contact -> send")
            assertEquals(n1.id, dup.id)
            assertEquals(1, store.notes("com.tencent.mm").size)

            repeat(PhoneAppNoteStore.MAX_NOTES + 2) { idx ->
                store.save("com.tencent.mm", "Step rule $idx")
            }
            val notes = store.notes("com.tencent.mm")
            assertEquals(PhoneAppNoteStore.MAX_NOTES, notes.size)
            assertFalse(notes.any { it.text == "Top search -> contact -> send" })

            // Reload from disk with a fresh store instance.
            val reloaded = PhoneAppNoteStore(dir, { "8.0.55" })
            val block = reloaded.injectBlock("com.tencent.mm", turnKey = "turn-1")
            assertNotNull(block)
            assertTrue(block!!.contains("[App notes: com.tencent.mm v8.0.55]"))
            assertTrue(block.contains("(v8.0.54)"))
            // Same turn does not duplicate unless forced.
            assertNull(reloaded.injectBlock("com.tencent.mm", turnKey = "turn-1", force = false))
            assertNotNull(reloaded.injectBlock("com.tencent.mm", turnKey = "turn-1", force = true))

            val firstId = reloaded.notes("com.tencent.mm").first().id
            assertTrue(reloaded.delete("com.tencent.mm", firstId))
            assertFalse(reloaded.delete("com.tencent.mm", firstId))
            assertTrue(reloaded.listSummary(null).contains("com.tencent.mm"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
