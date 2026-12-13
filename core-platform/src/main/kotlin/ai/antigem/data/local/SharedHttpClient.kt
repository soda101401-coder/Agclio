package ai.antigem.data.local

import okhttp3.OkHttpClient

/**
 * Process-wide root [OkHttpClient] with no interceptors or custom configuration.
 * All feature and service clients should derive from [root] via [OkHttpClient.newBuilder]
 * so they share a single [okhttp3.Dispatcher] and [okhttp3.ConnectionPool].
 */
object SharedHttpClient {
    val root: OkHttpClient by lazy { OkHttpClient() }
}
