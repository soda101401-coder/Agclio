package ai.antigem.data.local

import ai.antigem.domain.model.AgentKind
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Token-keyed active usage-intent lease table for local CLI providers.
 *
 * Separate UI surfaces (chat focus, model settings pages, ACP detail pages) acquire
 * independent tokens so nested screens never clobber one another on dispose.
 * Published to Rust via HostActivity.protectedProviders so the CLI reaper never
 * reclaims a provider while the user is actively using or configuring it.
 */
object ProviderFocusLeaseStore {
    data class Lease(
        val token: String,
        val provider: String,
        val runtimeId: String,
        val reason: String,
    )

    private val leases = MutableStateFlow<Map<String, Lease>>(emptyMap())
    val activeLeases: StateFlow<Map<String, Lease>> = leases.asStateFlow()

    fun providerWireId(agent: AgentKind): String = agent.name.lowercase(Locale.ROOT)

    fun acquire(token: String, provider: String, runtimeId: String, reason: String) {
        val normalized = provider.trim().lowercase(Locale.ROOT)
        if (token.isBlank() || normalized.isEmpty()) return
        val next = Lease(token = token, provider = normalized, runtimeId = runtimeId, reason = reason)
        var changed = false
        leases.update { current ->
            if (current[token] == next) {
                current
            } else {
                changed = true
                current + (token to next)
            }
        }
        if (changed) LocalAgentLifecycleSignal.changed()
    }

    fun release(token: String) {
        if (token.isBlank()) return
        var changed = false
        leases.update { current ->
            if (token !in current) {
                current
            } else {
                changed = true
                current - token
            }
        }
        if (changed) LocalAgentLifecycleSignal.changed()
    }

    fun protectedProviders(runtimeId: String? = null): List<String> =
        leases.value.values
            .asSequence()
            .filter { lease ->
                runtimeId == null || lease.runtimeId.isEmpty() || lease.runtimeId == runtimeId
            }
            .map { it.provider }
            .distinct()
            .sorted()
            .toList()

    fun isProtected(provider: String, runtimeId: String? = null): Boolean {
        val normalized = provider.trim().lowercase(Locale.ROOT)
        return leases.value.values.any { lease ->
            lease.provider == normalized &&
                (runtimeId == null || lease.runtimeId.isEmpty() || lease.runtimeId == runtimeId)
        }
    }
}
