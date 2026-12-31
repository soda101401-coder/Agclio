package com.agclio.ui.settings

import com.agclio.data.local.DshLocalRuntime
import com.agclio.data.local.LinuxEnvironmentManager
import com.agclio.data.local.LocalCliJobs
import com.agclio.data.local.RuntimeEnvironment
import com.agclio.data.local.RuntimeEnvironmentIdentity
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.local.SharedAndroidSdk
import com.agclio.data.local.SharedTool
import com.agclio.data.local.SharedToolInventory
import com.agclio.data.local.SharedTools
import com.agclio.data.session.ScopedReadProjection
import com.agclio.data.session.ScopedReadState
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.agclio.ui.designsystem.rememberDeferredDuringRouteMotion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal data class SharedToolsRouteOwner(
    val store: String,
    val runtime: RuntimeEnvironmentIdentity,
    val environment: String?,
    val executor: Long,
)

internal data class SharedToolsReadStamp(
    val shared: Map<SharedTool, Long>,
    val cli: Map<String, Long>,
    val dsh: DshLocalRuntime.InstallProgress?,
    val environments: Map<String, String> = emptyMap(),
)

internal data class SharedToolsRead<V>(val stamp: SharedToolsReadStamp, val value: V)

/** Preserve the native failure/cause while identifying which inventory epoch failed. */
private class SharedToolsReadFailure(val stamp: SharedToolsReadStamp, cause: Exception) :
    IllegalStateException(cause.message, cause)

internal data class SharedToolsEnvironmentRead(
    val installed: List<SharedTools.EnvironmentTarget>,
    val selected: List<SharedTools.EnvToolStatus>,
) {
    fun installedCliVersion(agent: String): String? =
        selected.firstOrNull { it.toolId == agent && it.installed && it.compatible }
            ?.let { it.version ?: "已安装" }
}

/** The installed inventory is a read projection, not an installation or CLI lifecycle owner. */
internal object SharedToolsRouteProjection {
    val inventory = ScopedReadProjection<SharedToolsRouteOwner, SharedToolsRead<Map<SharedTool, SharedToolInventory>>>()
    val cliInventory = ScopedReadProjection<SharedToolsRouteOwner, SharedToolsRead<Map<String, SharedToolInventory>>>()
    val environment = ScopedReadProjection<SharedToolsRouteOwner, SharedToolsRead<SharedToolsEnvironmentRead>>()
    val sdk = ScopedReadProjection<SharedToolsRouteOwner, SharedToolsRead<SharedAndroidSdk.SdkStatus>>()

    fun owner(context: Context, runtime: RuntimeEnvironment) = SharedToolsRouteOwner(
        context.filesDir.absolutePath,
        runtime.identity,
        runCatching { SharedTools.environmentInventoryIdentity(context, runtime) }.getOrElse { "unavailable" },
        LinuxEnvironmentManager.executorChanges.value,
    )

    private suspend fun stamp(context: Context, owner: SharedToolsRouteOwner) = SharedToolsReadStamp(
        SharedTools.states.value.mapValues { it.value.inventoryRevision },
        LocalCliJobs.observe(context).first().mapValues { it.value.inventoryRevision },
        DshLocalRuntime.installProgress.value?.takeIf { it.finished && it.runtimeId == owner.runtime.id },
        LinuxEnvironmentManager.states.value.mapKeys { it.key.container }.mapValues { it.value.phase.name },
    )

    private fun checkOwner(context: Context, expected: SharedToolsRouteOwner) {
        check(owner(context, RuntimeEnvironments.current(context)) == expected) {
            "Component runtime changed during inventory read"
        }
    }

    internal suspend fun <V : Any> read(
        projection: ScopedReadProjection<SharedToolsRouteOwner, SharedToolsRead<V>>,
        owner: SharedToolsRouteOwner,
        stamp: SharedToolsReadStamp,
        always: Boolean,
        load: suspend () -> V,
    ) {
        if (!always && projection.states.value[owner]?.snapshot?.stamp == stamp) return
        suspend fun loadStamped(): Result<SharedToolsRead<V>> = try {
            Result.success(SharedToolsRead(stamp, load()))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Result.failure(SharedToolsReadFailure(stamp, failure))
        }
        val sameStamp: (SharedToolsRead<V>) -> Boolean = { it.stamp == stamp }
        val result = projection.refresh(owner, reuse = if (always) null else sameStamp, read = ::loadStamped)
        // A completion receipt may arrive during an older shared read. Once that flight
        // returns, every reader of the new epoch joins one refresh; none cancels another.
        val completedStamp = result.getOrNull()?.stamp
            ?: (result.exceptionOrNull() as? SharedToolsReadFailure)?.stamp
        if (completedStamp != null && completedStamp != stamp) {
            projection.refresh(owner, reuse = sameStamp, read = ::loadStamped)
        }
    }

    suspend fun prefetch(context: Context, runtime: RuntimeEnvironment): Unit =
        refresh(context, owner(context, runtime), always = true)

    suspend fun refresh(context: Context, owner: SharedToolsRouteOwner, always: Boolean = false): Unit = coroutineScope {
        val app = context.applicationContext
        val stamp = stamp(app, owner)
        suspend fun <V> bound(load: suspend () -> V): V {
            checkOwner(app, owner)
            return load().also { checkOwner(app, owner) }
        }
        launch { read(inventory, owner, stamp.copy(cli = emptyMap(), dsh = null, environments = emptyMap()), always) { bound { SharedTools.inventory(app) } } }
        launch { read(cliInventory, owner, stamp.copy(shared = emptyMap(), environments = emptyMap()), always) { bound { SharedTools.cliInventories(app) } } }
        launch { refreshEnvironment(app, owner, stamp, always) }
    }

    /** Provider settings and the tool inventory read the exact same selected-environment batch. */
    suspend fun refreshEnvironment(context: Context, owner: SharedToolsRouteOwner, always: Boolean = false) {
        val app = context.applicationContext
        refreshEnvironment(app, owner, stamp(app, owner), always)
    }

    private suspend fun refreshEnvironment(
        app: Context, owner: SharedToolsRouteOwner, stamp: SharedToolsReadStamp, always: Boolean,
    ) {
        read(environment, owner, stamp, always) {
            checkOwner(app, owner)
            val installed = SharedTools.installedEnvironments(app)
            val selected = installed.firstOrNull { it.id == owner.runtime.id }
            SharedToolsEnvironmentRead(installed, selected?.let { SharedTools.inspectEnvironment(app, it) }.orEmpty())
                .also { checkOwner(app, owner) }
        }
    }

    suspend fun refreshSdk(context: Context, owner: SharedToolsRouteOwner, always: Boolean) {
        val app = context.applicationContext
        read(sdk, owner, stamp(app, owner).copy(cli = emptyMap(), dsh = null, environments = emptyMap()), always) {
            checkOwner(app, owner)
            SharedAndroidSdk.prepare(app, owner.runtime.id).also { checkOwner(app, owner) }
        }
    }
}

/** Freeze only presentation data during navigation; real operation state remains live. */
@Composable
internal fun <V : Any> sharedToolsRouteState(
    projection: ScopedReadProjection<SharedToolsRouteOwner, SharedToolsRead<V>>,
    owner: SharedToolsRouteOwner,
): ScopedReadState<SharedToolsRead<V>> {
    val states by projection.states.collectAsStateWithLifecycle()
    return key(owner) {
        rememberDeferredDuringRouteMotion(states[owner] ?: ScopedReadState())
    }
}
