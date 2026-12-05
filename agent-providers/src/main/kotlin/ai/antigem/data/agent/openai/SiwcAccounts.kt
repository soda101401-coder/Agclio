package ai.antigem.data.agent.openai

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import java.io.File
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class SiwcAccount(val id: String, val email: String?, val connected: Boolean, val planUsage: Boolean)
data class SiwcAccountState(val accounts: List<SiwcAccount>, val activeId: String?)

@Serializable
private data class SavedAccount(
    val id: String, val subject: String? = null, val email: String? = null,
    val accessToken: String? = null, val refreshToken: String? = null, val idToken: String? = null,
    val scopes: Set<String> = emptySet(), val expiresAt: Long = 0
) {
    val sharing get() = accessToken != null && "chatgpt.tokens.use.direct" in scopes && "resource.invoke" in scopes
    fun summary() = SiwcAccount(id, email, accessToken != null, sharing)
    override fun toString() = "SavedAccount(redacted)"
}

@Serializable
private data class SavedState(val hostId: String, val activeId: String? = null, val accounts: List<SavedAccount> = emptyList()) {
    fun replace(account: SavedAccount) = copy(accounts = accounts.filterNot { it.id == account.id } + account)
    fun summary() = SiwcAccountState(accounts.map { it.summary() }, activeId)
}

/** Android owns the renewable credential. Neither bridge HTTP nor terminal config can retrieve it. */
private class SiwcStorage(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "siwc-accounts.enc"))
    private val alias = "agclio-siwc-v1"
    private val aad = "Agclio SIWC v1".toByteArray()

    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = store.getKey(alias, null) as? SecretKey
        if (existing != null) return existing
        check(create && !file.baseFile.exists()) { "SIWC credential storage key unavailable" }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
        }.generateKey()
    }

    fun load(): SavedState {
        val bytes = try { file.readFully() } catch (missing: java.io.FileNotFoundException) {
            if (file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()) throw missing
            val state = SavedState("urn:uuid:" + UUID.randomUUID())
            save(state)
            return state
        }
        require(bytes.size in 29..(4 * 1024 * 1024) && bytes[0] == 1.toByte())
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, bytes.copyOfRange(1, 13)))
        cipher.updateAAD(aad)
        return Json.decodeFromString(cipher.doFinal(bytes.copyOfRange(13, bytes.size)).decodeToString())
    }

    fun save(state: SavedState) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(true))
        cipher.updateAAD(aad)
        check(cipher.iv.size == 12)
        val bytes = byteArrayOf(1) + cipher.iv + cipher.doFinal(Json.encodeToString(SavedState.serializer(), state).toByteArray())
        val stream = file.startWrite()
        try { stream.write(bytes); file.finishWrite(stream) }
        catch (error: Exception) { file.failWrite(stream); throw error }
    }
}

class SiwcAccounts private constructor(context: Context) {
    private val storage = SiwcStorage(context.applicationContext)
    private val lock = Mutex()
    private data class Running(val accountId: String, val source: EventSource, val stop: () -> Unit)
    private val running = ConcurrentHashMap<String, Running>()
    private val signingOut = ConcurrentHashMap.newKeySet<String>()

    suspend fun state(): SiwcAccountState = withContext(Dispatchers.IO) { lock.withLock { storage.load().summary() } }

    /** Pass a saved registration ID for reconnect; null starts a new registration. */
    suspend fun signIn(id: String? = null, openBrowser: (String) -> Unit): SiwcAccountState =
        signIn(id, false, openBrowser)

