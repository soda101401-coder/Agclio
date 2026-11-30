package ai.antigem.data.agent

import ai.antigem.data.local.LocalCliJobs
import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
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
    val log: String = ""
)

@Serializable
data class AgentCliJobResponse(val success: Boolean = false, val job: AgentCliJob? = null, val error: String? = null)

private fun LocalCliJobs.JobState.toAgentJob() =
    AgentCliJob(kind = kind, running = running, exit_code = exitCode, log = log)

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
    return LocalCliJobs.states.value[agent]?.toAgentJob()
}

/** Follow the authoritative local job until it ends or disappears. */
internal suspend fun awaitLocalAgentCliJob(agent: String, state: MutableStateFlow<AgentCliJob?>): AgentCliJob? =
    LocalCliJobs.states.first { jobs ->
        val job = jobs[agent]?.toAgentJob()
        state.value = job
        job?.running != true
    }[agent]?.toAgentJob()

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
            if (action == "install") "已安装" else "已是最新版本"
        } else "${verb}失败"
        notify("$agent $outcome")
        onFinished(ok)
    }
    if (local) {
        // The app's existing task store is authoritative; no HTTP or timer polling.
        val key = agent.lowercase(java.util.Locale.ROOT)
        val terminal = awaitLocalAgentCliJob(key, state)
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
