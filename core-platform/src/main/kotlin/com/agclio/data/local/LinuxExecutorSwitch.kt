package com.agclio.data.local

import android.content.Context
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

private data class CachedExecutorPreference(
    val preference: LinuxExecutorPreference,
    val cachedAtNs: Long,
)

private const val EXECUTOR_PREFERENCE_CACHE_TTL_NS = 2_000_000_000L
private val executorPreferenceCache = java.util.concurrent.ConcurrentHashMap<String, CachedExecutorPreference>()

private fun LinuxEnvironmentManager.executorPreferenceFile(context: Context, distro: LinuxTerminalRuntime) =
    File(context.filesDir, "linux-executors/" + distro.container)

/** Read from disk with a short in-memory TTL so Compose recompositions avoid main-thread disk I/O while still converging with the separate runtime service. */
internal fun LinuxEnvironmentManager.executorPreferenceImpl(context: Context, distro: LinuxTerminalRuntime): LinuxExecutorPreference {
    val now = System.nanoTime()
    val cached = executorPreferenceCache[distro.container]
    if (cached != null && now - cached.cachedAtNs < EXECUTOR_PREFERENCE_CACHE_TTL_NS) {
        return cached.preference
    }
    val file = executorPreferenceFile(context, distro)
    val resolved = if (!file.exists()) {
        LinuxExecutorPreference.AUTO
    } else {
        LinuxExecutorSelector.savedPreference(file.readText().trim())
    }
    executorPreferenceCache[distro.container] = CachedExecutorPreference(resolved, now)
    return resolved
}

private fun requireVerifiedRootForExecutorSwitch(
    context: Context,
    verifiedRoot: RootDiagnosticReport?,
): RootDiagnosticReport {
    val report = verifiedRoot?.takeIf { it.isGrantedFull } ?: RootAccessManager.probeRoot(context)
    check(report.isGrantedFull) {
        report.errorDetail?.takeIf { it.isNotBlank() }
            ?: "Root access is not granted or Root Chroot verification failed"
    }
    return report
}

