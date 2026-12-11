package ai.antigem.data.agent

import ai.antigem.data.local.LocalCliJobs
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AgyBridgeService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.serialization.Serializable

/** Shared wire snapshot for CLI jobs; the component service owns the actual task. */
@Serializable
data class AgentCliJob(
    val kind: String = "",
    val running: Boolean = false,
    val exit_code: Int? = null,
    val log: String = "",
    val runtime_id: String? = null,
    val id: String? = null
)

@Serializable
data class AgentCliJobResponse(val success: Boolean = false, val job: AgentCliJob? = null, val error: String? = null)

private val componentClient by lazy {
    AgyBridgeService.instance.fastClient.newBuilder().apply {
        // A job's credentials are captured with its connection, not read
        // again by the global Bridge interceptor after a server switch.
        interceptors().clear()
        retryOnConnectionFailure(false)
        connectTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
        readTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
        writeTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
    }.build()
}
private val componentWatchClient by lazy {
    componentClient.newBuilder().readTimeout(30, java.util.concurrent.TimeUnit.SECONDS).build()
}

/** Shared remote CLI install/update entry used by Claude, Codex, and OpenCode bridge clients. */
internal suspend fun startRemoteAgentCliJob(
    agent: String,
    displayName: String,
    action: String,
    managedRemote: Boolean,
    managedComponent: Boolean,
    legacyStart: suspend () -> AgentCliJob,
): Result<AgentCliJob> = runCatching {
    require(action in setOf("install", "update")) { "Invalid CLI action" }
    check(AuthPreferences.isRemoteEndpoint()) { "Local CLI jobs belong to APP components" }
    if (managedRemote) {
        check(managedComponent) { "自定义 $displayName 路径由服务器管理员更新。" }
        return@runCatching checkNotNull(remoteComponentJob(agent, action)) { "服务器未返回组件任务。" }
    }
    legacyStart()
}.onFailure { if (it is CancellationException) throw it }

/** Shared remote CLI job status poll used by Claude, Codex, and OpenCode bridge clients. */
internal suspend fun pollRemoteAgentCliJob(
    agent: String,
    managedRemote: Boolean,
    managedComponent: Boolean,
    completedNotice: String,
    legacyPoll: suspend () -> AgentCliJob?,
): Result<AgentCliJob?> = runCatching {
    check(AuthPreferences.isRemoteEndpoint()) { "Local CLI jobs belong to APP components" }
    if (managedRemote) {
        if (!managedComponent) return@runCatching null
        return@runCatching remoteComponentJob(agent)?.let { job ->
            if (!job.running && job.exit_code == 0) job.copy(log = job.log + completedNotice) else job
        }
    }
    legacyPoll()
}.onFailure { if (it is CancellationException) throw it }

