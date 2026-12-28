package com.agclio.data.session

import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class SessionHistoryCatalogTest {
    @Test fun providerFailureIsNotConfirmedEmpty() {
        val failure = SessionRuntimeJson.parseToJsonElement("""{"success":true,"profile":"default","sessions":[],"providerErrors":{"codex":{"status":503}}}""").jsonObject
        assertTrue(runCatching { decodeSessionCatalogResponse(failure,"default",ProviderId.CODEX) }.isFailure)
        assertTrue(runCatching { decodeSessionCatalogResponse(failure,"default",null) }.isFailure)
    }

    @Test fun successfulEmptyIsRealButMismatchedOwnerOrProviderIsNot() {
        val empty = SessionRuntimeJson.parseToJsonElement("""{"success":true,"profile":"default","sessions":[]}""").jsonObject
        assertTrue(decodeSessionCatalogResponse(empty,"default",ProviderId.CODEX).isEmpty())
        assertTrue(runCatching { decodeSessionCatalogResponse(empty,"other",ProviderId.CODEX) }.isFailure)
        val cross = SessionRuntimeJson.parseToJsonElement("""{"success":true,"profile":"default","sessions":[{"key":{"profile":"default","provider":"agy","conversationId":"x"},"title":"x"}]}""").jsonObject
        assertTrue(runCatching { decodeSessionCatalogResponse(cross,"default",ProviderId.CODEX) }.isFailure)
    }
}
