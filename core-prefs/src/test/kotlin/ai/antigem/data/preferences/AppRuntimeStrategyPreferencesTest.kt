package ai.antigem.data.preferences

import ai.antigem.domain.AppRuntimeStrategy
import org.junit.Assert.assertEquals
import org.junit.Test

class AppRuntimeStrategyPreferencesTest {
    @Test fun defaultIsBalancedForFreshOrUnknownStorage() {
        assertEquals(AppRuntimeStrategy.BALANCED, decodeAppRuntimeStrategy(null))
        assertEquals(AppRuntimeStrategy.BALANCED, decodeAppRuntimeStrategy("unknown"))
    }

    @Test fun allPersistedStrategyIdsRoundTrip() {
        AppRuntimeStrategy.entries.forEach { mode ->
            assertEquals(mode, decodeAppRuntimeStrategy(mode.name))
        }
    }

    @Test fun recencyMovesOnlyTheUsedScopeToFrontAndDropsOldestWhenFull() {
        val prior = (1..MAX_RECENT_RUNTIMES).map { "scope-$it" }
        val moved = updateRecentRuntimeKeys(prior, "scope-16")
        assertEquals(listOf("scope-16") + prior.filterNot { it == "scope-16" }, moved)
        assertEquals(listOf("new") + prior.dropLast(1), updateRecentRuntimeKeys(prior, "new"))
    }
}
