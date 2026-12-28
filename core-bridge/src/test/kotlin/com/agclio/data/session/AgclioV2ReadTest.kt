package com.agclio.data.session

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class AgclioV2ReadTest {
    @Test fun cancelledCloudReadClosesCallWhileResponseBodyStalls() = runBlocking {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val started = CountDownLatch(1)
            val closed = CountDownLatch(1)
            val peer = thread(isDaemon = true) {
                server.accept().use { socket ->
                    socket.soTimeout = 5000
                    val input = socket.getInputStream().bufferedReader()
                    while (!input.readLine().isNullOrEmpty()) { }
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\n{\"".toByteArray())
                        flush()
                    }
                    started.countDown()
                    if (runCatching { input.read() }.getOrNull() == -1) closed.countDown()
                }
            }
            val client = OkHttpClient.Builder().readTimeout(30, TimeUnit.SECONDS).build()
            val call = client.newCall(Request.Builder().url("http://127.0.0.1:${server.localPort}/").build())
            val read = async(Dispatchers.IO) { call.awaitBridgeRead() }
            assertTrue(started.await(3, TimeUnit.SECONDS))
            read.cancelAndJoin()
            assertTrue(call.isCanceled())
            assertTrue("Cancelling the UI read must close the stalled native HTTP call", closed.await(3, TimeUnit.SECONDS))
            peer.join(3000)
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }
}
