package ai.antigem.data.remote.services

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class AgyStreamCancellationTest {
    @Test
    fun cancellationClosesIdleCallBeforeServerFinishes() = runBlocking {
        val release = CountDownLatch(1)
        val executor = Executors.newCachedThreadPool()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = executor
        server.createContext("/") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            exchange.sendResponseHeaders(200, 0)
            try {
                exchange.responseBody.write(AgyGrpcWebJson.encodeFrame("""{"done":true}""".toByteArray()))
                exchange.responseBody.flush()
                release.await(10, TimeUnit.SECONDS)
            } finally {
                exchange.close()
            }
        }
        server.start()
        val client = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).build()
        val call = client.newCall(AgyGrpcWebJson.buildRequest(
            "http://127.0.0.1:${server.address.port}", "SubscribeToMcpServerStates", JSONObject()
        ))
        val received = CompletableDeferred<Unit>()
        val collector = launch {
            channelFlow {
                AgyGrpcWebJson.stream(call, "SubscribeToMcpServerStates", {}) { send(it) }
            }.flowOn(Dispatchers.IO).collect {
                received.complete(Unit)
            }
        }
        try {
            withTimeout(3_000) { received.await() }
            collector.cancel()
            val stopped = withTimeoutOrNull(1_000) { collector.join(); true } == true
            assertTrue("collector hung while server held stream open", stopped)
            assertTrue("cancelled collector must cancel its OkHttp call", call.isCanceled())
        } finally {
            release.countDown()
            call.cancel()
            collector.cancelAndJoin()
            server.stop(0)
            executor.shutdownNow()
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdownNow()
        }
    }
}
