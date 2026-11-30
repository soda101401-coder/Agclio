package ai.antigem.data.agent

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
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
internal data class AgentCliJobResponse(val success: Boolean = false, val error: String? = null, val job: AgentCliJob? = null)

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
    state.value = start(action).getOrElse {
        notify("无法启动${verb}：${it.message}")
        return
    }
    while (currentCoroutineContext().isActive) {
        delay(1_500)
        val result = poll()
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
            val ok = job.exit_code == 0
            val outcome = if (ok) {
                if (action == "install") "已安装" else "已是最新版本"
            } else "${verb}失败"
            notify("$agent $outcome")
            onFinished(ok)
            return
        }
    }
}
