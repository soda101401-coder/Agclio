package ai.antigem.data.remote

import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.preferences.AuthPreferences
import okhttp3.OkHttpClient
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Application transport, independent of Agent instances and their lifecycle.
 * Short RPC clients share transport resources; long transfers and streams keep their own budgets. */
internal object BridgeHttpClient {
    private val transport by lazy {
        OkHttpClient.Builder()
            .connectTimeout(if (AuthPreferences.isRemoteEndpoint()) 12 else 5, TimeUnit.SECONDS)
            .readTimeout(if (AuthPreferences.isRemoteEndpoint()) 60 else 30, TimeUnit.SECONDS)
            .writeTimeout(if (AuthPreferences.isRemoteEndpoint()) 60 else 30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    val client: OkHttpClient by lazy { buildClient(publicOnly = true) }
    val agentClient: OkHttpClient by lazy { buildClient(publicOnly = false) }

    private fun buildClient(publicOnly: Boolean): OkHttpClient = transport.newBuilder().apply {
        if (publicOnly) {
            followRedirects(false)
            followSslRedirects(false)
        }
        addInterceptor { chain ->
            val request = chain.request()
            // Public calls must never send connection credentials to another origin.
            if (publicOnly && !AuthPreferences.isBridgeUrl(request.url.toString()))
                throw IOException("文件或工具服务所属连接已切换。")
            RustPublicServices.route(request)?.let { return@addInterceptor chain.proceed(it) }
            val authenticated = request.newBuilder()
                .header(AuthPreferences.currentFramedHeader, "true")
            AuthPreferences.edgeHeader()?.let { (name, value) -> authenticated.header(name, value) }
            chain.proceed(authenticated.build())
        }
    }.build()
}
