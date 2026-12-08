package ai.antigem.data.local

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class RuntimeBindingInventoryTest {
    private class Host(var exited: Boolean = false)
    private class Binding(val host: Host, val id: String, var terminal: Boolean = false)
    private fun inventory() = RuntimeBindingInventory<Binding, RuntimeBindingSlot<Binding>, Host>(
        { RuntimeBindingSlot<Binding>() }, Binding::host, Host::exited, Binding::id, Binding::terminal,
    )

    @Test
    fun retirementKeepsCurrentOtherHostAndRecoveryIgnoresTerminatedBindings() = runBlocking {
        val inventory = inventory()
        val retired = Host()
        val exited = Host(exited = true)
        val live = Host()
        inventory.instance("a").binding = Binding(retired, "a")
        inventory.instance("b").binding = Binding(exited, "b")
        inventory.instance("c").binding = Binding(live, "c")
        inventory.instance("d").binding = Binding(retired, "d", terminal = true)
        assertEquals(setOf("a"), inventory.recoveryRuntimeIds(retired))
        assertEquals(setOf("a", "b", "c"), inventory.recoveryRuntimeIds(null))
        inventory.retireHostBindings(retired)
        assertNull(inventory["a"]!!.binding)
        assertNull(inventory["b"]!!.binding)
        assertNotNull(inventory["c"]!!.binding)
        assertNull(inventory["d"]!!.binding)
        assertEquals(3L, inventory.bindingRevision.value)
    }

    @Test
    fun stopAllClearsOnlyCapturedBindingsOfTheStoppedHost() = runBlocking {
        val inventory = inventory()
        val host = Host()
        val other = Host()
        val replacement = Binding(host, "a")
        inventory.instance("a").binding = Binding(host, "a")
        inventory.instance("b").binding = Binding(host, "b")
        val foreign = Binding(other, "c")
        inventory.instance("c").binding = foreign
        inventory.stopAll({ true }, { host }) {
            assertSame(host, it)
            inventory.instance("a").binding = replacement
        }
        assertSame(replacement, inventory["a"]!!.binding)
        assertNull(inventory["b"]!!.binding)
        assertSame(foreign, inventory["c"]!!.binding)
        assertEquals(1L, inventory.bindingRevision.value)
    }

    @Test
    fun stopRechecksDisableConditionAndKeepsOtherRuntime() = runBlocking {
        val inventory = inventory()
        val host = Host()
        val slot = inventory.instance("a")
        slot.binding = Binding(host, "a")
        inventory.instance("b").binding = Binding(host, "b")
        var disabled = true
        slot.lock.lock()
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            inventory.stopAll({ disabled }, { host }) { error("agent was re-enabled") }
        }
        disabled = false
        slot.lock.unlock()
        job.join()
        assertNotNull(slot.binding)
        inventory.stopOne("a", { false }, { host }) { error("should not stop") }
        assertNotNull(slot.binding)
        inventory.stopOne("a", { true }, { host }) { assertSame(host, it) }
        assertNull(slot.binding)
        assertNotNull(inventory["b"]!!.binding)
    }

    @Test
    fun nativeFailureDoesNotClearOwnerProjection() = runBlocking {
        val inventory = inventory()
        val host = Host()
        val binding = Binding(host, "a")
        val slot = inventory.instance("a")
        inventory.setBinding(slot, binding)
        inventory.invalidateOwner(slot, Host())
        assertSame(binding, slot.binding)
        val failure = runCatching {
            inventory.stopAll({ true }, { host }) { error("native cleanup failed") }
        }
        assertTrue(failure.isFailure)
        assertSame(binding, slot.binding)
        assertEquals(1L, inventory.bindingRevision.value)
        inventory.invalidateOwner(slot, host)
        assertNull(slot.binding)
        assertEquals(2L, inventory.bindingRevision.value)
    }
}
