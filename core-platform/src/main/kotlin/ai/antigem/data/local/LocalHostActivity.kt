package ai.antigem.data.local

import ai.antigem.data.agent.BackgroundChatTurn
import ai.antigem.data.agent.BackgroundTurnPhase
import ai.antigem.data.automation.LocalAutomationScheduler
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Actual Android-side work only. No CLI scheduling or process-stop decision. */
internal fun platformHostHasActiveWork():Boolean = LocalAgentLifecycleSignal.uiOperations.value||RuntimeBindingInventory.isEvictionProtected()||LocalCliJobs.hasActiveOperations()||
    LinuxEnvironmentManager.states.value.values.any{it.phase.busy}||LocalTerminalManager.sessions.value.any{!it.isExited.value}||
    LocalAutomationScheduler.runningTaskId.value!=null||BackgroundChatTurn.receipt.value?.phase in setOf(BackgroundTurnPhase.RETAINING,BackgroundTurnPhase.STOP_REQUESTED,BackgroundTurnPhase.NATIVE_RUNNING,BackgroundTurnPhase.NATIVE_WAITING)

/** An observation for the OS's non-destructive foreground-service lease. Never stops any owner. */
suspend fun LocalServerManager.canReleaseForegroundLease(context:Context):Boolean=withContext(Dispatchers.IO){
    if(platformHostHasActiveWork())return@withContext false
    val before=rustHostConnection();val host=activeRustHost()
    if(host==null)return@withContext (before.status==LocalServerStatus.Idle||before.status is LocalServerStatus.Stopped)&&!platformHostHasActiveWork()
    // The private service remains the foreground owner of Rust/native work.
    // Only actual Android work in this app process requires its separate lease.
    if(host.serviceOwned)return@withContext RuntimeHostClient.snapshot.value?.foreground==true&&!platformHostHasActiveWork()
    if("runtime-residency-v1" !in host.capabilities)return@withContext false
    val profile=AgentPersistentStorage.configuredProfile(context)
    try {val idle=host.call("/api/v2/runtime/lifecycle").optJSONObject("hostIdle")?:return@withContext false
        idle.optBoolean("canRelease")&&idle.optBoolean("freshHostObservation")&&idle.optString("profile")==profile&&
            rustHostConnection().generation==before.generation&&activeRustHost()===host&&AgentPersistentStorage.configuredProfile(context)==profile&&!platformHostHasActiveWork()
    }catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){false}
}
