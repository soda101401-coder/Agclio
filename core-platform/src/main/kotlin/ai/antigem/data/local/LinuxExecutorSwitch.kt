package ai.antigem.data.local

import android.content.Context
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

private fun LinuxEnvironmentManager.executorPreferenceFile(context: Context, distro: LinuxTerminalRuntime) =
    File(context.filesDir, "linux-executors/" + distro.container)

/** Read from disk so the UI and separate runtime service share one preference. */
internal fun LinuxEnvironmentManager.executorPreferenceImpl(context: Context, distro: LinuxTerminalRuntime): LinuxExecutorPreference {
    val file = executorPreferenceFile(context, distro)
    if (!file.exists()) {
        return if (canExecute(context, LinuxExecPolicy.DEFAULT)) LinuxExecutorPreference.CREST
        else LinuxExecutorPreference.AUTO
    }
    return LinuxExecutorPreference.valueOf(file.readText().trim())
}

internal fun LinuxEnvironmentManager.setExecutorPreferenceImpl(
    context: Context,
    distro: LinuxTerminalRuntime,
    preference: LinuxExecutorPreference,
    migrateHardlinks: Boolean = false,
    onStage: (LinuxEnvironmentManager.ExecutorSwitchStage) -> Unit = {},
    recoverInactive: Boolean = false,
) {
    check(!LinuxMaintenanceTransaction.pending(context, distro)) {
        "Interrupted Linux environment maintenance; recover it before switching executors"
    }
    val needsMigration = migrateHardlinks && requiresHardlinkMigration(context, distro, preference)
    require(canSelectExecutor(context, distro, preference) || needsMigration) {
        "Requested executor cannot use this Linux filesystem"
    }
    val requested = when (preference) {
        LinuxExecutorPreference.AUTO -> null
        LinuxExecutorPreference.CREST -> LinuxExecutor.CREST
        LinuxExecutorPreference.PROOT -> LinuxExecutor.PROOT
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
        _executorChanges.value++
    }
    val needsExclusive = installed(context, distro) && (
        needsMigration ||
        (requested != null && LinuxSystemBindings.executorOwner(root) != requested)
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
                if (LinuxSystemBindings.executorOwner(root) != requested) {
                    require(LinuxSystemBindings.hardlinkMetadata(root) == LinuxSystemBindings.HardlinkMetadata.CLEAR) {
                        "This Linux filesystem already uses a different hardlink format"
                    }
                    LinuxSystemBindings.deleteEmptyL2sStore(root)
                    // Keep Burrow explicitly owned; its .l2s format is not
                    // interchangeable with PRoot until bidirectional
                    // compatibility has been verified.
                    LinuxSystemBindings.writeExecutorOwner(root, requested)
                }
            } else if (convert) {
                require(LinuxSystemBindings.hardlinkMetadata(root) == LinuxSystemBindings.HardlinkMetadata.CLEAR) {
                    "This Linux filesystem already uses a different hardlink format"
                }
                LinuxSystemBindings.deleteEmptyL2sStore(root)
                Files.deleteIfExists(LinuxSystemBindings.executorOwnerFile(root).toPath())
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
): Unit = kotlinx.coroutines.withContext(Dispatchers.IO) {
    val app = context.applicationContext
    fun applyConfirmedSwitch() = setExecutorPreferenceImpl(
        app, distro, preference, migrateHardlinks, onStage, recoverInactive = true,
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
