package com.agclio.data.automation

import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager
import com.agclio.data.automation.background.ExperimentalPhoneSession
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

object AutomationControl {
    enum class State { READY, PAUSED, STOPPED }
    data class Status(
        val state: State = State.READY, val shell: Boolean = false, val activity: String? = null
    )

    private val mutable = MutableStateFlow(Status())
    val status = mutable.asStateFlow()
    private val accessible = MutableStateFlow(false)
    /** True while the Accessibility service is connected; the single Android MCP switch. */
    val accessibilityRunning = accessible.asStateFlow()
    private val calls = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var expire: Job? = null
    private var initialized = false
    @Volatile private var generation = 0L
    private fun prefs(context: Context) = context.getSharedPreferences("phone_automation", Context.MODE_PRIVATE)

    @Synchronized fun initialize(context: Context) {
        if (initialized) return
        val p = prefs(context)
        mutable.value = Status(
            state = State.entries.firstOrNull { it.name == p.getString("state", null) } ?: State.READY,
            shell = p.getBoolean("shell", false)
        )
        initialized = true
        val app = context.applicationContext
        AutomationNotice.render(app, mutable.value)
        scope.launch {
            ExperimentalPhoneSession.displayNotice.combine(accessible) { _, _ -> Unit }
                .collect { AutomationNotice.render(app, mutable.value) }
        }
    }

    @Synchronized fun configure(context: Context, state: State? = null, shell: Boolean? = null) {
        initialize(context)
        val current = mutable.value
        val next = Status(state ?: current.state, shell ?: current.shell)
        if ((current.shell && !next.shell) || (current.state != State.STOPPED && next.state == State.STOPPED)) {
            AutomationShell.release()
        }
        prefs(context).edit().putString("state", next.state.name).putBoolean("shell", next.shell)
            .apply()
        clear(context, next)
    }

    internal fun onAccessibilityServiceRunning(running: Boolean) {
        accessible.value = running
    }

    /** Changes to Phone Control revoke old automatic reads, even if the user enables them again. */
    @Synchronized fun automaticUiReadGeneration(context: Context): Long? {
        initialize(context)
        return foregroundReadGeneration(context)
    }

    @Synchronized internal fun foregroundReadGeneration(context: Context): Long? {
        if (status.value.state != State.READY ||
            context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false ||
            context.getSystemService(PowerManager::class.java)?.isInteractive != true) return null
        return generation
    }

    @Synchronized fun disconnect(context: Context) {
        clear(context, mutable.value.copy(activity = null))
    }

    private fun clear(context: Context, next: Status) {
        generation++
        AutomationAccessibilityService.instance?.clearGuidance()
        AutomationAccessibilityService.instance?.gestureEngine?.cancel()
        com.agclio.data.automation.background.ExperimentalPhoneAutomation.cancelSecondaryGesture()
        com.agclio.data.automation.background.ExperimentalPhoneAutomation.invalidateFrames()
        AndroidAutomation.forgetElements()
        expire?.cancel()
        mutable.value = next
        AutomationNotice.render(context, next)
    }

    internal suspend fun execute(svc: AutomationAccessibilityService, tool: String,
                                 admitted: (() -> Boolean)? = null, action: suspend (checkActive: () -> Unit, epoch: Long) -> JSONObject): JSONObject {
        initialize(svc)
        val epoch = generation
        return calls.withLock {
            fun checkActive() {
                check(epoch == generation && mutable.value.state == State.READY &&
                    AutomationAccessibilityService.instance === svc && admitted?.invoke() != false) {
                    refusalMessage(PhoneRefusal.SCREEN_CONTROL_PAUSED, "Automation paused, stopped or changed. Wait for the user.")
                }
            }
            checkActive()
            val title = AutomationNotice.title(svc, tool)
            synchronized(this) {
                checkActive()
                expire?.cancel()
                mutable.value = mutable.value.copy(activity = title)
                AutomationNotice.render(svc, mutable.value)
            }
            var dispatched = false
            try {
                // Accessibility was explicitly enabled by the user; the phone control
                // state and native owner determine admission, not the action or UI label.
                checkActive()
                dispatched = true
                action(::checkActive, epoch)
            } finally {
                synchronized(this) {
                    if (epoch == generation) {
                        mutable.value = mutable.value.copy(activity = title.takeIf { dispatched })
                        AutomationNotice.render(svc, mutable.value)
                        expire = scope.launch {
                            delay(8000)
                            synchronized(this@AutomationControl) {
                                if (epoch == generation && isActive) {
                                    mutable.value = mutable.value.copy(activity = null)
                                    AutomationNotice.render(svc, mutable.value)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
