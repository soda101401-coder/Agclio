package ai.antigem.data.local

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ProviderInventoryReceiptTest {
    @Test fun exactReceiptNameMatchesRustAndDistinguishesOwners() {
        val acp = ProviderInventoryReceipt.receiptName("acp", "default", "app:linux:debian")
        assertEquals("cf3dac33790e75dc904d0c0bd5f9ca20129a60d3597915a597ae2311c81846a6.json", acp)
        assertNotEquals(acp, ProviderInventoryReceipt.receiptName("acp", "work", "app:linux:debian"))
        assertNotEquals(acp, ProviderInventoryReceipt.receiptName("acp", "default", "app:linux:ubuntu"))
        assertNotEquals(acp, ProviderInventoryReceipt.receiptName("codex", "default", "app:linux:debian"))
        assertNotEquals(acp, ProviderInventoryReceipt.receiptName("acp", null, "app:linux:debian"))
    }

    @Test fun redirectedReceiptDirectoryNeverWritesThroughSymlink() {
        val home = Files.createTempDirectory("inventory-scope-")
        val outside = Files.createTempDirectory("inventory-outside-")
        try {
            Files.createSymbolicLink(home.resolve("provider-inventory-v1"), outside)
            assertThrows(IllegalStateException::class.java) {
                ProviderInventoryReceipt.publish(home.toRealPath(), "acp", "default", "app:linux:debian")
            }
            Files.list(outside).use { assertEquals(0L, it.count()) }
        } finally {
            Files.deleteIfExists(home.resolve("provider-inventory-v1"))
            Files.deleteIfExists(home)
            Files.deleteIfExists(outside)
        }
    }
}
