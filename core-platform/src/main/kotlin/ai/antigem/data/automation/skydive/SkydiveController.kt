package ai.antigem.data.automation.skydive

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class SkydivePhase {
    IDLE,
    CONNECTING,
    ACTIVE,
    ERROR,
}

data class SkydiveSessionState(
    val phase: SkydivePhase = SkydivePhase.IDLE,
    val voiceMode: Boolean = true,
    val muted: Boolean = false,
    val statusMessage: String = "",
)

/**
 * Public facade for starting, stopping, and configuring GPT Skydive live screen control.
 */
object SkydiveController {
    private val mutableState = MutableStateFlow(SkydiveSessionState())
    val state: StateFlow<SkydiveSessionState> = mutableState.asStateFlow()

    internal fun updateState(next: SkydiveSessionState) {
        mutableState.value = next
    }

    fun hasCodexCredentials(context: Context): Boolean =
        SkydiveCredentials.loadFromCodex(context) != null

    fun start(context: Context, projectionData: Intent, taskPrompt: String = "") {
        val intent = Intent(context, SkydiveLiveService::class.java).apply {
            action = SkydiveLiveService.ACTION_START
            putExtra(SkydiveLiveService.EXTRA_PROJECTION, projectionData)
            putExtra(SkydiveLiveService.EXTRA_TASK, taskPrompt.trim())
        }
        context.startForegroundService(intent)
    }

    fun stop(context: Context) {
        val intent = Intent(context, SkydiveLiveService::class.java).apply {
            action = SkydiveLiveService.ACTION_STOP
        }
        context.startService(intent)
    }

    fun setMuted(muted: Boolean) {
        SkydiveLiveService.activeInstance?.setMuted(muted)
    }

    /** MediaProjection permissions are single use. A new task needs a fresh user-approved capture. */
    @Suppress("UNUSED_PARAMETER")
    suspend fun runTask(context: Context, taskPrompt: String, timeoutMs: Long = 120_000L): Result<String> {
        return Result.failure(IllegalStateException("实时控屏需要本次 Android 系统录屏授权。请在 Agclio 安卓自动化设置中启动实时控屏。"))
    }

}
