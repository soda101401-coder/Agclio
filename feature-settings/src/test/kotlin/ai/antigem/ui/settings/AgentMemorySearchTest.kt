package ai.antigem.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentMemorySearchTest {
    @Test
    fun differentQueryStartsPendingAndRejectsLatePreviousResult() {
        val finishedA = AgentMemorySearch<List<String>>()
            .withInput("A").finish("A", Result.success(listOf("old row")))
        val pendingB = finishedA.withInput("B")
        assertTrue(pendingB.pending)
        assertNull(pendingB.response)
        assertSame(pendingB, pendingB.finish("A", Result.success(listOf("late row"))))
        val finishedB = pendingB.finish("B", Result.success(listOf("new row")))
        assertEquals(listOf("new row"), finishedB.response?.getOrNull())
        assertFalse(finishedB.pending)
    }

    @Test
    fun failedCurrentQueryIsNotThePreviousEmptyResult() {
        val problem = IllegalStateException("search failed")
        val emptyA = AgentMemorySearch<List<String>>()
            .withInput("A").finish("A", Result.success(emptyList()))
        val failedB = emptyA.withInput("B").finish("B", Result.failure(problem))
        assertSame(problem, failedB.response?.exceptionOrNull())
        assertNull(failedB.response?.getOrNull())
        assertFalse(failedB.pending)
        assertTrue(failedB.withInput("C").pending)
        assertNull(failedB.withInput("C").response)
    }

    @Test
    fun clearingImmediatelyDropsAnyResultAndIgnoresLateCompletion() {
        val finished = AgentMemorySearch<List<String>>()
            .withInput("A").finish("A", Result.success(listOf("old row")))
        val cleared = finished.withInput("  ")
        assertEquals("", cleared.query)
        assertNull(cleared.response)
        assertFalse(cleared.pending)
        assertSame(cleared, cleared.finish("A", Result.success(listOf("late row"))))
    }

    @Test
    fun equivalentWhitespaceEditsRetainTheCurrentQueryAndResult() {
        val finished = AgentMemorySearch<List<String>>()
            .withInput(" A ").finish("A", Result.success(emptyList()))
        val edited = finished.withInput("A ")
        assertEquals("A ", edited.input)
        assertEquals("A", edited.query)
        assertEquals(emptyList<String>(), edited.response?.getOrNull())
    }
}
