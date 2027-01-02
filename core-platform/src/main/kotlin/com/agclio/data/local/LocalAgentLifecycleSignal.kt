package com.agclio.data.local

import com.agclio.data.preferences.AppRuntimeStrategyPreferences as Prefs
import com.agclio.domain.model.AgentKind
import com.agclio.domain.util.sha256Hex
import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Only the main process publishes these events. No service, alarm, or periodic memory sampler. */
object LocalAgentLifecycleSignal {
    data class Window(val foreground: Boolean = false, val backgroundSince: Long? = null,
        val pressure: Boolean = false, val transition: Long = 0)
    data class Focus(val agent: AgentKind?, val runtimeId: String, val profile: String,
        val conversation: String?, val remote: Boolean)
    private val windowState = MutableStateFlow(Window())
    val window = windowState.asStateFlow()
    private val focusState = MutableStateFlow<Focus?>(null)
    val focus = focusState.asStateFlow()
    private val uiOperation=MutableStateFlow(false)
    val uiOperations=uiOperation.asStateFlow()
    fun publishUiOperation(active:Boolean){uiOperation.value=active}
    private val frameReady = MutableStateFlow(false)
    val firstFrame = frameReady.asStateFlow()
    fun rendered() { frameReady.value = true }
    private val _revision = MutableStateFlow(0L)
    val revision = _revision.asStateFlow()
    private val _admission = MutableStateFlow(0L)
    val admission = _admission.asStateFlow()
    const val STARTUP_SELECTION_WINDOW_MS = 60_000L
    private val _startupWindowUntilMs = MutableStateFlow<Long?>(null)
    val startupWindowUntilMs = _startupWindowUntilMs.asStateFlow()
    private val _trimMemoryEvents = MutableSharedFlow<Int>(extraBufferCapacity = 4)
    val trimMemoryEvents = _trimMemoryEvents.asSharedFlow()
    private var application: Application? = null
    fun changed() { _revision.update { it + 1 } }
    internal fun requestAdmission() { _admission.update { it + 1 } }

    fun openStartupSelectionWindow(now: Long = SystemClock.elapsedRealtime()) {
        val target = now + STARTUP_SELECTION_WINDOW_MS
        _startupWindowUntilMs.update { current -> maxOf(current ?: 0L, target) }
    }

    fun commitModelSelection() {
        if (_startupWindowUntilMs.value != null) {
            _startupWindowUntilMs.value = null
            changed()
        }
    }

    fun install(app: Application) {
        if (application != null) return
        application = app
        Prefs.strategy(app)
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            private var visible = 0
            override fun onActivityStarted(activity: Activity) {
                if (++visible == 1) {
                    windowState.update { Window(true, null, lowMemory(app), it.transition + 1) }
                }
            }
            override fun onActivityStopped(activity: Activity) {
                if (--visible == 0 && !activity.isChangingConfigurations) {
                    windowState.update { Window(false, SystemClock.elapsedRealtime(), lowMemory(app), it.transition + 1) }
                }
            }
            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, out: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    private fun lowMemory(context: Context): Boolean = runCatching {
        val info = ActivityManager.MemoryInfo()
        context.getSystemService(ActivityManager::class.java)?.getMemoryInfo(info)
        info.lowMemory
    }.getOrDefault(false)

    fun notifyTrimMemory(level: Int) {
        // UI_HIDDEN / BACKGROUND alone are normal on modern Android, not proof of pressure.
        // RUNNING_LOW / RUNNING_CRITICAL (foreground) and MODERATE / COMPLETE (background) are real pressure signals.
        val severeTrim = level >= android.content.ComponentCallbacks2.TRIM_MEMORY_MODERATE ||
            level in android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW..android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        val low = severeTrim || application?.let(::lowMemory) == true
        windowState.update { it.copy(pressure = low) }
        if (low) {
            _startupWindowUntilMs.value = null
            _trimMemoryEvents.tryEmit(level)
        }
    }

    private val keyCache = java.util.concurrent.ConcurrentHashMap<Triple<String, String, AgentKind>, String>()

    /** Scope recency and stop intent to the owning profile and local environment, never store credentials. */
    fun key(profile: String, runtimeId: String, agent: AgentKind): String =
        keyCache.computeIfAbsent(Triple(profile, runtimeId, agent)) { (p, r, a) ->
            sha256Hex("$p\u0000$r\u0000${a.name}")
        }

    fun select(context: Context, agent: AgentKind?, runtimeId: String, conversation: String?, remote: Boolean) {
        focusState.value = Focus(agent, runtimeId, AgentPersistentStorage.activeProfile(context), conversation, remote)
    }

    fun isFocused(agent: AgentKind, runtimeId: String): Boolean {
        val scope = focus.value ?: return false
        val app = application ?: return false
        return window.value.foreground && !scope.remote && scope.agent == agent && scope.runtimeId == runtimeId &&
            scope.profile == AgentPersistentStorage.activeProfile(app) &&
            key(scope.profile, runtimeId, agent) !in Prefs.explicitlyStopped(app)
    }

    fun isStopped(context: Context, agent: AgentKind, runtimeId: String): Boolean =
        key(AgentPersistentStorage.activeProfile(context), runtimeId, agent) in Prefs.explicitlyStopped(context)

    fun manualStop(context: Context, agent: AgentKind, runtimeId: String) {
        Prefs.setStopped(context, key(AgentPersistentStorage.activeProfile(context), runtimeId, agent), true)
        requestAdmission()
    }

    fun reenable(context: Context, agent: AgentKind, runtimeId: String) {
        Prefs.setStopped(context, key(AgentPersistentStorage.activeProfile(context), runtimeId, agent), false)
        requestAdmission()
    }

    fun userStart(context: Context, agent: AgentKind, runtimeId: String) {
        val id = key(AgentPersistentStorage.activeProfile(context), runtimeId, agent)
        val stopped = id in Prefs.explicitlyStopped(context)
        Prefs.setStopped(context, id, false)
        Prefs.recordUse(context, id)
        if (stopped) requestAdmission()
        changed()
    }
}