/** Native remote component service owns jobs; adapt its snapshot to the existing Agent UI. */
internal suspend fun remoteComponentJob(agent: String, action: String? = null,
    expectedId: String? = null, expectedEndpoint: String? = null,
    expectedHeader: String? = null, expectedEdge: Pair<String, String>? = null): AgentCliJob? =
    withContext(Dispatchers.IO) {
        require(agent in setOf("codex", "claude", "opencode", "agy"))
        require(action == null || action in setOf("install", "update"))
        check(AuthPreferences.isRemoteEndpoint())
        val endpoint = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
        check(expectedEndpoint == null || endpoint == expectedEndpoint) { "远程组件任务所属连接已切换" }
        val header = AuthPreferences.currentFramedHeader
        check(expectedHeader == null || header == expectedHeader) { "远程组件任务所属连接已切换" }
        val base = "$endpoint/api/components"
        val request = if (action == null) {
            val url = "$base/jobs/$agent".toHttpUrl().newBuilder().apply {
                if (expectedId != null) {
                    addQueryParameter("wait_ms", "20000")
                    addQueryParameter("id", expectedId)
                }
            }.build()
            Request.Builder().url(url).get().build()
        } else {
            val body = JSONObject().put("tool", agent).put("action", action).toString()
            Request.Builder().url("$base/install")
                .post(body.toRequestBody("application/json".toMediaType())).build()
        }
        val edge = AuthPreferences.edgeHeader()
        check(expectedId == null || edge == expectedEdge) { "远程组件任务所属连接已切换" }
        val http = if (expectedId == null) componentClient else componentWatchClient
        val call = http.newCall(request.newBuilder().apply {
            header(header, "true")
            edge?.let { (name, value) -> header(name, value) }
        }.build())
        coroutineScope {
            val cancelWatch = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { call.cancel() }
            }
            try {
                call.execute().use { response ->
                    check(AuthPreferences.isRemoteEndpoint() && endpoint == AuthPreferences.currentBridgeHttpUrl.trimEnd('/') &&
                        header == AuthPreferences.currentFramedHeader && edge == AuthPreferences.edgeHeader()) {
                        "远程组件任务所属连接已切换"
                    }
                    val payload = JSONObject(response.body?.string().orEmpty())
                    check(response.isSuccessful && payload.optBoolean("success")) {
                        payload.optString("error").ifBlank { "HTTP ${response.code}" }
                    }
                    val job = payload.optJSONObject("job") ?: return@use null
                    check(job.optString("tool") == agent) { "组件任务身份不匹配。" }
                    if (expectedId != null && job.optString("id") != expectedId) return@use null
                    val exit = if (job.isNull("exitCode")) null else job.getInt("exitCode")
                    AgentCliJob(kind = job.getString("action"), running = job.getBoolean("running"),
                        exit_code = exit, log = job.optString("log"), id = job.optString("id").takeIf { it.isNotBlank() })
                }
            } finally { cancelWatch.cancel() }
        }
    }

/** Read publisher metadata on the selected server; never start a component job. */
suspend fun remoteLatestCliVersion(agent: String): String = withContext(Dispatchers.IO) {
    require(agent in setOf("codex", "claude", "opencode", "agy"))
    check(AuthPreferences.isRemoteEndpoint())
    val endpoint = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
    val header = AuthPreferences.currentFramedHeader
    val edge = AuthPreferences.edgeHeader()
    val url = "$endpoint/api/components/latest".toHttpUrl().newBuilder().addQueryParameter("tool", agent).build()
    val call = componentWatchClient.newCall(Request.Builder().url(url).header(header, "true").apply {
        edge?.let { (name, value) -> header(name, value) }
    }.get().build())
    coroutineScope {
        val cancelWatch = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { call.cancel() }
        }
        try {
            call.execute().use { response ->
                check(AuthPreferences.isRemoteEndpoint() && endpoint == AuthPreferences.currentBridgeHttpUrl.trimEnd('/') &&
                    header == AuthPreferences.currentFramedHeader && edge == AuthPreferences.edgeHeader()) { "远程连接已切换" }
                check(response.code != 404) { "远程组件服务不支持独立更新检查，请更新服务器组件服务。" }
                val rawBody = response.body?.string().orEmpty()
                val payload = runCatching { JSONObject(rawBody) }.getOrNull()
                check(response.isSuccessful && payload != null && payload.optBoolean("success") && payload.optString("tool") == agent) {
                    payload?.optString("error")?.takeIf { it.isNotBlank() }
                        ?: if (!response.isSuccessful) "HTTP ${response.code}" else "远程组件服务返回格式异常"
                }
                (payload.opt("version") as? String)?.takeIf { it.isNotBlank() } ?: error("发布源未返回版本")
            }
        } finally { cancelWatch.cancel() }
    }
}