    suspend fun signIn(id: String?, requestConsent: Boolean, openBrowser: (String) -> Unit): SiwcAccountState =
        withContext(Dispatchers.IO) {
            lock.withLock {
                var state = storage.load()
                if (id != null && id in signingOut) throw SiwcException("sign_out_in_progress")
                val saved = id?.let { state.accounts.first { a -> a.id == it } }
                val client = saved?.id ?: SiwcProtocol.DYNAMIC_CLIENT
                val nonce = SiwcProtocol.randomValue()
                val verifier = SiwcProtocol.randomValue()
                val csrf = SiwcProtocol.randomValue()
                SiwcCallback().use { callback ->
                    val authorization = SiwcProtocol.authorize(client, state.hostId, callback.redirect, csrf, nonce, verifier, requestConsent)
                    withContext(Dispatchers.Main.immediate) { openBrowser(authorization) }
                    val grant = callback.await(csrf, client)
                    if (saved == null) {
                        check(state.accounts.none { it.id == grant.clientId }) { "Registration already exists" }
                        // Preserve the issued ID even if the code exchange fails; do not activate it yet.
                        state = state.replace(SavedAccount(grant.clientId))
                        storage.save(state)
                    }
                    val response = SiwcProtocol.token(mapOf("grant_type" to "authorization_code",
                        "client_id" to grant.clientId, "code" to grant.code, "code_verifier" to verifier,
                        "redirect_uri" to callback.redirect, "resource" to SiwcProtocol.RESOURCE))
                    val token = response.string("id_token") ?: throw SiwcException("invalid_id_token")
                    val identity = SiwcProtocol.validateIdentity(token, grant.clientId, nonce)
                    check(saved?.subject == null || saved.subject == identity.subject) { "Account identity changed" }
                    val profile = credentials(SavedAccount(grant.clientId, identity.subject, identity.email), response, token)
                    state = state.replace(profile).copy(activeId = profile.id)
                    storage.save(state)
                    state.summary()
                }
            }
        }

    suspend fun select(id: String): SiwcAccountState = withContext(Dispatchers.IO) {
        lock.withLock {
            val state = storage.load()
            require(state.accounts.any { it.id == id && it.subject != null })
            state.copy(activeId = id).also(storage::save).summary()
        }
    }

    /** Return false if remote revocation could not be confirmed. Local credentials are cleared regardless. */
    suspend fun signOut(id: String): Boolean = withContext(Dispatchers.IO + NonCancellable) {
        if (!signingOut.add(id)) throw SiwcException("sign_out_in_progress")
        try {
            // Gate new requests first, then drain the account's chat jobs before discarding its instance.
            SiwcDirectChat.stopAccount(id)
            lock.withLock {
                val state = storage.load()
                val account = state.accounts.first { it.id == id }
                running.values.filter { it.accountId == id }.forEach { it.stop(); it.source.cancel() }
                // Local sign-out must not depend on a remote revocation response or page lifetime.
                storage.save(state.replace(account.copy(accessToken = null, refreshToken = null, idToken = null,
                    scopes = emptySet(), expiresAt = 0)))
                account.refreshToken?.let { token ->
                    runCatching { SiwcProtocol.revoke(id, token) }.getOrDefault(false)
                } ?: true
            }
        } finally {
            signingOut.remove(id)
        }
    }

    private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun credentials(base: SavedAccount, data: JsonObject, idToken: String): SavedAccount {
        require(data.string("token_type").equals("Bearer", ignoreCase = true))
        val access = data.string("access_token")?.takeIf { it.isNotBlank() } ?: throw SiwcException("missing_access_token")
        val expires = (data["expires_in"] as? JsonPrimitive)?.longOrNull?.takeIf { it in 1..86400 }
            ?: throw SiwcException("invalid_token_expiry")
        val scope = data.string("scope")?.split(Regex("\\s+"))?.filter(String::isNotBlank)?.toSet()
            ?: base.scopes
        val refresh = data.string("refresh_token")?.takeIf { it.isNotBlank() } ?: base.refreshToken
        if ("offline_access" in scope) require(refresh != null) { "Missing refresh token" }
        return base.copy(accessToken = access, refreshToken = refresh, idToken = idToken,
            scopes = scope, expiresAt = System.currentTimeMillis() + expires * 1000)
    }

    /** Called only under the account lock; rotating refresh tokens are replaced atomically. */
    private fun valid(id: String): SavedAccount {
        if (id in signingOut) throw SiwcException("sign_out_in_progress")
        val state = storage.load()
        val profile = state.accounts.firstOrNull { it.id == id } ?: throw SiwcException("signed_out")
        if (profile.accessToken == null) throw SiwcException("reauthorization_required")
        if (!profile.sharing) throw SiwcException("plan_usage_not_enabled")
        if (profile.expiresAt > System.currentTimeMillis() + 60_000) return profile
        fun invalidate(): Nothing {
            // Keep the registered client and verified identity for reconnect, not unusable credentials.
            storage.save(state.replace(profile.copy(accessToken = null, refreshToken = null, idToken = null,
                scopes = emptySet(), expiresAt = 0)))
            throw SiwcException("reauthorization_required")
        }
        val refresh = profile.refreshToken ?: invalidate()
        val data = try {
            SiwcProtocol.token(mapOf("grant_type" to "refresh_token", "client_id" to id,
                "refresh_token" to refresh, "resource" to SiwcProtocol.RESOURCE))
        } catch (failure: SiwcException) {
            if (SiwcProtocol.terminalRefreshError(failure.code)) invalidate()
            throw failure
        }
        val idToken = data.string("id_token")
        if (idToken != null) require(SiwcProtocol.validateIdentity(idToken, id, null).subject == profile.subject)
        val updated = credentials(profile, data, idToken ?: checkNotNull(profile.idToken))
        storage.save(state.replace(updated))
        if (!updated.sharing) throw SiwcException("plan_usage_not_enabled")
        return updated
    }

