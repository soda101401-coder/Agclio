package com.agclio.data.session

import kotlinx.serialization.Serializable
import java.io.IOException

/** One Rust auth-catalog observation, retained with its transport authority. */
data class ScopedRustAuthCatalog internal constructor(
    internal val sharedScope: String? = null,
    internal val connectionKey: String? = null,
    internal val rows: Map<ProviderId, ProviderAuthStatus> = emptyMap(),
    internal val runtimeRows: Map<Triple<String, ProviderId, String>, ProviderAuthStatus> = emptyMap(),
    internal val observedProfile: String? = null,
    internal val catalogEpoch: Long? = null,
    internal val catalogRevision: Long = 0,
    val liveTransport: Boolean = false,
    internal val failedNativeRows: Map<Triple<String, ProviderId, String>, ProviderAuthStatus> = emptyMap(),
) {
    internal fun rowsFor(scope: String, connection: String): Map<ProviderId, ProviderAuthStatus> =
        rows.takeIf { sharedScope == scope && connectionKey == connection }.orEmpty()

    internal fun runtimeRowsFor(scope: String, connection: String) =
        runtimeRows.takeIf { sharedScope == scope && connectionKey == connection }.orEmpty()

    internal fun controlRow(scope: String, connection: String, profile: String, provider: ProviderId, runtime: String?) =
        if (runtime == null) rowsFor(scope, connection)[provider]?.takeIf { it.profile == profile && it.runtimeId == null }
        else runtimeRowsFor(scope, connection)[Triple(profile, provider, runtime)]

    internal fun visibleRow(scope: String, connection: String, provider: ProviderId, profile: String?, runtimeId: String?): ProviderAuthStatus? {
        val normalizedProfile = profile?.removePrefix("shared:")
        if (runtimeId != null) {
            return normalizedProfile?.let { controlRow(scope, connection, it, provider, runtimeId) }
        }
        return rowsFor(scope, connection)[provider]?.takeIf {
            it.runtimeId == null && (normalizedProfile == null || it.profile == normalizedProfile)
        }
    }

}


internal data class AuthCatalogOwner(val scope: Pair<String, String>, val profile: String?)

@Serializable
internal data class AuthCatalogFrame(
    val profile: String,
    val bridgeEpoch: Long,
    val revision: Long,
    val statuses: List<ProviderAuthStatus>,
    val preflight: PreflightResponse? = null,
)

internal class AuthCatalogDisconnected(val retryable: Boolean) : IOException()

/** Complete profile snapshots replace only their own authority. No timestamp
 * guessing: a lower revision cannot repaint a newer native receipt. */
internal fun reduceAuthCatalogFrame(previous: ScopedRustAuthCatalog, owner: AuthCatalogOwner, frame: AuthCatalogFrame): ScopedRustAuthCatalog? {
    if (frame.profile != owner.profile || frame.statuses.any { it.profile != frame.profile } ||
        frame.bridgeEpoch <= 0 || frame.revision < 0) return null
    val sameOwner = previous.sharedScope == owner.scope.first && previous.connectionKey == owner.scope.second &&
        previous.observedProfile == owner.profile
    if (sameOwner && previous.catalogEpoch == frame.bridgeEpoch &&
        (frame.revision < previous.catalogRevision || previous.liveTransport && frame.revision == previous.catalogRevision)) return null
    val rows = frame.statuses.filter { it.runtimeId == null }.associateBy { it.provider }
    val runtimeRows = frame.statuses.mapNotNull { row ->
        row.runtimeId?.let { Triple(row.profile, row.provider, it) to row }
    }.toMap()
    val suppressed = if (sameOwner && previous.catalogEpoch == frame.bridgeEpoch)
        previous.failedNativeRows.filter { (key, failed) -> runtimeRows[key] == failed }
        else emptyMap()
    return ScopedRustAuthCatalog(owner.scope.first, owner.scope.second, rows, runtimeRows - suppressed.keys,
        observedProfile = owner.profile, catalogEpoch = frame.bridgeEpoch, catalogRevision = frame.revision,
        liveTransport = true, failedNativeRows = suppressed)
}
