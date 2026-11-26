package ai.antigem.data.agent.paseo

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

object PaseoLifecycleCoordinator {
    private const val TAG = "PaseoLifecycle"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var startupScheduled = false

    /** Called after AntiGem's own startup request. Disabled unless the user opted in. */
    @Synchronized
    fun autoStartOnAppLaunch(context: Context) {
        val app = context.applicationContext
        val policy = PaseoConnectionPreferences(app).load().startupPolicy
        if (policy != PaseoStartupPolicy.MANAGED || startupScheduled) return
        startupScheduled = true
        scope.launch {
            runCatching {
                PaseoLocalDaemonAccess(app).startOnAppLaunch()
            }.onFailure { error ->
                Log.w(TAG, "Paseo managed startup skipped: ${error.message ?: error.javaClass.simpleName}")
            }
        }
    }
}
