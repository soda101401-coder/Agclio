package com.agclio.domain.model

import org.junit.Assert.*
import org.junit.Test

class NativeModelLabelsTest {
    @Test fun futureNativeCatalogUsesExactIdentityAndNameWithoutStaticMapping() {
        val future = AiModel("MODEL_PLACEHOLDER_M9999", "Future Native Model (Medium)", key = "future-model")
        assertEquals("Future Native Model (Medium)", resolveNativeCatalogDisplayName(future.id, listOf(future), AgentKind.AGY))
        assertEquals("Future Native Model (Medium)", resolveNativeCatalogDisplayName(future.key, listOf(future), AgentKind.AGY))
        assertEquals("MODEL_PLACEHOLDER_M9999", future.id)
    }

    @Test fun missingNameUsesPublicKeyButNeverOpaqueIdentity() {
        val model = AiModel("MODEL_PLACEHOLDER_M9999", "MODEL_PLACEHOLDER_M9999", key = "future-model")
        assertEquals("future-model", model.nativeCatalogDisplayName(AgentKind.AGY))
        assertNull(model.copy(key = "").nativeCatalogDisplayName(AgentKind.AGY))
        assertNull(resolveNativeCatalogDisplayName(model.id, emptyList(), AgentKind.AGY))
    }

    @Test fun ambiguousKeysNeverGuessAndExactIdWins() {
        val a = AiModel("a", "Model A", key = "alias")
        val b = AiModel("b", "Model B", key = "alias")
        assertNull(resolveNativeCatalogDisplayName("alias", listOf(a, b), AgentKind.AGY))
        assertEquals("Model A", resolveNativeCatalogDisplayName("a", listOf(a, b.copy(key = "a")), AgentKind.AGY))
    }
}
