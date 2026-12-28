package com.agclio.data.agent.acp

import com.agclio.data.session.AuthPhase
import com.agclio.data.session.ProviderAuthStatus
import com.agclio.data.session.ProviderId

data class AcpCatalogResult(
    val catalog: List<AcpCatalogEntry>,
    val registryAvailable: Boolean,
)

/** Owner of a Rust AGY auth observation, not a login eligibility gate. */
data class AgyAcpAccountOwner(val profile: String, val runtimeId: String, val transport: Pair<String, String>, val remote: Boolean = false)

data class AgyAcpAccount(
    val runtimeId: String,
    val state: String?,
    val email: String?,
    val offersGoogleLogin: Boolean,
    val canLogout: Boolean,
    val version: String?,
    val verifiedSession: Boolean = false,
    val verificationError: String? = null,
    val offersEnterpriseLogin: Boolean = false,
    val owner: AgyAcpAccountOwner? = null,
    val observedAtMs: Long = 0L,
)

/** Only native receipts from this exact profile, runtime and bridge generation may be shown. */
fun projectAgyAcpAccount(owner: AgyAcpAccountOwner, status: ProviderAuthStatus?): AgyAcpAccount {
    val own = status?.takeIf { it.provider == ProviderId.AGY && it.profile == owner.profile.removePrefix("shared:") &&
        (it.runtimeId == owner.runtimeId || owner.remote && it.runtimeId == null) }
    val signedIn = own?.phase == AuthPhase.SIGNED_IN
    return AgyAcpAccount(owner.runtimeId, when (own?.phase) {
        AuthPhase.SIGNED_IN -> "authenticated"
        AuthPhase.SIGNED_OUT, AuthPhase.EXPIRED -> "unauthenticated"
        else -> "unknown"
    }, email = if (signedIn) own?.email ?: own?.accountLabel else null,
        offersGoogleLogin = !signedIn && !owner.remote, canLogout = signedIn, version = null,
        verifiedSession = signedIn, verificationError = own?.error, owner = owner,
        observedAtMs = own?.updatedAtMs ?: 0L)
}

fun visibleAgyAcpAccount(owner: AgyAcpAccountOwner, cached: AgyAcpAccount?, status: ProviderAuthStatus?): AgyAcpAccount? {
    val prior = cached?.takeIf { it.owner == owner && it.runtimeId == owner.runtimeId }
    val own = status?.takeIf { it.provider == ProviderId.AGY && it.profile == owner.profile.removePrefix("shared:") &&
        (it.runtimeId == owner.runtimeId || owner.remote && it.runtimeId == null) }
    return if (own != null && (prior == null || own.updatedAtMs > prior.observedAtMs || own.updatedAtMs == prior.observedAtMs && prior.state == "unknown")) projectAgyAcpAccount(owner, own) else prior
}

