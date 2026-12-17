package ai.antigem.data.local

enum class LinuxExecutorPreference { AUTO, CREST, PROOT, BURROW, ROOT }
enum class LinuxExecutorMode { CREST_FILE_BACKED, CREST_NORMAL, PROOT_NORMAL, PROOT_COMPATIBLE, BURROW_NORMAL, ROOT_NORMAL }
enum class LinuxExecutorFailure {
    ROOTFS_MISSING, ROOTFS_INCOMPATIBLE, HOST_ABI, SUPERVISOR_MISSING, EXECUTOR_MISSING,
    EXECUTOR_INCOMPATIBLE, HOST_PROBE_FAILED,
    HARDLINK_METADATA, READ_ONLY_MAPPING, NATIVE_HARDLINKS, COMPONENT_MAPPING, PROBE_FAILED, PROBE_CLEANUP_UNCERTAIN
}

data class LinuxExecutorRequirements(val readOnlyMappings: Boolean = false, val nativeHardlinks: Boolean = false,
    val sharedTools: Set<SharedTool> = emptySet(), val sharedSdk: Boolean = false)
data class LinuxExecutorAttempt(val executor: LinuxExecutor, val mode: LinuxExecutorMode? = null,
    val failure: LinuxExecutorFailure? = null, val detail: String? = null,
    val probedCapabilities: Map<String, String> = emptyMap(),
    /** null = not observed; true does not guarantee guest readiness. */
    val hostReady: Boolean? = null)
data class LinuxExecutorArtifact(val name: String, val path: String, val size: Long, val modified: Long)
data class LinuxExecutorAvailability(
    val rootfsInstalled: Boolean, val arm64: Boolean, val rustPackaged: Boolean,
    val crestPackaged: Boolean, val prootPackaged: Boolean, val burrowPackaged: Boolean, val hardlinkMetadata: String,
    val abi: String?, val api: Int, val kernel: String?, val pageSize: Long?,
    val image: String?, val libc: RuntimeLibc,
    val artifacts: Map<LinuxExecutor, List<LinuxExecutorArtifact>> = emptyMap(),
    val executorOwner: LinuxExecutor? = null,
    val rootPackaged: Boolean = false
) {
    fun packaged(executor: LinuxExecutor) = when (executor) {
        LinuxExecutor.CREST -> crestPackaged
        LinuxExecutor.PROOT -> prootPackaged
        LinuxExecutor.BURROW -> burrowPackaged
        LinuxExecutor.ROOT -> rootPackaged
    }
}
data class LinuxExecutorSelection(
    val preference: LinuxExecutorPreference, val requirements: LinuxExecutorRequirements,
    val availability: LinuxExecutorAvailability, val attempts: List<LinuxExecutorAttempt>
) {
    val selected get() = attempts.lastOrNull()?.takeIf { it.failure == null && it.mode != null }
    val executor get() = selected?.executor
    val reason: String get() = when {
        selected == null -> attempts.joinToString("; ") { it.executor.id + ": " + it.failure + " " + it.detail.orEmpty() }
        attempts.size > 1 -> "Automatic preflight fallback: " + attempts.first().failure
        preference == LinuxExecutorPreference.AUTO -> "Automatic preference: " + selected?.executor?.title
        else -> "Explicit preference"
    }
}

internal object LinuxExecutorSelector {
    fun preference(policy: LinuxExecPolicy) = when (policy) {
        LinuxExecPolicy.DEFAULT -> LinuxExecutorPreference.CREST
        LinuxExecPolicy.KERNEL_EXEC -> LinuxExecutorPreference.PROOT
        LinuxExecPolicy.BURROW -> LinuxExecutorPreference.BURROW
        LinuxExecPolicy.ROOT -> LinuxExecutorPreference.ROOT
    }
    fun policy(executor: LinuxExecutor) = when (executor) {
        LinuxExecutor.CREST -> LinuxExecPolicy.DEFAULT
        LinuxExecutor.PROOT -> LinuxExecPolicy.KERNEL_EXEC
        LinuxExecutor.BURROW -> LinuxExecPolicy.BURROW
        LinuxExecutor.ROOT -> LinuxExecPolicy.ROOT
    }

