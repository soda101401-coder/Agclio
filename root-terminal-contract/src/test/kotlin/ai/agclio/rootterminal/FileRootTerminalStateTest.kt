package ai.agclio.rootterminal

import ai.agclio.rootterminal.RootTerminalLifecycle.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

class FileRootTerminalStateTest {
    @get:Rule val temporary = TemporaryFolder()
    private val reg = Registration(UUID.randomUUID(), UUID.randomUUID())
    private fun directory() = temporary.newFolder().toPath().toRealPath()

    @Test fun persistCompareAndSetAcrossReopenAndRejectStaleGeneration() {
        val dir = directory()
        val first = FileRootTerminalState(dir)
        assertNull(first.load(reg))
        assertTrue(first.provision(reg))
        val idle = requireNotNull(first.load(reg))
        val receipt = Receipt(reg, UUID.randomUUID(), 29, 123, UUID.randomUUID())
        val pending = Snapshot(reg, UUID.randomUUID(), State.Stopping(UUID.randomUUID(), receipt))
        assertTrue(first.compareAndSet(idle, pending))
        val reopened = FileRootTerminalState(dir)
        assertEquals(pending, reopened.load(reg))
        assertFalse(reopened.compareAndSet(idle, pending))
        val stale = reg.copy(generation = UUID.randomUUID())
        assertNull(reopened.load(stale))
        assertFalse(reopened.provision(stale))
        assertFalse(reopened.compareAndSet(pending, pending.copy(registration = stale, revision = UUID.randomUUID())))
        assertEquals(pending, reopened.load(reg))
    }

    @Test fun malformedOrSymlinkStateIsNeverProvisionedIdle() {
        val dir = directory()
        val store = FileRootTerminalState(dir)
        val leaf = dir.resolve("${reg.instance}.state")
        Files.write(leaf, byteArrayOf(1))
        assertNull(store.load(reg))
        assertFalse(store.provision(reg))
        Files.delete(leaf)
        val other = dir.resolve("other")
        Files.write(other, byteArrayOf(2))
        Files.createSymbolicLink(leaf, other)
        assertNull(store.load(reg))
        assertFalse(store.provision(reg))
        assertArrayEquals(byteArrayOf(2), Files.readAllBytes(other))
        Files.createSymbolicLink(dir.resolve("${reg.instance}.owner.lock"), other)
        assertTrue(runCatching { store.acquire(reg) }.isFailure)
    }

    @Test fun ownerAndDataLocksCanNestButSecondCoordinatorCannotAcquireOwner() {
        val dir = directory()
        val first = FileRootTerminalState(dir)
        val second = FileRootTerminalState(dir)
        requireNotNull(first.acquire(reg)).use {
            assertNull(second.acquire(reg.copy(generation = UUID.randomUUID())))
            assertTrue(first.provision(reg))
        }
        requireNotNull(second.acquire(reg)).close()
    }

    @Test fun closingAnOldHandleTwiceCannotReleaseTheNewOwnersLock() {
        val store = FileRootTerminalState(directory())
        val old = requireNotNull(store.acquire(reg))
        old.close()
        requireNotNull(store.acquire(reg)).use {
            old.close()
            assertNull(store.acquire(reg))
        }
    }

    @Test fun ownerLockExcludesOtherProcessAcrossGenerations() {
        val dir = directory()
        val store = FileRootTerminalState(dir)
        val jvm = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        fun child(): String {
            val p = ProcessBuilder(jvm, "-cp", System.getProperty("java.class.path"),
                FileRootTerminalStateTest::class.java.name, dir.toString(),
                reg.instance.toString(), UUID.randomUUID().toString()).start()
            assertTrue(p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(0, p.exitValue())
            return p.inputStream.bufferedReader().readText().trim()
        }
        requireNotNull(store.acquire(reg)).use { assertEquals("locked", child()) }
        assertEquals("acquired", child())
    }

    companion object {
        @JvmStatic fun main(args: Array<String>) {
            val store = FileRootTerminalState(Path.of(args[0]))
            val reg = Registration(UUID.fromString(args[1]), UUID.fromString(args[2]))
            println(store.acquire(reg)?.use { "acquired" } ?: "locked")
        }
    }
}
