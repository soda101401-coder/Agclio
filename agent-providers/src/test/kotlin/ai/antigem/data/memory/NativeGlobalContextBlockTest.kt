package ai.antigem.data.memory

import ai.antigem.data.context.GlobalContext
import org.junit.Assert.*
import org.junit.Test

class NativeGlobalContextBlockTest {
    @Test fun nativeOnlyPreservesUserTextAndSupportsRevocation() {
        val user = "# Existing\r\nUser rules\r\n"
        val native = GlobalContext.Entry(title = "Native", text = "persistent", nativeOnly = true)
        val app = GlobalContext.Entry(title = "App", text = "app-only")
        val after = NativeGlobalContextBlock.render(user, listOf(native, app))
        assertTrue(after.startsWith(user))
        assertTrue(after.contains("persistent"))
        assertFalse(after.contains("app-only"))
        assertEquals(after, NativeGlobalContextBlock.render(after, listOf(native, app)))
        val revoked = NativeGlobalContextBlock.render(after, emptyList())
        assertNull(NativeGlobalContextBlock.block(revoked))
        assertTrue(revoked.startsWith(user))
    }
    @Test fun rejectsBrokenOrInjectedMarkers() {
        assertTrue(runCatching { NativeGlobalContextBlock.render(NativeGlobalContextBlock.START, emptyList()) }.isFailure)
        assertTrue(runCatching { NativeGlobalContextBlock.render("", listOf(GlobalContext.Entry(
            title = "", text = NativeGlobalContextBlock.END, nativeOnly = true))) }.isFailure)
    }
}
