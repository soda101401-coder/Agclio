package com.agclio.data.session

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.LinkedBlockingQueue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class TeamDotMemoryDispatchTest {
    @Test fun onlyOneActualOwnerCanConsumePrivateIntent() {
        val key = SessionKey("profile", ProviderId.CODEX, "session")
        val intent = buildJsonObject { put("txn", "user") }
        var current = true
        val dispatch = TeamDotMemoryDispatch(key, intent) { current }
        assertNull(dispatch.take(key.copy(profile = "other")))
        assertNull(dispatch.take(key.copy(conversationId = "other")))
        current = false
        assertNull(dispatch.take(key))
        current = true
        assertEquals(intent, dispatch.take(key))
        assertNull(dispatch.take(key))
    }
    @Test fun ordinaryTeamAndForeignOwnerDoNotCarryPrivateIntent() = runBlocking {
        val seen = LinkedBlockingQueue<JsonObject>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/local/team/control/dispatch") { exchange ->
            seen.add(Json.parseToJsonElement(exchange.requestBody.bufferedReader().readText()).jsonObject)
            val reply = """{"success":true,"result":{"accepted":true}}""".toByteArray()
            exchange.sendResponseHeaders(200, reply.size.toLong())
            exchange.responseBody.use { it.write(reply) }
        }
        server.start()
        try {
            val client = TeamDispatchClient({ "http://127.0.0.1:${server.address.port}" })
            val key = SessionKey("profile", ProviderId.CODEX, "session")
            // Recall-only policy and original private query must travel on the exact
            // one-shot dispatch, not as pre-expanded memory or a group prompt.
            val intent = buildJsonObject {
                put("txn", "user")
                put("runtimeId", "runtime")
                put("userText", "private")
                put("recall", buildJsonObject {
                    put("namespace", "dot")
                    put("profile", "profile")
                    put("project", "")
                    put("query", "private")
                    put("limit", 3)
                    put("append", false)
                    put("policyRevision", "revision")
                })
            }
            client.dispatchSend(key, "runtime", JsonPrimitive("public")).getOrThrow()
            assertFalse(seen.take().containsKey("dot_memory"))
            withContext(TeamDotMemoryDispatch(key, intent) { true }) {
                client.dispatchSend(key.copy(conversationId = "other"), "runtime", JsonPrimitive("other")).getOrThrow()
                assertFalse(seen.take().containsKey("dot_memory"))
                client.dispatchSend(key, "runtime", JsonPrimitive("private")).getOrThrow()
                assertEquals(intent, seen.take()["dot_memory"])
                client.dispatchSend(key, "runtime", JsonPrimitive("again")).getOrThrow()
                assertFalse(seen.take().containsKey("dot_memory"))
            }
        } finally { server.stop(0) }
    }
}
