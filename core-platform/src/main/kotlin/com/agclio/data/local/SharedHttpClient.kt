package com.agclio.data.local

import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Process-wide root [OkHttpClient] with no interceptors or custom configuration.
 * All feature and service clients should derive from [root] via [OkHttpClient.newBuilder]
 * so they share a single [okhttp3.Dispatcher] and [okhttp3.ConnectionPool].
 *
 * Loopback clients share a short-lived pool. Retrying a write is not safe by default.
 */
object SharedHttpClient {
    val root: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .socketFactory(LocalBridgeSocketFactory)
            .build()
    }

    val loopbackConnectionPool: ConnectionPool = ConnectionPool(8, 15, TimeUnit.SECONDS)
}