/** Observe task completion for the selected environment; only remote jobs need a UI projection. */
internal class AgentCliJobObserver(
    private val scope: CoroutineScope,
    private val agent: String,
    private val state: MutableStateFlow<AgentCliJob?>,
    private val startJob: suspend (String) -> Result<AgentCliJob>,
    private val poll: suspend () -> Result<AgentCliJob?>,
    private val waitThroughMissing: Boolean,
    private val notify: (String) -> Unit,
    private val onFinished: suspend (Boolean) -> Unit,
) {
    private data class Owner(val remote: Boolean, val identity: String?, val header: String?,
        val edge: Pair<String, String>? = null)
    private fun owner(): Owner = if (AuthPreferences.isRemoteEndpoint())
        Owner(true, AuthPreferences.currentBridgeHttpUrl.trimEnd('/'), AuthPreferences.currentFramedHeader,
            AuthPreferences.edgeHeader())
    else Owner(false, LocalCliJobs.selectedRuntimeId(), null)

    private val tool = agent.lowercase(java.util.Locale.ROOT)
    private var selectedOwner: Owner? = null
    private var monitor: Job? = null

    private fun select(origin: Owner) {
        if (selectedOwner == origin) return
        monitor?.cancel()
        monitor = null
        selectedOwner = origin
        state.value = null
    }

    fun start(action: String) {
        val origin = owner()
        select(origin)
        if (monitor?.isActive == true) return
        monitor = scope.launch {
            if (origin != owner()) return@launch
            if (origin.remote) {
                val started = startJob(action).getOrElse {
                    if (it is CancellationException) throw it
                    notify("无法启动 CLI 任务：${it.message}")
                    return@launch
                }
                if (origin != owner()) return@launch
                state.value = started
                followRemote(origin, started)
            } else {
                val started = LocalCliJobs.start(tool, action)
                if (started == null) {
                    notify("本地组件管理器不可用或已有 CLI 任务正在进行")
                    return@launch
                }
                followLocal(origin, started)
            }
        }
    }

    /** Reopening settings observes the original job, not a new installation. */
    fun refresh() {
        val origin = owner()
        select(origin)
        if (monitor?.isActive == true) return
        monitor = scope.launch {
            if (origin != owner()) return@launch
            if (!origin.remote) {
                val runtime = origin.identity ?: return@launch
                LocalCliJobs.observeJob(runtime, tool).first()?.takeIf { it.running }?.let {
                    followLocal(origin, it)
                }
                return@launch
            }
            val result = poll()
            result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            if (result.isFailure || origin != owner()) return@launch
            val existing = result.getOrNull()
            state.value = existing
            if (existing?.running == true) followRemote(origin, existing)
        }
    }

    private suspend fun followLocal(origin: Owner, started: LocalCliJobs.JobState) {
        val runtime = started.runtimeId ?: return
        val terminal = LocalCliJobs.observeJob(runtime, tool)
            .map { job -> job?.takeIf { it.id == started.id } }
            .first { it?.running != true }
        if (terminal != null) finish(origin.copy(identity = runtime), terminal.kind, terminal.exitCode)
        else notify("CLI 任务已不可用，请刷新状态。")
    }

    private suspend fun finish(origin: Owner, kind: String, exitCode: Int?) {
        val ok = exitCode == 0
        val verb = if (kind == "install") "安装" else "更新"
        notify("$agent ${if (ok) verb + "完成" else verb + "失败"}")
        if (origin == owner()) onFinished(ok)
    }

    private suspend fun followRemote(origin: Owner, started: AgentCliJob) {
        val id = started.id
        var job = started
        while (currentCoroutineContext().isActive && origin == owner()) {
            if (!job.running) {
                finish(origin, job.kind, job.exit_code)
                return
            }
            if (id == null) delay(1_500)
            if (origin != owner()) return
            val result = if (id != null) runCatching {
                remoteComponentJob(tool, expectedId = id, expectedEndpoint = origin.identity,
                    expectedHeader = origin.header, expectedEdge = origin.edge)
            } else poll()
            result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            if (origin != owner()) return
            val next = result.getOrNull()
            if (next == null) {
                if (id != null && result.exceptionOrNull() is IOException) {
                    delay(1_500)
                    continue
                }
                if (id == null && waitThroughMissing) continue
                state.value = null
                notify(result.exceptionOrNull()?.message ?: "CLI 任务已不可用，请刷新状态。")
                return
            }
            state.value = next
            job = next
        }
    }
}
