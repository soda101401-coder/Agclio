package ai.antigem.data.agent

import ai.antigem.data.local.LocalCliJobs
import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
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

private fun LocalCliJobs.JobState.toAgentJob() =
    AgentCliJob(kind = kind, running = running, exit_code = exitCode, log = log, runtime_id = runtimeId, id = id)

internal fun startLocalAgentCliJob(context: Context?, agent: String, action: String): AgentCliJob {
    require(action in setOf("install", "update"))
    val app = checkNotNull(context) { "本地组件管理器尚未初始化。" }
    check(LocalCliJobs.available(app)) { "本地组件管理器不可用，请检查运行环境。" }
    return checkNotNull(LocalCliJobs.start(app, agent, action)) {
        "已有 CLI 组件任务正在进行"
    }.toAgentJob()
}

internal fun readLocalAgentCliJob(context: Context?, agent: String): AgentCliJob? {
    val app = checkNotNull(context) { "本地组件管理器尚未初始化。" }
    check(LocalCliJobs.available(app)) { "本地组件管理器不可用，请检查运行环境。" }
    return LocalCliJobs.currentJob(app, agent)?.toAgentJob()
}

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

/** Observe the existing component task. Local settings read LocalCliJobs directly;
 * only the remote settings projection needs a retained observer. */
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
    private var remoteOwner: Owner? = null
    private var remoteMonitor: Job? = null

    private fun select(origin: Owner) {
        val selected = origin.takeIf { it.remote }
        if (remoteOwner == selected) return
        remoteMonitor?.cancel()
        remoteMonitor = null
        remoteOwner = selected
        state.value = null
    }

    fun start(action: String) {
        val origin = owner()
        select(origin)
        if (origin.remote && remoteMonitor?.isActive == true) return
        val monitor = scope.launch {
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
                val runtime = started.runtimeId ?: return@launch
                val terminal = LocalCliJobs.observeJob(runtime, tool)
                    .map { job -> job?.takeIf { it.id == started.id } }
                    .first { it?.running != true }
                if (terminal != null) finish(origin.copy(identity = runtime), terminal.kind, terminal.exitCode)
                else notify("CLI 任务已不可用，请刷新状态。")
            }
        }
        if (origin.remote) remoteMonitor = monitor
    }

    /** Reopening settings observes the original job, not a new installation. */
    fun refresh() {
        val origin = owner()
        select(origin)
        if (!origin.remote || remoteMonitor?.isActive == true) return
        remoteMonitor = scope.launch {
            if (origin != owner()) return@launch
            val result = poll()
            result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            if (result.isFailure || origin != owner()) return@launch
            val existing = result.getOrNull()
            state.value = existing
            if (existing?.running == true) followRemote(origin, existing)
        }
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
