package ai.antigem.data.session

import org.junit.Assert.*
import org.junit.Test

class ComparisonInputTest {
    @Test fun explicitArgumentsAreNotShellCommands() {
        assertEquals(listOf("cargo", "test", "--", "one case", ";", "echo"), ComparisonInput.argv("cargo test -- \"one case\" ; echo"))
        assertEquals(listOf("python", "file name.py", ""), ComparisonInput.argv("python file\\ name.py ''"))
        assertNull(ComparisonInput.argv("cargo 'test"))
        assertNull(ComparisonInput.argv(" "))
        assertNull(ComparisonInput.argv("cargo\nls"))
    }

    @Test fun unknownOrAcceptedDispatchIsNeverReplayed() {
        assertFalse(ComparisonInput.mayDispatch("unconfirmed", true, true, true, true))
        assertFalse(ComparisonInput.mayDispatch("reserved", true, true, true, true))
        assertFalse(ComparisonInput.mayDispatch("accepted", true, true, true, true))
        assertFalse(ComparisonInput.mayDispatch("notSent", true, true, false, false))
        assertTrue(ComparisonInput.mayDispatch("notSent", true, true, false, true))
        assertFalse(ComparisonInput.mayDispatch("notSent", true, false, true, true))
    }
}
