package com.agclio.data.local

import com.agclio.data.agent.BackgroundChatTurn
import com.agclio.data.agent.BackgroundTurnPhase
import com.agclio.data.automation.LocalAutomationScheduler
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Actual Android-side work only. No CLI scheduling or process-stop decision. */
internal fun processOwnedAndroidWork(): Boolean =
    LocalAgentLifecycleSignal.uiOperations.value || ComponentTasks.busy.value || LocalCliJobs.hasActiveOperations() ||
        com.agclio.data.automation.background.ExperimentalPhoneSession.hasForegroundWork() ||
        LinuxEnvironmentManager.states.value.values.any { it.phase.busy } ||
        LocalTerminalManager.sessions.value.any { !it.serviceOwned && !it.isExited.value } ||
        LocalAutomationScheduler.runningTaskId.value != null ||
        BackgroundChatTurn.receipt.value?.phase in setOf(BackgroundTurnPhase.RETAINING, BackgroundTurnPhase.STOP_REQUESTED)

internal fun platformHostHasActiveWork(): Boolean =
    processOwnedAndroidWork() || RuntimeSharedBridgeScope.selected.value?.clientOsWork == true

/** The separate app service need not hold an FGS solely for already-owned native work. */
fun LocalServerManager.privateRuntimeOwnsNativeWork(): Boolean {
    val host = activeRustHost()?.takeIf { it.serviceOwned } ?: return false
    val owner = RuntimeHostClient.bridgeOwner.value ?: return false
    val snapshot = RuntimeHostClient.snapshot.value ?: return false
    return owner.phase == RuntimeSharedBridgePhase.RUNNING && owner.bridgeGeneration == host.generation &&
        snapshot.generation == owner.serviceGeneration && snapshot.foreground
}

/** An observation for the OS's non-destructive foreground-service lease. Never stops any owner. */
suspend fun LocalServerManager.canReleaseForegroundLease(context:Context):Boolean=withContext(Dispatchers.IO){
    if(platformHostHasActiveWork())return@withContext false
    val before=rustHostConnection();val host=activeRustHost()
    if(host==null)return@withContext (before.status==LocalServerStatus.Idle||before.status is LocalServerStatus.Stopped)&&!platformHostHasActiveWork()
    // The private service remains the foreground owner of Rust/native work.
    // Only actual Android work in this app process requires its separate lease.
    if(host.serviceOwned&&privateRuntimeOwnsNativeWork())return@withContext !platformHostHasActiveWork()
    if("runtime-residency-v1" !in host.capabilities)return@withContext false
    val profile=AgentPersistentStorage.configuredProfile(context)
    try {val idle=host.call("/api/v2/runtime/lifecycle").optJSONObject("hostIdle")?:return@withContext false
        idle.optBoolean("canRelease")&&idle.optBoolean("freshHostObservation")&&idle.optString("profile")==profile&&
            rustHostConnection().generation==before.generation&&activeRustHost()===host&&AgentPersistentStorage.configuredProfile(context)==profile&&!platformHostHasActiveWork()
    }catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){false}
}
