package com.agclio.data.agent.opencode

import com.agclio.data.local.AgentPersistentStorage
import com.agclio.data.local.LocalServerManager
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.local.RustOpenCodeRuntime
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.session.RustBridgeControlStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/** A read-only UI projection. Runtime and connection identity must match the actual native receipt. */
data class OpenCodeStatusOwner(
    val profile: String, val runtimeId: String?, val transport: Pair<String, String>, val nativeGeneration: String?,
) {
    fun sameConnection(other: OpenCodeStatusOwner): Boolean = copy(nativeGeneration = null) == other.copy(nativeGeneration = null)
}

data class OpenCodeStatusReceipt(val owner: OpenCodeStatusOwner, val state: OpenCodeState, val status: OpenCodeStatus?)

fun projectOpenCodeStatus(owner: OpenCodeStatusOwner, status: OpenCodeStatus): OpenCodeStatusReceipt =
    OpenCodeStatusReceipt(owner, when {
        status.starting -> OpenCodeState.CHECKING
        status.running -> OpenCodeState.READY
        !status.installed -> OpenCodeState.NOT_INSTALLED
        !status.error.isNullOrBlank() -> OpenCodeState.ERROR
        else -> OpenCodeState.INACTIVE
    }, status)

fun scopedOpenCodeStatus(receipts: Map<OpenCodeStatusOwner, OpenCodeStatusReceipt>, owner: OpenCodeStatusOwner?): OpenCodeStatusReceipt? =
    owner?.let { receipts[it]?.takeIf { receipt -> receipt.owner == it } }

internal fun OpenCodeSessionFacade.captureOpenCodeStatusOwner(runtimeId: String? = null): OpenCodeStatusOwner? {
    val remote = AuthPreferences.isRemoteEndpoint()
    val profile = if (remote) AgentPersistentStorage.DEFAULT_PROFILE else AgentPersistentStorage.activeProfileOrNull(application) ?: return null
    val id = if (remote) null else runtimeId ?: RuntimeEnvironments.current(application).id
    val generation = if (id == null) null else RustOpenCodeRuntime.activeChatConnections(application)
        .firstOrNull { it.runtimeId == id && it.profile == profile }?.generation
    return OpenCodeStatusOwner(profile, id, RustBridgeControlStore.authProjectionScope(), generation)
}

internal fun OpenCodeSessionFacade.observeOpenCodeStatusOwner(): Flow<OpenCodeStatusOwner?> {
    val preferences = AuthPreferences.getInstance(application)
    return combine(listOf<Flow<Any?>>(RuntimeEnvironments.observeCurrent(application), AgentPersistentStorage.observeActiveProfile(application),
        RustOpenCodeRuntime.bindingRevision, LocalServerManager.rustHostStatus, preferences.observeBridgeEndpoints(),
        preferences.observeRemoteMode(), preferences.observeRemoteRequestHeaders())) { statusOwner() }.distinctUntilChanged()
}

private fun OpenCodeSessionFacade.publishStatus(receipt: OpenCodeStatusReceipt) {
    _statusReceipts.update { receipts -> (receipts - receipt.owner + (receipt.owner to receipt))
        .entries.toList().takeLast(8).associate { it.toPair() } }
}

internal suspend fun OpenCodeSessionFacade.refreshScopedOpenCodeStatus(showProgress: Boolean) {
    val origin = statusOwner() ?: return
    val previous = scopedOpenCodeStatus(_statusReceipts.value, origin)
    if (previous == null && showProgress) pendingStatusOwner.value = origin
    try {
        client.status().onSuccess { actual ->
        val current = statusOwner()?.takeIf { origin.sameConnection(it) && actual.nativeGeneration == it.nativeGeneration &&
            (actual.nativeGeneration == null || actual.nativeProfile == it.profile) }
            ?: return@onSuccess
        publishStatus(projectOpenCodeStatus(current, actual))
        if (actual.running) rustBackend.refreshSessions()
    }.onFailure { failure ->
        if (failure is CancellationException) throw failure
        val current = statusOwner()?.takeIf { it == origin } ?: return@onFailure
        // A transient read does not erase a same-owner confirmed status.
        val state = when {
            failure is OpenCodeUnavailableException && failure.disabled -> OpenCodeState.DISABLED
            failure is OpenCodeUnavailableException && failure.outdated -> OpenCodeState.OUTDATED
            scopedOpenCodeStatus(_statusReceipts.value, current) == null -> OpenCodeState.OFFLINE
            else -> return@onFailure
        }
        publishStatus(OpenCodeStatusReceipt(current, state, null))
        }
    } finally { pendingStatusOwner.compareAndSet(origin, null) }
}
