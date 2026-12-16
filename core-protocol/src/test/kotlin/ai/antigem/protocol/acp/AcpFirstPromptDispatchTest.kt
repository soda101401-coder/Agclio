package ai.antigem.protocol.acp

import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.*
import org.junit.Test

class AcpFirstPromptDispatchTest {
    @Test fun confirmedWriteIsReportedEvenIfCallerCancelsDuringTheWrite() = runBlocking {
        val writes = AtomicInteger()
        val receipts = AtomicInteger()
        lateinit var prompt: Job
        testConnection {
            writes.incrementAndGet()
            prompt.cancel()
        }.use { connection ->
            prompt = launch(start = CoroutineStart.LAZY) {
                connection.request("session/prompt", JsonObject(emptyMap()), timeoutMillis = null,
                    onDispatched = { receipts.incrementAndGet() }, beforeWrite = {})
            }
            prompt.start()
            withTimeout(5_000) { prompt.join() }
            assertEquals(1, writes.get())
            assertEquals(1, receipts.get())
        }
    }

    @Test fun cancellationAtTheWriteGateDoesNotTouchTransport() = runBlocking {
        val writes = AtomicInteger()
        val receipts = AtomicInteger()
        testConnection { writes.incrementAndGet() }.use { connection ->
            val result = runCatching {
                connection.request("session/prompt", JsonObject(emptyMap()), timeoutMillis = null,
                    onDispatched = { receipts.incrementAndGet() },
                    beforeWrite = { throw CancellationException("origin changed") })
            }
            assertTrue(result.exceptionOrNull() is CancellationException)
            assertEquals(0, writes.get())
            assertEquals(0, receipts.get())
            assertTrue(connection.isOpen)
        }
    }

    @Test fun aFailedSendIsNotReportedAsWritten() = runBlocking {
        val receipts = AtomicInteger()
        testConnection { throw IOException("write failed") }.use { connection ->
            val result = runCatching {
                connection.request("session/prompt", JsonObject(emptyMap()), timeoutMillis = null,
                    onDispatched = { receipts.incrementAndGet() }, beforeWrite = {})
            }
            assertTrue(result.exceptionOrNull() is IOException)
            assertEquals(0, receipts.get())
        }
    }

    private fun testConnection(write: (String) -> Unit): AcpConnection {
        val transport = object : AcpConnection.Transport {
            override val isOpen = true
            override fun send(message: String) = write(message)
            override suspend fun receive(onMessage: suspend (String) -> Unit, onDiagnostic: (String) -> Unit): String? =
                awaitCancellation()
            override fun close(force: Boolean) = Unit
        }
        return AcpConnection(transport, onNotification = {}, onPermission = { error("not expected") }, onDiagnostic = {})
    }
}
