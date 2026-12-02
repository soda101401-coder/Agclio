package ai.antigem.data.agent

import ai.antigem.data.local.LocalCliJobs
import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import ai.antigem.data.remote.AgyBridgeService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.serialization.Serializable

/** Shared wire snapshot for CLI jobs; the component service owns the actual task. */
@Serializable
data class AgentCliJob(
    val kind: String = "",
    val running: Boolean = false,
    val exit_code: Int? = null,
    val log: String = "",
    val runtime_id: String? = null
)

@Serializable
data class AgentCliJobResponse(val success: Boolean = false, val job: AgentCliJob? = null, val error: String? = null)

private fun LocalCliJobs.JobState.toAgentJob() =
    AgentCliJob(kind = kind, running = running, exit_code = exitCode, log = log, runtime_id = runtimeId)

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

/** Native remote component service owns jobs; adapt its snapshot to the existing Agent UI. */
internal suspend fun remoteComponentJob(agent: String, action: String? = null): AgentCliJob? =
    withContext(Dispatchers.IO) {
        require(agent in setOf("codex", "claude", "opencode", "agy"))
        require(action == null || action in setOf("install", "update"))
        check(AuthPreferences.isRemoteEndpoint())
        val base = AuthPreferences.currentBridgeHttpUrl.trimEnd('/') + "/api/components"
        val request = if (action == null) {
            Request.Builder().url("$base/jobs/$agent").get().build()
        } else {
            val body = JSONObject().put("tool", agent).put("action", action).toString()
            Request.Builder().url("$base/install")
                .post(body.toRequestBody("application/json".toMediaType())).build()
        }
        AgyBridgeService.instance.fastClient.newCall(request).execute().use { response ->
            val payload = JSONObject(response.body?.string().orEmpty())
            check(response.isSuccessful && payload.optBoolean("success")) {
                payload.optString("error").ifBlank { "HTTP ${response.code}" }
            }
            val job = payload.optJSONObject("job") ?: return@withContext null
            check(job.optString("tool") == agent) { "组件任务身份不匹配。" }
            val exit = if (job.isNull("exitCode")) null else job.getInt("exitCode")
            AgentCliJob(kind = job.getString("action"), running = job.getBoolean("running"),
                exit_code = exit, log = job.optString("log"))
        }
    }

/** Follow the authoritative local job until it ends or disappears. */
internal suspend fun awaitLocalAgentCliJob(runtimeId: String, agent: String, state: MutableStateFlow<AgentCliJob?>): AgentCliJob? =
    LocalCliJobs.observeJob(runtimeId, agent).first { job ->
        state.value = job?.toAgentJob()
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
    state.value = start(action).getOrElse {
        if (it is CancellationException) throw it
        notify("无法启动${verb}：${it.message}")
        return
    }
    suspend fun finish(job: AgentCliJob) {
        val ok = job.exit_code == 0
        val outcome = if (ok) {
            if (action == "install") "已安装" else "更新完成"
        } else "${verb}失败"
        notify("$agent $outcome")
        onFinished(ok)
    }
    if (local) {
        // The app's existing task store is authoritative; no HTTP or timer polling.
        val key = agent.lowercase(java.util.Locale.ROOT)
        val terminal = state.value?.runtime_id?.let { awaitLocalAgentCliJob(it, key, state) }
        if (terminal != null) finish(terminal)
        else notify("CLI 任务已不可用，请刷新状态。")
        return
    }
    while (currentCoroutineContext().isActive) {
        delay(1_500)
        val result = poll()
        result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        val job = result.getOrNull()
        if (job == null) {
            // Codex can temporarily lose the task endpoint while its service is replaced.
            if (waitThroughMissing) continue
            state.value = null
            notify(result.exceptionOrNull()?.message ?: "CLI 任务已不可用，请刷新状态。")
            return
        }
        state.value = job
        if (!job.running) {
            finish(job)
            return
        }
    }
}