    suspend fun models(id: String): List<SiwcModel> = withContext(Dispatchers.IO) {
        lock.withLock { SiwcProtocol.models(checkNotNull(valid(id).accessToken)) }
    }

    /** A rejected identity can be checked by renewal on the next explicit attempt; never replay inference. */
    internal suspend fun renewOnNextRequest(id: String) = withContext(Dispatchers.IO) {
        lock.withLock {
            val state = storage.load()
            val profile = state.accounts.firstOrNull { it.id == id } ?: return@withLock
            if (profile.sharing) storage.save(state.replace(profile.copy(expiresAt = 0)))
        }
    }

    /** Stateless cloud inference; caller supplies history and consumes raw Responses SSE events.
     *  Only response.completed counts as success. No automatic model calls or tool injection. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun stream(id: String, model: String, history: List<SiwcMessage>, instructions: String? = null,
        reasoning: SiwcReasoning? = null, toolNamespaces: List<JsonObject> = emptyList()): Flow<JsonObject> =
        callbackFlow {
            val streamId = UUID.randomUUID().toString()
            try {
                withContext(Dispatchers.IO) {
                    lock.withLock {
                        val token = checkNotNull(valid(id).accessToken)
                        val request = SiwcProtocol.responseRequest(token, model, history, instructions, reasoning, toolNamespaces)
                        EventSources.createFactory(SiwcProtocol.http).newEventSource(request, object : EventSourceListener() {
                            private var requestId: String? = null
                            override fun onOpen(eventSource: EventSource, response: Response) {
                                requestId = response.header("x-request-id")
                            }
                            override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
                                val event = runCatching { Json.parseToJsonElement(data) as? JsonObject }.getOrNull()
                                if (event == null) {
                                    close(SiwcException("invalid_stream_event"))
                                    eventSource.cancel()
                                    return
                                }
                                when (event.string("type") ?: type) {
                                    "response.completed" -> {
                                        trySendBlocking(event)
                                        close()
                                        eventSource.cancel()
                                    }
                                    "response.failed", "response.incomplete", "error" -> {
                                        close(SiwcProtocol.eventError(event, type, requestId))
                                        eventSource.cancel()
                                    }
                                    else -> if (trySendBlocking(event).isFailure) eventSource.cancel()
                                }
                            }
                            override fun onClosed(eventSource: EventSource) { close(SiwcException("stream_ended_without_completion")) }
                            override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                                close(SiwcProtocol.streamError(response))
                            }
                        }).also { running[streamId] = Running(id, it) { close(SiwcException("signed_out")) } }
                }
                }
                awaitClose { running.remove(streamId)?.source?.cancel() }
            } finally {
                // Cancellation can occur while withContext returns the newly registered EventSource.
                // Always release it, even before awaitClose is reached.
                running.remove(streamId)?.source?.cancel()
            }
        }

    /** Only a trusted, app-owned process launcher may consume this API. Never expose it on bridge RPC.
     *  A future managed Codex launcher must bind process/account lifetime and restart on expiry. */
    internal suspend fun <T> withCodexLaunch(id: String,
        start: (args: List<String>, environment: Map<String, String>, expiresAt: Long) -> T): T =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val profile = valid(id)
                start(SiwcProtocol.codexArgs, mapOf("ACCESS_TOKEN" to checkNotNull(profile.accessToken)), profile.expiresAt)
            }
        }

    companion object {
        const val USAGE_URL = "https://chatgpt.com/settings/usage"
        @Volatile private var instance: SiwcAccounts? = null
        fun get(context: Context): SiwcAccounts = instance ?: synchronized(this) {
            instance ?: SiwcAccounts(context).also { instance = it }
        }
    }
}
