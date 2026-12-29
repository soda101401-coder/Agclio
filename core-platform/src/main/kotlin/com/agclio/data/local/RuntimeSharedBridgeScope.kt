package com.agclio.data.local

import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow

/** Session-host scope for the one Service-owned bridge in this process.
 * Ordinary app processes still use their own user configuration. The private
 * service receives a fresh observation without reading another process's
 * SharedPreferences cache. No token, account data or remote host address. */
internal object RuntimeSharedBridgeScope {
    data class Selection(
        val profile: String,
        val runtimeId: String,
        val installed: Boolean,
        val installIdentity: String?,
        val executor: LinuxExecutorPreference,
        val executorRevision: Long,
        val foreground: Boolean,
        val pressure: Boolean,
        val backgroundSince: Long?,
        val clientOsWork: Boolean,
        val memoryPolicy: RuntimeBridgeHooks.NativeMemoryPolicy?,
        val focusedProvider: String? = null,
        val protectedProviders: List<String> = emptyList(),
    ) {
        fun runtime(context: Context): RuntimeEnvironment {
            val distro = LinuxTerminalRuntime.entries.singleOrNull { runtimeId == "app:linux:${it.container}" }
                ?: error("Android local Bridge requires a Linux environment selection")
            return RuntimeEnvironments.independentLinux(context, distro, executor)
        }

        fun confirm(context: Context) {
            val target = runtime(context) as RuntimeEnvironment.IndependentLinux
            check(target.isInstalled == installed &&
                LinuxMaintenanceTransaction.environmentIdentity(context, target.distro) == installIdentity) {
                "Android Host runtime installation changed"
            }
        }
    }

    val selected = MutableStateFlow<Selection?>(null)
    fun receive(data: Bundle, previous: Selection? = null): Selection {
        val profile = checkNotNull(data.getString("bridgeProfile"))
        check(profile == AgentPersistentStorage.normalizeProfile(profile))
        val revision = data.getLong("bridgeExecutorRevision", -1)
        check(revision >= 0)
        val identity = data.getString("bridgeInstallIdentity")
        val installed = data.getBoolean("bridgeInstalled")
        if (installed) check(!identity.isNullOrBlank()) { "Android Host installation identity is unavailable" }
        val foreground = data.getBoolean("bridgeForeground")
        return Selection(profile, checkNotNull(data.getString("bridgeRuntimeId")), installed, identity,
            LinuxExecutorPreference.valueOf(checkNotNull(data.getString("bridgeExecutor"))), revision, foreground,
            data.getBoolean("bridgePressure"),
            runtimeBackgroundSince(foreground, previous?.backgroundSince, SystemClock.elapsedRealtime()),
            data.getBoolean("bridgeClientOsWork"),
            data.getStringArrayList("bridgeMemoryModels")?.takeIf {
                it.size in 1..24 && it.all { value -> value.length in 1..256 && value.none(Char::isISOControl) }
            }?.let { models ->
                val agents = data.getStringArrayList("bridgeMemoryAgents").orEmpty()
                RuntimeBridgeHooks.NativeMemoryPolicy(models.toList(), agents.filter {
                    it.matches(Regex("[a-z_]{1,32}"))
                }.toSet())
            }, data.getString("bridgeFocusedProvider"),
            data.getStringArrayList("bridgeProtectedProviders").orEmpty().distinct())
    }

    fun capture(context: Context): Bundle {
        check(!com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint()) { "Remote mode does not own the Android Bridge" }
        val app = context.applicationContext
        val selected = RuntimeEnvironments.current(app) as? RuntimeEnvironment.IndependentLinux
            ?: error("Android local Bridge requires a Linux environment selection")
        val profile = AgentPersistentStorage.configuredProfile(app)
        val window = LocalAgentLifecycleSignal.window.value
        return Bundle().apply {
            putString("bridgeRuntimeId", selected.id)
            putString("bridgeProfile", profile)
            putString("bridgeInstallIdentity", LinuxMaintenanceTransaction.environmentIdentity(app, selected.distro))
            putBoolean("bridgeInstalled", selected.isInstalled)
            putString("bridgeExecutor", LinuxEnvironmentManager.executorPreference(app, selected.distro).name)
            putLong("bridgeExecutorRevision", LinuxEnvironmentManager.executorChanges.value)
            putBoolean("bridgeForeground", window.foreground)
            putBoolean("bridgePressure", window.pressure)
            val focus = LocalAgentLifecycleSignal.focus.value?.takeIf {
                it.profile == profile && it.runtimeId == selected.id && !it.remote
            }
            putString("bridgeFocusedProvider", focus?.agent?.let(ProviderFocusLeaseStore::providerWireId))
            putStringArrayList("bridgeProtectedProviders", ArrayList(ProviderFocusLeaseStore.protectedProviders(selected.id)))
            // The sending process owns only its physical Android work/admission;
            // native Agent activity is already authoritative in Rust.
            putBoolean("bridgeClientOsWork", processOwnedAndroidWork())
            RuntimeBridgeHooks.readNativeMemoryPolicy(app)?.let { policy ->
                putStringArrayList("bridgeMemoryModels", ArrayList(policy.models))
                putStringArrayList("bridgeMemoryAgents", ArrayList(policy.writingAgents))
            }
        }
    }

    fun background() {
        val old = selected.value ?: return
        selected.value = old.copy(foreground = false, clientOsWork = false,
            backgroundSince = runtimeBackgroundSince(false, old.backgroundSince, SystemClock.elapsedRealtime()))
    }
}
