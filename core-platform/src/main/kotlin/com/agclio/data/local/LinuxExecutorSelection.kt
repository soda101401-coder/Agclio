package com.agclio.data.local

enum class LinuxExecutorPreference { AUTO, AGCLIO_RT, CREST, BURROW, ROOT }
enum class LinuxExecutorMode { AGCLIO_RT_NORMAL, CREST_FILE_BACKED, CREST_NORMAL, BURROW_NORMAL, ROOT_NORMAL }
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
    val crestPackaged: Boolean, val burrowPackaged: Boolean, val hardlinkMetadata: String,
    val abi: String?, val api: Int, val kernel: String?, val pageSize: Long?,
    val image: String?, val libc: RuntimeLibc,
    val artifacts: Map<LinuxExecutor, List<LinuxExecutorArtifact>> = emptyMap(),
    val executorOwner: String? = null,
    val rootPackaged: Boolean = false,
    val agclioRtPackaged: Boolean = false
) {
    fun packaged(executor: LinuxExecutor) = when (executor) {
        LinuxExecutor.AGCLIO_RT -> agclioRtPackaged
        LinuxExecutor.CREST -> crestPackaged
        LinuxExecutor.BURROW -> burrowPackaged
        LinuxExecutor.ROOT -> rootPackaged
    }
}
data class LinuxExecutorSettingsOption(val packaged: Boolean, val available: Boolean, val requiresMigration: Boolean)

