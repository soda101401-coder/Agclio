package ai.antigem.data.agent.dsh

import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.session.AgclioSessionClient
import ai.antigem.data.session.ProviderId
import ai.antigem.data.session.SessionKey
import ai.antigem.protocol.dsh.DshProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

/** Android's selected custom DSH endpoint. Rust owns credentials, HTTP and WebSocket. */
class DshRemoteChatRoute(
    val preferences: DshPreferences,
    private val profile: () -> String,
) {
    private data class Endpoint(val base: String, val authority: String)
    private data class Bound(val endpoint: Endpoint, val profile: String, val host: String?, val instance: String)
    private val mutex = Mutex()
    private val revision = AtomicLong()
    @Volatile private var binding: Bound? = null
    private val _connected = MutableStateFlow(false)
    val connected = _connected.asStateFlow()

    // Never send a dsh launch token or authority cookie through an unrelated
    // remote Agclio Bridge, even if global connection changes while suspending.
    private val connector = AgclioSessionClient(
        baseUrlProvider = { "http://127.0.0.1" },
        requestAuthorizer = { request ->
            RustPublicServices.route(request) ?: throw IOException("本机 Rust Bridge 不可用")
        },
    )

    fun configured(): Boolean = !AuthPreferences.isRemoteEndpoint() && preferences.remoteBaseUrl.value.isNotBlank()
    private fun extractAuthority(baseUrl: String): String {
        val uri = java.net.URI(baseUrl)
        val host = uri.host ?: throw IllegalArgumentException("Invalid baseUrl: $baseUrl")
        return if (uri.port > 0) "$host:${uri.port}" else host
    }

    private fun endpoint(): Endpoint? {
        val base = preferences.remoteBaseUrl.value.trim().trimEnd('/').takeIf(String::isNotBlank) ?: return null
        val authority = preferences.remoteHostHeader.value.takeIf(String::isNotBlank)
            ?: runCatching { extractAuthority(base) }.getOrNull() ?: return null
        return Endpoint(base, authority)
    }

    fun instance(): String? {
        if (!configured()) return null
        val current = binding ?: return null
        return current.instance.takeIf {
            current.endpoint == endpoint() && current.profile == profile() &&
                current.host == LocalServerManager.rustHostConnection().generation
        }
    }

    fun identity(): Pair<String, String?>? {
        if (!configured()) return null
        val target = endpoint()
        val base = runCatching {
            val uri = java.net.URI(target?.base ?: error("missing endpoint"))
            val port = uri.port.takeIf { it > 0 } ?: if (uri.scheme.equals("https", true)) 443 else 80
            "${uri.scheme.lowercase()}://${uri.host.lowercase()}:${port}${uri.rawPath.orEmpty().trimEnd('/')}"
        }.getOrElse { target?.base.orEmpty() }
        return "dsh-direct:$base\n${target?.authority.orEmpty()}" to instance()
    }

    suspend fun disconnect() {
        val id = instance()
        val storage = profile()
        invalidate()
        if (id != null) connector.nativeAction(SessionKey(storage, ProviderId.DSH, "settings"), "disconnect_remote",
            extraHeaders = mapOf(AgclioSessionClient.INSTANCE_ID_HEADER to id))
            .onFailure { if (it is CancellationException) throw it }
    }

    private fun sameBase(first: String?, second: String): Boolean = runCatching {
        val a = java.net.URI(first ?: return false)
        val b = java.net.URI(second)
        fun port(uri: java.net.URI) = uri.port.takeIf { it > 0 } ?: if (uri.scheme.equals("https", true)) 443 else 80
        a.scheme.equals(b.scheme, true) && a.host != null && a.host.equals(b.host, true) &&
            port(a) == port(b) && a.rawPath.orEmpty().trimEnd('/') == b.rawPath.orEmpty().trimEnd('/') &&
            a.rawQuery == null && a.rawFragment == null && a.rawUserInfo == null
    }.getOrDefault(false)

    fun invalidate() {
        revision.incrementAndGet()
        binding = null
        _connected.value = false
    }

    /** Explicit connect from the existing server settings screen. Rust exchanges the
     * launch token (if supplied); Android commits only the confirmed, token-free endpoint. */
    suspend fun connectExplicit(
        baseUrlOrLaunchUrl: String,
        hostHeader: String?,
        stillRequested: () -> Boolean,
        commit: suspend (() -> Unit) -> Boolean,
    ) = mutex.withLock {
        check(!AuthPreferences.isRemoteEndpoint()) { "直接远程 DSH 需要本机 Rust Bridge" }
        val input = parseDshRemoteConnectInput(baseUrlOrLaunchUrl, hostHeader)
        val target = Endpoint(input.baseUrl, input.authority)
        val storage = profile()
        val previous = endpoint()
        val request = revision.get()
        val initialHost = LocalServerManager.rustHostConnection().generation
        var dispatchedHost: String? = null
        fun current() = stillRequested() && !AuthPreferences.isRemoteEndpoint() &&
            profile() == storage && revision.get() == request && endpoint() == previous
        fun mayDispatch(): Boolean {
            val host = LocalServerManager.rustHostConnection().generation ?: return false
            if (!current() || (initialHost != null && initialHost != host) ||
                (dispatchedHost != null && dispatchedHost != host)) return false
            dispatchedHost = host
            return true
        }
        suspend fun establish(cookie: String?): JsonElement = connector.nativeAction(
            SessionKey(storage, ProviderId.DSH, "settings"), "connect_remote",
            buildJsonObject {
                put("dshBaseUrl", input.baseUrl)
                put("hostHeader", input.authority)
                input.token?.let { put("token", it) }
                cookie?.let { put("cookie", it) }
            },
            mayDispatch = ::mayDispatch,
        ).getOrThrow()
        val reply = try {
            establish(null)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // A launch token must never be replayed or replaced with an unrelated credential.
            if (input.token != null || !current()) throw IOException("远程 DSH 连接失败，请检查地址和凭据")
            val old = preferences.loadRemoteCookie(target.base, target.authority, storage)
                ?.takeIf { it.name == DshProtocol.expectedCookieName(target.authority) }
                ?: throw IOException("远程 DSH 连接失败，请检查地址和凭据")
            try {
                establish(old.header)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                throw IOException("远程 DSH 连接失败，请检查地址和凭据")
            }
        }
        val body = reply as? JsonObject ?: throw IOException("DSH 连接回执无效")
        val instanceId = (body["instanceId"] as? JsonPrimitive)?.contentOrNull
            ?.takeIf(String::isNotBlank) ?: throw IOException("DSH 连接回执缺少原生归属")
        val returnedBase = (body["baseUrl"] as? JsonPrimitive)?.contentOrNull
        if ((body["authority"] as? JsonPrimitive)?.contentOrNull != target.authority ||
            !sameBase(returnedBase, target.base)) throw IOException("DSH 连接回执地址已变化")
        val canonical = Endpoint(checkNotNull(returnedBase).trimEnd('/'), target.authority)
        if (!commit {
                check(current() && dispatchedHost != null &&
                    dispatchedHost == LocalServerManager.rustHostConnection().generation) { "DSH 远程连接已切换" }
                preferences.setRemoteEndpoint(canonical.base, canonical.authority)
                binding = Bound(canonical, storage, dispatchedHost, instanceId)
                _connected.value = true
            }) throw IOException("DSH 远程连接已切换")
    }

    suspend fun ensure(retireLegacyConnection: Boolean = true): String = mutex.withLock {
        if (!configured()) throw IOException("DSH 远程连接已切换")
        instance()?.let { return@withLock it }
        val target = endpoint()?.takeIf { configured() }
            ?: throw IOException("DSH 远程连接已切换")
        val storage = profile()
        val request = revision.get()
        fun current() = configured() && target == endpoint() && storage == profile() && request == revision.get()
        suspend fun establish(cookie: String?): JsonElement = connector.nativeAction(
            SessionKey(storage, ProviderId.DSH, "settings"), "connect_remote",
            buildJsonObject {
                put("dshBaseUrl", target.base)
                put("hostHeader", target.authority)
                cookie?.let { put("cookie", it) }
            },
        ).getOrThrow()

        val reply = try {
            // The Rust vault owns current credentials. A previously saved
            // authority cookie is only used for first migration of this exact endpoint.
            try {
                establish(null)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (!current()) throw failure
                val old = preferences.loadRemoteCookie(target.base, target.authority, storage)
                    ?.takeIf { it.name == DshProtocol.expectedCookieName(target.authority) }
                    ?: throw failure
                establish(old.header)
            }
        } catch (failure: Exception) {
            if (current()) _connected.value = false
            throw failure
        }
        if (!current()) throw IOException("DSH 远程连接已切换")
        val body = reply as? JsonObject ?: throw IOException("DSH 连接回执无效")
        val instanceId = (body["instanceId"] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
            ?: throw IOException("DSH 连接回执缺少原生归属")
        if ((body["authority"] as? JsonPrimitive)?.contentOrNull != target.authority ||
            !sameBase((body["baseUrl"] as? JsonPrimitive)?.contentOrNull, target.base)) {
            throw IOException("DSH 连接回执地址已变化")
        }
        val canonicalBase = body["baseUrl"]!!.jsonPrimitive.content
        val canonical = Endpoint(canonicalBase.trimEnd('/'), target.authority)
        if (canonical != target) preferences.setRemoteEndpoint(canonical.base, canonical.authority)
        binding = Bound(canonical, storage, LocalServerManager.rustHostConnection().generation, instanceId)
        _connected.value = true
        instanceId
    }
}

/** Token stays in request memory; only baseUrl and authority are eligible for persistence. */
internal class DshRemoteConnectInput internal constructor(
    val baseUrl: String,
    val authority: String,
    val token: String?,
)

internal fun parseDshRemoteConnectInput(text: String, hostHeader: String?): DshRemoteConnectInput {
    val parsed = DshProtocol.parseLaunchUrl(text)
    val uri = runCatching { java.net.URI(parsed?.baseUrl ?: text.trim().trimEnd('/')) }.getOrNull()
    require(uri != null && uri.scheme?.lowercase() in setOf("http", "https") &&
        !uri.host.isNullOrBlank() && uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null) {
        "无效的 DSH 远程地址"
    }
    val host = checkNotNull(uri.host)
    val defaultAuthority = if (uri.port > 0) "$host:${uri.port}" else host
    val authority = hostHeader?.trim()?.takeIf(String::isNotEmpty) ?: parsed?.authority ?: defaultAuthority
    require(!authority.contains('@') && !authority.any(Char::isWhitespace)) { "无效的 DSH Host" }
    return DshRemoteConnectInput(uri.toString().trimEnd('/'), authority, parsed?.token)
}
