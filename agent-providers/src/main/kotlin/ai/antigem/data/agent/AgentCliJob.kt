package ai.antigem.data.agent

import ai.antigem.data.local.LocalCliJobs
import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import ai.antigem.data.remote.AgyBridgeService
import kotlinx.coroutines.Dispatchers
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

private val componentWatchClient by lazy {
    AgyBridgeService.instance.fastClient.newBuilder()
        .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS).build()
}

/** Native remote component service owns jobs; adapt its snapshot to the existing Agent UI. */
internal suspend fun remoteComponentJob(agent: String, action: String? = null,
    expectedId: String? = null, expectedEndpoint: String? = null): AgentCliJob? =
    withContext(Dispatchers.IO) {
        require(agent in setOf("codex", "claude", "opencode", "agy"))
        require(action == null || action in setOf("install", "update"))
        check(AuthPreferences.isRemoteEndpoint())
        val endpoint = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
        check(expectedEndpoint == null || endpoint == expectedEndpoint) { "远程组件任务所属连接已切换" }
        val header = AuthPreferences.currentFramedHeader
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
        val http = if (expectedId == null) AgyBridgeService.instance.fastClient else componentWatchClient
        http.newCall(request).execute().use { response ->
            check(AuthPreferences.isRemoteEndpoint() && endpoint == AuthPreferences.currentBridgeHttpUrl.trimEnd('/') &&
                header == AuthPreferences.currentFramedHeader) { "远程组件任务所属连接已切换" }
            val payload = JSONObject(response.body?.string().orEmpty())
            check(response.isSuccessful && payload.optBoolean("success")) {
                payload.optString("error").ifBlank { "HTTP ${response.code}" }
            }
            val job = payload.optJSONObject("job") ?: return@withContext null
            check(job.optString("tool") == agent) { "组件任务身份不匹配。" }
            if (expectedId != null && job.optString("id") != expectedId) return@withContext null
            val exit = if (job.isNull("exitCode")) null else job.getInt("exitCode")
            AgentCliJob(kind = job.getString("action"), running = job.getBoolean("running"),
                exit_code = exit, log = job.optString("log"), id = job.optString("id").takeIf { it.isNotBlank() })
        }
    }

/** Follow the authoritative local job until it ends or disappears. */
internal suspend fun awaitLocalAgentCliJob(runtimeId: String, agent: String, expectedId: String?,
    state: MutableStateFlow<AgentCliJob?>): AgentCliJob? =
    LocalCliJobs.observeJob(runtimeId, agent)
        .map { job -> job?.takeIf { it.id == expectedId } }
        .first { job ->
            // A newer job may already be displayed by another observer.
            if (state.value?.id == expectedId) state.value = job?.toAgentJob()
            job?.running != true
        }?.toAgentJob()

/** Observe a native or remote task without taking ownership of its execution. */
internal suspend fun observeCliJob(
    agent: String,
    action: String,
    state: MutableStateFlow<AgentCliJob?>,
    start: suspend (String) -> Result<AgentCliJob>,
    poll: suspend () -> Result<AgentCliJob?>,
    waitThroughMissing: Boolean,
    notify: (String) -> Unit,
    onFinished: suspend (Boolean) -> Unit,
) {
    val verb = if (action == "install") "安装" else "更新"
    val local = !AuthPreferences.isRemoteEndpoint()
    val remoteEndpoint = if (local) null else AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
    val started = start(action).getOrElse {
        if (it is CancellationException) throw it
        notify("无法启动${verb}：${it.message}")
        return
    }
    if (local != !AuthPreferences.isRemoteEndpoint() ||
        (!local && remoteEndpoint != AuthPreferences.currentBridgeHttpUrl.trimEnd('/'))) return
    state.value = started
    followCliJob(agent, started, state, poll, waitThroughMissing, notify, onFinished,
        local, remoteEndpoint)
}

/** Reopening settings subscribes to the existing job; never starts a new one. */
internal suspend fun resumeCliJob(
    agent: String,
    state: MutableStateFlow<AgentCliJob?>,
    poll: suspend () -> Result<AgentCliJob?>,
    waitThroughMissing: Boolean,
    notify: (String) -> Unit,
    onFinished: suspend (Boolean) -> Unit,
) {
    val local = !AuthPreferences.isRemoteEndpoint()
    val endpoint = if (local) null else AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
    val result = poll()
    result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
    if (result.isFailure || local != !AuthPreferences.isRemoteEndpoint() ||
        (!local && endpoint != AuthPreferences.currentBridgeHttpUrl.trimEnd('/'))) return
    val existing = result.getOrNull()
    state.value = existing
    if (existing?.running == true) {
        followCliJob(agent, existing, state, poll, waitThroughMissing, notify, onFinished,
            local, endpoint)
    }
}

private suspend fun followCliJob(
    agent: String,
    started: AgentCliJob,
    state: MutableStateFlow<AgentCliJob?>,
    poll: suspend () -> Result<AgentCliJob?>,
    waitThroughMissing: Boolean,
    notify: (String) -> Unit,
    onFinished: suspend (Boolean) -> Unit,
    local: Boolean,
    remoteEndpoint: String?,
) {
    val action = started.kind
    val verb = if (action == "install") "安装" else "更新"
    fun selected() = if (local) !AuthPreferences.isRemoteEndpoint()
        else AuthPreferences.isRemoteEndpoint() && remoteEndpoint == AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
    suspend fun finish(job: AgentCliJob) {
        val ok = job.exit_code == 0
        val outcome = if (ok) {
            if (action == "install") "已安装" else "更新完成"
        } else "${verb}失败"
        notify("$agent $outcome")
        if (selected() && (!local || job.runtime_id == null || job.runtime_id ==
                state.value?.runtime_id)) onFinished(ok)
    }
    if (local) {
        val key = agent.lowercase(java.util.Locale.ROOT)
        val terminal = started.runtime_id?.let { awaitLocalAgentCliJob(it, key, started.id, state) }
        if (terminal != null) finish(terminal)
        else notify("CLI 任务已不可用，请刷新状态。")
        return
    }
    val nativeJobId = started.id
    val nativeTool = agent.lowercase(java.util.Locale.ROOT)
    while (currentCoroutineContext().isActive && selected()) {
        if (nativeJobId == null) delay(1_500)
        if (!selected()) return
        val result = if (nativeJobId != null) runCatching {
            remoteComponentJob(nativeTool, expectedId = nativeJobId, expectedEndpoint = remoteEndpoint)
        } else poll()
        result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        if (!selected()) return
        val job = result.getOrNull()
        if (job == null) {
            if (nativeJobId != null && result.exceptionOrNull() is IOException) {
                delay(1_500)
                continue
            }
            if (nativeJobId == null && waitThroughMissing) continue
            if (nativeJobId == null || state.value?.id == nativeJobId) state.value = null
            notify(result.exceptionOrNull()?.message ?: "CLI 任务已不可用，请刷新状态。")
            return
        }
        if (nativeJobId == null || state.value?.id == nativeJobId) state.value = job
        if (!job.running) {
            finish(job)
            return
        }
    }
}