data class LinuxExecutorSettingsSnapshot(
    val options: Map<LinuxExecutorPreference, LinuxExecutorSettingsOption>,
    val openPolicy: LinuxExecPolicy?,
)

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
    // Preferences and filesystem ownership are persisted separately. Treat the
    // retired preference as AUTO, never the retired filesystem owner as unowned.
    fun savedPreference(value: String): LinuxExecutorPreference {
        val normalized = value.trim().uppercase(java.util.Locale.ROOT)
        if (normalized.isEmpty() || normalized == "PROOT") return LinuxExecutorPreference.AUTO
        return LinuxExecutorPreference.entries.firstOrNull { it.name == normalized }
            ?: LinuxExecutorPreference.AUTO
    }

    fun preference(policy: LinuxExecPolicy) = when (policy) {
        LinuxExecPolicy.AGCLIO_RT -> LinuxExecutorPreference.AGCLIO_RT
        LinuxExecPolicy.DEFAULT -> LinuxExecutorPreference.CREST
        LinuxExecPolicy.BURROW -> LinuxExecutorPreference.BURROW
        LinuxExecPolicy.ROOT -> LinuxExecutorPreference.ROOT
    }
    fun policy(executor: LinuxExecutor) = when (executor) {
        LinuxExecutor.AGCLIO_RT -> LinuxExecPolicy.AGCLIO_RT
        LinuxExecutor.CREST -> LinuxExecPolicy.DEFAULT
        LinuxExecutor.BURROW -> LinuxExecPolicy.BURROW
        LinuxExecutor.ROOT -> LinuxExecPolicy.ROOT
    }

    fun acceptsFormat(metadata: String, owner: String?, executor: LinuxExecutor): Boolean = when (executor) {
        // Only reject genuine cross-executor .l2s / .agclio-l2s metadata conflicts;
        // let the native executor handle everything else directly.
        LinuxExecutor.AGCLIO_RT -> metadata != "CREST" && metadata != "BURROW"
        LinuxExecutor.BURROW -> metadata != "CREST" && metadata != "AGCLIO_RT"
        LinuxExecutor.CREST -> metadata != "BURROW" && metadata != "AGCLIO_RT"
        LinuxExecutor.ROOT -> metadata != "CREST" && metadata != "BURROW" && metadata != "AGCLIO_RT"
    }

    // Changing an existing owner requires the exclusive settings/maintenance
    // path, even when the backing store is empty. Execution and diagnostics
    // only consume that decision; they must not silently take over a rootfs.
    fun acceptsLaunch(metadata: String, owner: String?, executor: LinuxExecutor): Boolean =
        (owner == null || owner == executor.name) && acceptsFormat(metadata, owner, executor)

    fun candidates(preference: LinuxExecutorPreference, owner: String?, metadata: String = "CLEAR"): List<LinuxExecutor> = when {
        preference == LinuxExecutorPreference.AUTO ->
            LinuxExecutor.entries.firstOrNull { it.name == owner }?.let(::listOf) ?: when (metadata) {
                "AGCLIO_RT" -> listOf(LinuxExecutor.AGCLIO_RT)
                "CREST" -> listOf(LinuxExecutor.CREST)
                else -> listOf(LinuxExecutor.AGCLIO_RT, LinuxExecutor.BURROW, LinuxExecutor.CREST)
            }
        preference == LinuxExecutorPreference.AGCLIO_RT -> listOf(LinuxExecutor.AGCLIO_RT)
        preference == LinuxExecutorPreference.CREST -> listOf(LinuxExecutor.CREST)
        preference == LinuxExecutorPreference.BURROW -> listOf(LinuxExecutor.BURROW)
        preference == LinuxExecutorPreference.ROOT -> listOf(LinuxExecutor.ROOT)
        else -> error("Unsupported Linux executor preference: $preference")
    }

    fun settingsFormatAvailable(metadata: String, owner: String?, preference: LinuxExecutorPreference): Boolean =
        if (preference == LinuxExecutorPreference.AUTO) {
            owner != "PROOT" && metadata in setOf("CLEAR", "AGCLIO_RT", "CREST", "BURROW")
        } else acceptsFormat(metadata, owner, candidates(preference, owner, metadata).single())

    fun settingsFormatRequiresMigration(metadata: String, preference: LinuxExecutorPreference): Boolean =
        when (metadata) {
            "CREST" -> preference in setOf(LinuxExecutorPreference.AGCLIO_RT, LinuxExecutorPreference.BURROW, LinuxExecutorPreference.ROOT)
            "BURROW" -> preference in setOf(LinuxExecutorPreference.AGCLIO_RT, LinuxExecutorPreference.CREST, LinuxExecutorPreference.ROOT)
            "LEGACY" -> true
            else -> false
        }

    fun settingsOptions(availability: LinuxExecutorAvailability, installed: Boolean):
        Map<LinuxExecutorPreference, LinuxExecutorSettingsOption> =
        LinuxExecutorPreference.entries.associateWith { preference ->
            val packaged = availability.arm64 && availability.rustPackaged &&
                if (preference == LinuxExecutorPreference.AUTO) {
                    LinuxExecutor.entries.any(availability::packaged)
                } else availability.packaged(candidates(preference, availability.executorOwner).single())
            val available = packaged && (!installed ||
                settingsFormatAvailable(availability.hardlinkMetadata, availability.executorOwner, preference))
            LinuxExecutorSettingsOption(packaged, available, !available && packaged && installed &&
                settingsFormatRequiresMigration(availability.hardlinkMetadata, preference))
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
                (requirements.sharedSdk || requirements.sharedTools.isNotEmpty()) && availability.libc != RuntimeLibc.GLIBC -> LinuxExecutorFailure.COMPONENT_MAPPING
                requirements.nativeHardlinks && executor in setOf(LinuxExecutor.AGCLIO_RT, LinuxExecutor.CREST, LinuxExecutor.BURROW) -> LinuxExecutorFailure.NATIVE_HARDLINKS
                else -> null
            }
            val result = if (failure != null) {
                val detail = if (failure == LinuxExecutorFailure.HARDLINK_METADATA &&
                    (availability.executorOwner == "PROOT" || availability.hardlinkMetadata == "PROOT"))
                    "PRoot is retired; this environment has not been changed" else null
                LinuxExecutorAttempt(executor, failure = failure, detail = detail)
            } else preflight(executor)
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