    fun acceptsFormat(metadata: String, owner: LinuxExecutor?, executor: LinuxExecutor): Boolean = when (executor) {
        // CLEAR is format-neutral: an old owner marker alone must not block a
        // stopped environment from being claimed by another executor. A
        // non-empty Burrow store remains Burrow-only until compatibility is
        // verified; it is never treated as PRoot metadata.
        LinuxExecutor.BURROW -> metadata == "CLEAR" ||
            (owner == LinuxExecutor.BURROW && metadata == "BURROW")
        LinuxExecutor.CREST -> metadata == "CLEAR" ||
            ((owner == null || owner == executor) && metadata == "CREST")
        LinuxExecutor.PROOT -> metadata == "CLEAR" ||
            ((owner == null || owner == executor) && metadata == "PROOT")
        LinuxExecutor.ROOT -> metadata == "CLEAR"
    }

    // Changing an existing owner requires the exclusive settings/maintenance
    // path, even when the backing store is empty. Execution and diagnostics
    // only consume that decision; they must not silently take over a rootfs.
    fun acceptsLaunch(metadata: String, owner: LinuxExecutor?, executor: LinuxExecutor): Boolean =
        (owner == null || owner == executor) && acceptsFormat(metadata, owner, executor)

    fun candidates(preference: LinuxExecutorPreference, owner: LinuxExecutor?, metadata: String = "CLEAR"): List<LinuxExecutor> = when {
        preference == LinuxExecutorPreference.AUTO ->
            owner?.let(::listOf) ?: when (metadata) {
                "CREST" -> listOf(LinuxExecutor.CREST)
                "PROOT" -> listOf(LinuxExecutor.PROOT)
                else -> listOf(LinuxExecutor.BURROW, LinuxExecutor.CREST, LinuxExecutor.PROOT)
            }
        preference == LinuxExecutorPreference.CREST -> listOf(LinuxExecutor.CREST)
        preference == LinuxExecutorPreference.PROOT -> listOf(LinuxExecutor.PROOT)
        preference == LinuxExecutorPreference.BURROW -> listOf(LinuxExecutor.BURROW)
        preference == LinuxExecutorPreference.ROOT -> listOf(LinuxExecutor.ROOT)
        else -> error("Unsupported Linux executor preference: $preference")
    }

    /** Preflight only; no user argv or execution handle enters selection. */
    fun select(availability: LinuxExecutorAvailability, preference: LinuxExecutorPreference,
        requirements: LinuxExecutorRequirements, preflight: (LinuxExecutor) -> LinuxExecutorAttempt): LinuxExecutorSelection {
        val order = candidates(preference, availability.executorOwner, availability.hardlinkMetadata)
        val attempts = mutableListOf<LinuxExecutorAttempt>()
        for (executor in order) {
            val failure = when {
                !availability.rootfsInstalled -> LinuxExecutorFailure.ROOTFS_MISSING
                !availability.arm64 -> LinuxExecutorFailure.HOST_ABI
                !availability.rustPackaged -> LinuxExecutorFailure.SUPERVISOR_MISSING
                !acceptsLaunch(availability.hardlinkMetadata, availability.executorOwner, executor) -> LinuxExecutorFailure.HARDLINK_METADATA
                !availability.packaged(executor) -> LinuxExecutorFailure.EXECUTOR_MISSING
                requirements.readOnlyMappings && executor == LinuxExecutor.PROOT -> LinuxExecutorFailure.READ_ONLY_MAPPING
                (requirements.sharedSdk || requirements.sharedTools.isNotEmpty()) && availability.libc != RuntimeLibc.GLIBC -> LinuxExecutorFailure.COMPONENT_MAPPING
                requirements.nativeHardlinks && executor in setOf(LinuxExecutor.CREST, LinuxExecutor.BURROW) -> LinuxExecutorFailure.NATIVE_HARDLINKS
                else -> null
            }
            val result = if (failure != null) LinuxExecutorAttempt(executor, failure = failure) else preflight(executor)
            require(result.executor == executor)
            attempts += result
            if (result.failure == null && result.mode != null) break
            if (result.failure in setOf(LinuxExecutorFailure.ROOTFS_MISSING, LinuxExecutorFailure.HOST_ABI,
                    LinuxExecutorFailure.SUPERVISOR_MISSING, LinuxExecutorFailure.HARDLINK_METADATA, LinuxExecutorFailure.ROOTFS_INCOMPATIBLE,
                    LinuxExecutorFailure.PROBE_CLEANUP_UNCERTAIN)) break
        }
        return LinuxExecutorSelection(preference, requirements, availability, attempts.toList())
    }
}
