package com.agclio.data.local

enum class LinuxExecutorPreference { AUTO, AGCLIO_RT, CREST, BURROW, ROOT;
    companion object {
        val selectable = listOf(AUTO, AGCLIO_RT, ROOT)
    }
}
enum class LinuxExecutorMode { AGCLIO_RT_NORMAL, ROOT_NORMAL }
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
data class LinuxExecutorAvailability(
    val rootfsInstalled: Boolean, val arm64: Boolean, val rustPackaged: Boolean,
    val hardlinkMetadata: String,
    val abi: String?, val api: Int, val kernel: String?, val pageSize: Long?,
    val image: String?, val libc: RuntimeLibc,
    val executorOwner: String? = null,
    val rootPackaged: Boolean = false,
    val agclioRtPackaged: Boolean = false
) {
    fun packaged(executor: LinuxExecutor) = when (executor) {
        LinuxExecutor.AGCLIO_RT -> agclioRtPackaged
        LinuxExecutor.CREST -> false
        LinuxExecutor.BURROW -> false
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
    val availability: LinuxExecutorAvailability, val attempt: LinuxExecutorAttempt
) {
    val selected get() = attempt.takeIf { it.failure == null && it.mode != null }
    val executor get() = selected?.executor
    val reason: String get() = when {
        selected == null -> attempt.executor.id + ": " + attempt.failure + " " + attempt.detail.orEmpty()
        preference == LinuxExecutorPreference.AUTO -> "Automatic preference: " + selected?.executor?.title
        else -> "Explicit preference"
    }
}

internal object LinuxExecutorSelector {
    // Preferences and filesystem ownership are persisted separately. Treat the
    // retired preference as AUTO, never the retired filesystem owner as unowned.
    fun savedPreference(value: String): LinuxExecutorPreference {
        val normalized = value.trim().uppercase(java.util.Locale.ROOT)
        if (normalized.isEmpty() || normalized in setOf("PROOT", "CREST", "BURROW")) return LinuxExecutorPreference.AUTO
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
        LinuxExecutor.AGCLIO_RT -> metadata in setOf("CLEAR", "AGCLIO_RT")
        LinuxExecutor.BURROW, LinuxExecutor.CREST -> false
        LinuxExecutor.ROOT -> metadata != "CREST" && metadata != "BURROW" && metadata != "AGCLIO_RT"
    }

    // Changing an existing owner requires the exclusive settings/maintenance
    // path, even when the backing store is empty. Execution and diagnostics
    // only consume that decision; they must not silently take over a rootfs.
    fun acceptsLaunch(metadata: String, owner: String?, executor: LinuxExecutor): Boolean =
        (owner == null || owner == executor.name) && acceptsFormat(metadata, owner, executor)

    fun requestedExecutor(preference: LinuxExecutorPreference): LinuxExecutor = when (preference) {
        LinuxExecutorPreference.AUTO, LinuxExecutorPreference.AGCLIO_RT -> LinuxExecutor.AGCLIO_RT
        LinuxExecutorPreference.ROOT -> LinuxExecutor.ROOT
        LinuxExecutorPreference.CREST -> LinuxExecutor.CREST
        LinuxExecutorPreference.BURROW -> LinuxExecutor.BURROW
    }

    fun settingsFormatAvailable(metadata: String, owner: String?, preference: LinuxExecutorPreference): Boolean =
        if (preference !in LinuxExecutorPreference.selectable) false
        else if (preference == LinuxExecutorPreference.AUTO) {
            acceptsLaunch(metadata, owner, LinuxExecutor.AGCLIO_RT)
        } else if (metadata in setOf("PROOT", "MANAGED", "UNKNOWN")) false
        else acceptsFormat(metadata, owner, requestedExecutor(preference))

    fun settingsFormatRequiresMigration(metadata: String, preference: LinuxExecutorPreference): Boolean =
        when (metadata) {
            "CREST" -> preference in setOf(LinuxExecutorPreference.AGCLIO_RT, LinuxExecutorPreference.ROOT)
            "BURROW" -> preference in setOf(LinuxExecutorPreference.AGCLIO_RT, LinuxExecutorPreference.ROOT)
            "LEGACY" -> preference in setOf(LinuxExecutorPreference.AGCLIO_RT, LinuxExecutorPreference.ROOT)
            else -> false
        }

    fun settingsOptions(availability: LinuxExecutorAvailability, installed: Boolean):
        Map<LinuxExecutorPreference, LinuxExecutorSettingsOption> =
        LinuxExecutorPreference.selectable.associateWith { preference ->
            val packaged = availability.arm64 && availability.rustPackaged &&
                availability.packaged(requestedExecutor(preference))
            val available = packaged && (!installed ||
                settingsFormatAvailable(availability.hardlinkMetadata, availability.executorOwner, preference))
            LinuxExecutorSettingsOption(packaged, available, !available && packaged && installed &&
                settingsFormatRequiresMigration(availability.hardlinkMetadata, preference))
        }

    /** Preflight only; no user argv or execution handle enters selection. */
    fun select(availability: LinuxExecutorAvailability, preference: LinuxExecutorPreference,
        requirements: LinuxExecutorRequirements, preflight: (LinuxExecutor) -> LinuxExecutorAttempt): LinuxExecutorSelection {
        val executor = requestedExecutor(preference)
        val failure = when {
            !availability.rootfsInstalled -> LinuxExecutorFailure.ROOTFS_MISSING
            !availability.arm64 -> LinuxExecutorFailure.HOST_ABI
            !availability.rustPackaged -> LinuxExecutorFailure.SUPERVISOR_MISSING
            executor in setOf(LinuxExecutor.CREST, LinuxExecutor.BURROW) -> LinuxExecutorFailure.EXECUTOR_MISSING
            !acceptsLaunch(availability.hardlinkMetadata, availability.executorOwner, executor) -> LinuxExecutorFailure.HARDLINK_METADATA
            !availability.packaged(executor) -> LinuxExecutorFailure.EXECUTOR_MISSING
            (requirements.sharedSdk || requirements.sharedTools.isNotEmpty()) && availability.libc != RuntimeLibc.GLIBC -> LinuxExecutorFailure.COMPONENT_MAPPING
            requirements.nativeHardlinks && executor == LinuxExecutor.AGCLIO_RT -> LinuxExecutorFailure.NATIVE_HARDLINKS
            else -> null
        }
        val result = if (failure != null) {
            val detail = if (failure == LinuxExecutorFailure.HARDLINK_METADATA &&
                (availability.executorOwner in setOf("PROOT", "CREST", "BURROW") ||
                 availability.hardlinkMetadata in setOf("PROOT", "CREST", "BURROW")))
                "The previous executor is retired; select Agclio-RT in settings to review migration. Existing files have not been changed" else null
            LinuxExecutorAttempt(executor, failure = failure, detail = detail)
        } else preflight(executor)
        require(result.executor == executor)
        return LinuxExecutorSelection(preference, requirements, availability, result)
    }
}
