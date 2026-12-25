package ai.antigem.data.session

import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.SharedHttpClient
import ai.antigem.data.local.hasSharedBridgeCapability
import ai.antigem.data.local.routeSharedBridge
import ai.antigem.data.local.sharedBridgeScope
import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Scoped read/confirm transport. Never executes gh or owns native delivery. */
class GitHubCiRepairClient(context: Context) {
    companion object {
        const val CAPABILITY = "github-ci-picker-v1"
        private val pendingLock = Any()
        private val remoteProcess = java.util.UUID.randomUUID().toString()
        private val http = SharedHttpClient.root.newBuilder()
            .retryOnConnectionFailure(false).followRedirects(false)
            .readTimeout(240, TimeUnit.SECONDS).build()
        private val media = "application/json".toMediaType()
    }
    private val app = context.applicationContext
    val scope = RustPublicServices.sharedBridgeScope()
    val profile = AgentPersistentStorage.activeProfile(app)
    private val endpoint = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
    private val localRuntime = if (AuthPreferences.isRemoteEndpoint()) null else
        ai.antigem.data.local.RuntimeEnvironments.current(app).id
    val isRemote = AuthPreferences.isRemoteEndpoint()
    private val physicalScope = localRuntime?.let { RustPublicServices.gitConnectionScope(it) } ?: remoteProcess
    fun current() = scope == RustPublicServices.sharedBridgeScope() &&
        profile == AgentPersistentStorage.activeProfile(app) &&
        endpoint == AuthPreferences.currentBridgeHttpUrl.trimEnd('/') &&
        isRemote == AuthPreferences.isRemoteEndpoint() &&
        (isRemote || (localRuntime == ai.antigem.data.local.RuntimeEnvironments.current(app).id &&
            localRuntime?.let { RustPublicServices.gitConnectionScope(it) } == physicalScope))
    fun capable() = current() && RustPublicServices.hasSharedBridgeCapability(CAPABILITY)
    fun accepts(summary: SessionSummary, cwd: String) =
        summary.key.profile == profile && !summary.canonicalMeta.archived &&
            summary.canonicalMeta.cwd == cwd &&
            (isRemote || summary.canonicalMeta.runtimeId == localRuntime)
    class Rejected(val outcome: String?, message: String) : IOException(message)
    private suspend fun call(path: String, body: JSONObject?, query: Map<String, String> = emptyMap()): JSONObject =
        withContext(Dispatchers.IO) {
            check(capable()) { "GitHub CI repair connection or capability changed" }
            val url = (endpoint + path).toHttpUrl().newBuilder()
            query.forEach { (key, value) -> url.addQueryParameter(key, value) }
            val request = Request.Builder().url(url.build())
                .header(AgclioSessionClient.PROFILE_HEADER, profile)
                .apply { if (body != null) post(body.toString().toRequestBody(media)) else get() }.build()
            val routed = RustPublicServices.routeSharedBridge(request, scope, CAPABILITY)
            check(current()) { "GitHub CI repair connection changed before dispatch" }
            http.newCall(routed).execute().use { response ->
                val raw = response.body?.string().orEmpty()
                val value = runCatching { JSONObject(raw) }.getOrNull()
                if (!response.isSuccessful || value?.optBoolean("success") != true) {
                    throw Rejected(value?.optString("outcome")?.takeIf(String::isNotBlank),
                        value?.optString("error")?.takeIf(String::isNotBlank) ?: "HTTP ${response.code}")
                }
                check(current()) { "GitHub CI repair connection changed after dispatch" }
                value
            }
        }
    suspend fun sessions(): List<SessionSummary> {
        val value = call("/api/v2/sessions", null, mapOf("profile" to profile, "wake" to "false", "refresh" to "false"))
        val array = value.getJSONArray("sessions")
        return (0 until array.length()).map { index ->
            SessionRuntimeJson.decodeFromString(SessionSummary.serializer(), array.getJSONObject(index).toString())
        }
    }
    fun selection(session: SessionSummary, repo: String, pr: Long) = JSONObject()
        .put("profile", profile).put("provider", session.key.provider.wire)
        .put("conversationId", session.key.conversationId)
        .put("runtimeId", session.canonicalMeta.runtimeId ?: JSONObject.NULL)
        .put("repository", repo.trim()).put("pullRequest", pr)
    suspend fun checks(selection: JSONObject) = call("/api/v2/github/ci/checks", selection)
    suspend fun preview(selection: JSONObject) = call("/api/v2/github/ci/preview", selection)
    suspend fun confirm(body: JSONObject) = call("/api/v2/github/ci/confirm", body)
    suspend fun recover(body: JSONObject): JSONObject {
        check(RustPublicServices.hasSharedBridgeCapability("turn-receipt-query-v1")) { "Receipt query unsupported" }
        val selection = body.getJSONObject("request")
        val query = mutableMapOf("profile" to profile)
        if (!selection.isNull("runtimeId")) query["runtimeId"] = selection.getString("runtimeId")
        val send = JSONObject().put("command", "send")
            .put("provider", selection.getString("provider")).put("conversationId", selection.getString("conversationId"))
            .put("input", body.getString("reviewedPrompt")).put("params", JSONObject())
            .put("clientTxnId", body.getString("clientTxnId"))
        return call("/api/v2/sessions/receipt", send, query)
    }
    // Only an explicitly confirmed user intent is retained in app-private state.
    // Pending means uncertain, never automatic resend after process death.
    private val pending = app.getSharedPreferences("github_ci_repair_pending_v1", Context.MODE_PRIVATE)
    fun pending(): JSONObject? = synchronized(pendingLock) { pending.getString("intent", null)?.let(::JSONObject) }
    fun matchesPending(saved: JSONObject, cwd: String) = current() && saved.optString("scope") == scope &&
        saved.optString("endpoint") == endpoint && saved.optString("physicalScope") == physicalScope &&
        saved.optString("cwd") == cwd && saved.optJSONObject("body")?.optJSONObject("request")?.optString("profile") == profile
    fun save(body: JSONObject, cwd: String, rejected: Boolean = false) = synchronized(pendingLock) {
        check(current()) { "Repair target changed" }
        val prior = pending()
        if (prior != null) {
            check(matchesPending(prior,cwd) && prior.getJSONObject("body").getString("clientTxnId") == body.getString("clientTxnId")) {
                "Another repair intent remains unresolved"
            }
            check(rejected || prior.optBoolean("rejected")) { "Unconfirmed repair must use receipt lookup" }
        }
        check(pending.edit().putString("intent",
            JSONObject().put("scope",scope).put("endpoint",endpoint).put("physicalScope",physicalScope)
                .put("cwd",cwd).put("body",body).put("rejected",rejected).toString()).commit())
    }
    fun clear(body: JSONObject) = synchronized(pendingLock) {
        check(pending()?.getJSONObject("body")?.getString("clientTxnId") == body.getString("clientTxnId"))
        check(pending.edit().remove("intent").commit())
    }
}