internal fun LinuxEnvironmentManager.setExecutorPreferenceImpl(
    context: Context,
    distro: LinuxTerminalRuntime,
    preference: LinuxExecutorPreference,
    migrateHardlinks: Boolean = false,
    onStage: (LinuxEnvironmentManager.ExecutorSwitchStage) -> Unit = {},
    recoverInactive: Boolean = false,
    verifiedRoot: RootDiagnosticReport? = null,
) {
    check(!LinuxMaintenanceTransaction.pending(context, distro)) {
        "Interrupted Linux environment maintenance; recover it before switching executors"
    }
    if (preference == LinuxExecutorPreference.ROOT) {
        requireVerifiedRootForExecutorSwitch(context, verifiedRoot)
    }
    val needsMigration = migrateHardlinks && requiresHardlinkMigration(context, distro, preference)
    require(canSelectExecutor(context, distro, preference) || needsMigration) {
        "Requested executor cannot use this Linux filesystem"
    }
    val requested = when (preference) {
        LinuxExecutorPreference.AUTO -> null
        LinuxExecutorPreference.AGCLIO_RT -> LinuxExecutor.AGCLIO_RT
        LinuxExecutorPreference.CREST -> LinuxExecutor.CREST
        LinuxExecutorPreference.BURROW -> LinuxExecutor.BURROW
        LinuxExecutorPreference.ROOT -> LinuxExecutor.ROOT
    }
    val root = rootfs(context, distro)
    fun publishPreference() = synchronized(lock) {
        val file = executorPreferenceFile(context, distro)
        val directory = checkNotNull(file.parentFile).toPath()
        Files.createDirectories(directory)
        val stage = Files.createTempFile(directory, ".executor-", ".tmp")
        try {
            Files.write(stage, preference.name.toByteArray(Charsets.UTF_8))
            Files.move(stage, file.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } finally { Files.deleteIfExists(stage) }
        executorPreferenceCache[distro.container] = CachedExecutorPreference(
            preference,
            System.nanoTime(),
        )
        _executorChanges.value++
    }
    val clearingRootOwner = requested == null &&
        LinuxSystemBindings.executorOwner(root) == LinuxExecutor.ROOT.name
    val needsExclusive = installed(context, distro) && (
        needsMigration ||
        clearingRootOwner ||
        (requested != null && LinuxSystemBindings.executorOwner(root) != requested.name)
    )
    if (needsExclusive) {
        // A format change or hardlink migration must not race an already-pinned terminal or Agent.
        LinuxEnvironmentLease.withExecutorSwitch(context, distro, recoverInactive, onRecovering = {
            onStage(LinuxEnvironmentManager.ExecutorSwitchStage.RECOVERING)
        }) {
            check(!LinuxMaintenanceTransaction.pending(context, distro)) {
                "Interrupted Linux environment maintenance; recover it before switching executors"
            }
            val convert = requiresHardlinkMigration(context, distro, preference)
            if (convert) {
                require(migrateHardlinks) { "Hardlink conversion requires confirmation" }
                onStage(LinuxEnvironmentManager.ExecutorSwitchStage.CONVERTING)
                // Persistent bind directories keep executor links that the
                // rootfs conversion below would otherwise leave dangling.
                recoverPersistentLinks(context, distro, "executor switch")
                LinuxSystemBindings.dematerializeHardlinkMetadata(root)
            }
            if (requested != null) {
                if (LinuxSystemBindings.executorOwner(root) != requested.name) {
                    require(LinuxSystemBindings.hardlinkMetadata(root) == LinuxSystemBindings.HardlinkMetadata.CLEAR) {
                        "This Linux filesystem already uses a different hardlink format"
                    }
                    LinuxSystemBindings.deleteEmptyL2sStore(root)
                    // Persist the new owner under the same exclusive lease.
                    LinuxSystemBindings.writeExecutorOwner(root, requested)
                }
            } else if (convert || clearingRootOwner) {
                require(LinuxSystemBindings.hardlinkMetadata(root) == LinuxSystemBindings.HardlinkMetadata.CLEAR) {
                    "This Linux filesystem already uses a different hardlink format"
                }
                LinuxSystemBindings.deleteEmptyL2sStore(root)
                Files.deleteIfExists(LinuxSystemBindings.executorOwnerFile(root).toPath())
                LinuxSystemBindings.invalidateExecutorFormatCache(root)
            }
            publishPreference()
        }
    } else publishPreference()
}

/**
 * Changing a rootfs hardlink format requires only that distribution's users
 * to release their leases. Never stop the shared backend or other environments.
 */
internal suspend fun LinuxEnvironmentManager.releaseAndSetExecutorPreferenceImpl(
    context: Context,
    distro: LinuxTerminalRuntime,
    preference: LinuxExecutorPreference,
    migrateHardlinks: Boolean = false,
    onStage: (LinuxEnvironmentManager.ExecutorSwitchStage) -> Unit = {},
    verifiedRoot: RootDiagnosticReport? = null,
): Unit = kotlinx.coroutines.withContext(Dispatchers.IO) {
    val app = context.applicationContext
    val confirmedRoot = if (preference == LinuxExecutorPreference.ROOT) {
        requireVerifiedRootForExecutorSwitch(app, verifiedRoot)
    } else null
    fun applyConfirmedSwitch() = setExecutorPreferenceImpl(
        app, distro, preference, migrateHardlinks, onStage, recoverInactive = true, verifiedRoot = confirmedRoot,
    )
    try {
        applyConfirmedSwitch()
        return@withContext
    } catch (_: LinuxEnvironmentBusyException) {
        // The caller confirmed releasing this distribution's active users.
    }

    LinuxEnvironmentLease.beginExecutorSwitch(app, distro).use {
        val runtimeId = RuntimeEnvironments.independentLinux(app, distro).id
        onStage(LinuxEnvironmentManager.ExecutorSwitchStage.RELEASING)
        // Stop only existing owners of the selected environment. The shared
        // Rust host and all other environments stay alive.
        kotlinx.coroutines.supervisorScope {
            val releases = listOf<suspend () -> Unit>(
                { RuntimeExecutions.cancelRuntime(runtimeId) },
                { LocalServerManager.releaseEnvironment(runtimeId) },
                {
                    val snapshot = RuntimeHostClient.snapshot.value ?: RuntimeHostClient.connect(app)
                    snapshot.sessions.filter { it.environment == distro.container && it.phase.active }
                        .forEach { RuntimeHostClient.stop(app, it.requestId, snapshot.generation) }
                },
                {
                    LocalTerminalManager.sessions.value
                        .filter { it.runtime?.id == runtimeId && !it.serviceOwned }
                        .forEach { LocalTerminalManager.closeSession(it.id) }
                },
            )
            releases.forEach { release ->
                launch {
                    try { release() }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: Exception) {
                        android.util.Log.w("LinuxExecutor", "Environment release failed: " + runtimeId, failure)
                    }
                }
            }
        }
        // Native cleanup receipts can arrive after a stop request returns.
        // Only the actual exclusive lease authorizes conversion/publication.
        for (attempt in 1..80) {
            try {
                applyConfirmedSwitch()
                return@withContext
            } catch (busy: LinuxEnvironmentBusyException) {
                if (attempt == 80) throw busy
                if (attempt == 1) onStage(LinuxEnvironmentManager.ExecutorSwitchStage.WAITING)
                kotlinx.coroutines.delay(250L)
            }
        }
    }
}
