package ai.antigem.data.remote

import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.OpenCodeExtractionScope
import ai.antigem.data.local.SharedHttpClient
import ai.antigem.data.preferences.AuthPreferences
import okhttp3.OkHttpClient
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Application transport, independent of Agent instances and their lifecycle.
 * Short RPC clients share transport resources; long transfers and streams keep their own budgets. */
internal object BridgeHttpClient {
    private val transportDelegate = lazy {
        SharedHttpClient.root.newBuilder()
            .retryOnConnectionFailure(true)
            .build()
    }
    private val transport by transportDelegate

    fun evictIdleConnections() {
        if (transportDelegate.isInitialized()) {
            transportDelegate.value.connectionPool.evictAll()
        }
    }

    private val localClient: OkHttpClient by lazy { buildClient(publicOnly = true, remote = false) }
    private val remoteClient: OkHttpClient by lazy { buildClient(publicOnly = true, remote = true) }
    private val localAgentClient: OkHttpClient by lazy { buildClient(publicOnly = false, remote = false) }
    private val remoteAgentClient: OkHttpClient by lazy { buildClient(publicOnly = false, remote = true) }

    val client: OkHttpClient
        get() = if (AuthPreferences.isRemoteEndpoint()) remoteClient else localClient
    val agentClient: OkHttpClient
        get() = if (AuthPreferences.isRemoteEndpoint()) remoteAgentClient else localAgentClient

    private fun buildClient(publicOnly: Boolean, remote: Boolean): OkHttpClient = transport.newBuilder().apply {
        connectTimeout(if (remote) 12 else 5, TimeUnit.SECONDS)
        readTimeout(if (remote) 60 else 30, TimeUnit.SECONDS)
        writeTimeout(if (remote) 60 else 30, TimeUnit.SECONDS)
        if (publicOnly) {
            followRedirects(false)
            followSslRedirects(false)
        }
        addInterceptor { chain ->
            val request = chain.request()
            // Public calls must never send connection credentials to another origin.
            if (publicOnly && !AuthPreferences.isBridgeUrl(request.url.toString()))
                throw IOException("文件或工具服务所属连接已切换。")
            val extraction = request.tag(OpenCodeExtractionScope::class.java)
            extraction?.requireCurrent()
            RustPublicServices.route(request)?.let {
                extraction?.requireMemoryRoute(it)
                return@addInterceptor chain.proceed(it)
            }
            if (extraction != null)
                return@addInterceptor chain.proceed(extraction.authenticateUnroutedMemory(request))
            val authenticated = request.newBuilder()
                .header(AuthPreferences.currentFramedHeader, "true")
            AuthPreferences.edgeHeader()?.let { (name, value) -> authenticated.header(name, value) }
            chain.proceed(authenticated.build())
        }
    }.build()
}
