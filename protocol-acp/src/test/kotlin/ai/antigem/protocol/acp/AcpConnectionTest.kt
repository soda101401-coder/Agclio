package ai.antigem.protocol.acp

import java.io.EOFException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AcpConnectionTest {
    @Test
    fun retainsExtensionsAndRoutesResponsesById() = runBlocking {
        val process = shell("""
            read -r first
            read -r second
            printf '%s\n' '{"jsonrpc":"2.0","method":"session/update","params":{"_meta":{"custom":true}}}'
            printf '%s\n' '{"jsonrpc":"2.0","id":2,"result":{"sequence":2}}'
            printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"sequence":1}}'
        """)
        val notifications = mutableListOf<JsonObject>()
        AcpConnection(process, { notifications.add(it) }, { error("Unexpected permission request") }, {}).use {
            val first = async(start = CoroutineStart.UNDISPATCHED) {
                it.request("first", JsonObject(emptyMap()), 5_000)
            }
            val second = async { it.request("second", JsonObject(emptyMap()), 5_000) }
            val results = listOf(first.await(), second.await())
            assertEquals(listOf(JsonPrimitive(1), JsonPrimitive(2)), results.map { result ->
                (result as JsonObject)["sequence"]
            })
            assertEquals(
                JsonObject(mapOf("custom" to JsonPrimitive(true))),
                (notifications.single()["params"] as JsonObject)["_meta"],
            )
        }
    }

    @Test
    fun processExitFailsPendingRequest() = runBlocking {
        val process = shell("read -r request; exit 3")
        AcpConnection(process, {}, { error("Unexpected permission request") }, {}).use {
            val result = runCatching { it.request("initialize", JsonObject(emptyMap()), 5_000) }
            assertTrue(result.exceptionOrNull() is EOFException)
        }
    }

    @Test
    fun permissionRequestDoesNotBlockNotificationsAndPreservesStringId() = runBlocking {
        val process = shell("""
            read -r prompt
            printf '%s\n' '{"jsonrpc":"2.0","id":"permission-1","method":"session/request_permission","params":{"sessionId":"s"}}'
            printf '%s\n' '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s"}}'
            read -r decision
            case "${'$'}decision" in
                *'"id":"permission-1"'*'"optionId":"allow"'*) printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"stopReason":"end_turn"}}' ;;
            esac
        """)
        val update = kotlinx.coroutines.CompletableDeferred<Unit>()
        val decision = kotlinx.serialization.json.Json.parseToJsonElement("""{"outcome":{"outcome":"selected","optionId":"allow"}}""") as JsonObject
        AcpConnection(process, { update.complete(Unit) }, {
            update.await()
            decision
        }, {}).use {
            val result = it.request("session/prompt", JsonObject(emptyMap()), 5_000) as JsonObject
            assertEquals(JsonPrimitive("end_turn"), result["stopReason"])
        }
    }

    @Test
    fun deadlineClosesUnresponsiveConnection() = runBlocking {
        val process = shell("read -r first; read -r second")
        AcpConnection(process, {}, { error("Unexpected permission request") }, {}).use {
            val result = runCatching { it.request("initialize", JsonObject(emptyMap()), 100) }
            assertTrue(result.exceptionOrNull() is java.io.IOException)
            assertTrue(!it.isOpen)
        }
    }

    @Test
    fun agentCanWithdrawPermissionRequestWithoutBlockingPrompt() = runBlocking {
        val process = shell("""
            read -r prompt
            printf '%s\n' '{"jsonrpc":"2.0","id":"approval","method":"session/request_permission","params":{}}'
            printf '%s\n' '{"jsonrpc":"2.0","method":"${'$'}/cancel_request","params":{"requestId":"approval"}}'
            read -r response
            case "${'$'}response" in
                *'"id":"approval"'*'"code":-32800'*) printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"stopReason":"cancelled"}}' ;;
            esac
        """)
        AcpConnection(process, {}, { kotlinx.coroutines.awaitCancellation() }, {}).use {
            val result = it.request("session/prompt", JsonObject(emptyMap()), 5_000) as JsonObject
            assertEquals(JsonPrimitive("cancelled"), result["stopReason"])
        }
    }

    private fun shell(script: String): Process = ProcessBuilder("sh", "-c", script.trimIndent()).start()
}
