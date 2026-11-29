package ai.antigem.data.agent.acp

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgyAcpPromptChainTest {
    @Test
    fun oldPromptCannotEndRunAndSuccessiveUserSteersStayNative() = runBlocking {
        withTimeout(5_000) {
            val replies = List(3) { CompletableDeferred<JsonObject>() }
            val ready = Channel<Boolean>(Channel.UNLIMITED)
            val sent = Channel<Int>(Channel.UNLIMITED)
            val superseded = mutableListOf<JsonObject>()
            fun content(index: Int) = JsonArray(listOf(JsonPrimitive(index)))
            fun response(index: Int) = JsonObject(mapOf("sequence" to JsonPrimitive(index)))
            val chain = AgyAcpPromptChain(
                scope = this,
                send = { payload, dispatched ->
                    val index = (payload.single() as JsonPrimitive).content.toInt()
                    dispatched()
                    sent.send(index)
                    replies[index].await()
                },
                onReady = { ready.trySend(it) },
                onSuperseded = { superseded += it.getOrThrow() },
            )
            suspend fun awaitReady() {
                while (!ready.receive()) Unit
            }
            assertTrue(chain.start(content(0)))
            val run = async { chain.awaitFinal() }
            assertEquals(0, sent.receive())
            awaitReady()
            assertTrue(chain.start(content(1)))
            assertFalse(chain.start(content(2)))
            assertEquals(1, sent.receive())
            replies[0].complete(response(0))
            awaitReady()
            assertFalse(run.isCompleted)
            assertTrue(chain.start(content(2)))
            assertEquals(2, sent.receive())
            replies[1].complete(response(1))
            awaitReady()
            assertFalse(run.isCompleted)
            replies[2].complete(response(2))
            assertEquals(response(2), run.await())
            assertEquals(listOf(response(0), response(1)), superseded)
            assertFalse(chain.canSteer)
            assertFalse(chain.start(content(0)))
        }
    }
}
