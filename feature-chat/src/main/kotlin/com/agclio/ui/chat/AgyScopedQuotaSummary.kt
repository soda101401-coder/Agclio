package com.agclio.ui.chat

import com.agclio.data.local.LocalServerManager
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.session.AuthPhase
import com.agclio.data.session.draftCloudTransportRuntimeId
import com.agclio.data.session.ProviderAuthStatus
import com.agclio.data.session.ProviderId
import com.agclio.data.session.RustBridgeControlStore
import com.agclio.data.session.SessionRuntimeJson
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.QuotaSummaryResponse
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.longOrNull

/** The grouped model selector consumes the same account receipt as the composer. */
internal fun projectScopedAgyQuotaSummary(
    status: ProviderAuthStatus?,
    expectedGeneration: String?,
    verifiedLegacy: QuotaSummaryResponse?,
    legacyEmail: String?,
): QuotaSummaryResponse? {
    if (status == null) return verifiedLegacy
    if (status.provider != ProviderId.AGY || status.phase != AuthPhase.SIGNED_IN) return null
    val ext = status.nativeExt as? JsonObject
    val generation = status.resolvedGeneration
    if (expectedGeneration != null && generation != expectedGeneration) return null
    // The already verified account response may advance before the catalog's next receipt.
    // Do not let its predecessor's account-wide cache override that account.
    if (!legacyEmail.isNullOrBlank() && !status.email.isNullOrBlank() &&
        !status.email.equals(legacyEmail, ignoreCase = true)) return verifiedLegacy
    val summary = ext?.get("agyQuotaSummary")
    if (summary != null) return runCatching {
        SessionRuntimeJson.decodeFromJsonElement<QuotaSummaryResponse>(summary)
    }.getOrNull()
    // Only old catalog revisions may use the already confirmed pre-refresh projection.
    return verifiedLegacy.takeIf {
        !legacyEmail.isNullOrBlank() && status.email?.equals(legacyEmail, ignoreCase = true) == true
    }
}

/** A native transport receipt, independent of OAuth and quota observations. */
internal data class ReadyAgyHubOwner(
    val runtimeId: String,
    val hostGeneration: String?,
    val generation: Long?,
    val accountRevision: Long,
)

internal fun observeReadyAgyHubOwners(
    statuses: Flow<Map<String, LocalServerManager.AgyHubPreviewStatus>>,
    historyRuntime: Flow<String?>,
    accountRuntime: () -> String?,
): Flow<Pair<ReadyAgyHubOwner?, ReadyAgyHubOwner?>> = combine(statuses, historyRuntime) { rows, history ->
    fun ready(runtime: String?): ReadyAgyHubOwner? = runtime?.let { id ->
        rows[id]?.takeIf { it.phase == LocalServerManager.AgyHubPreviewPhase.READY }?.let {
            ReadyAgyHubOwner(id, it.hostGeneration, it.generation, it.accountRevision)
        }
    }
    ready(accountRuntime()) to ready(history)
}.distinctUntilChanged()

/** Keep AGY account/models/quotas synchronized when the active local Hub becomes ready or refreshes. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun AgySessionFacade.observeNativeAccountSync() {
    scope.launch {
        rustBackend.currentConversation.map {
            it?.takeIf { c -> c.agent == AgentKind.AGY && c.acpProvider == null && !rustBackend.isDraft(c.id) }?.id
        }
            .distinctUntilChanged().flatMapLatest { id ->
                if (id == null) flowOf(null) else rustBackend.observeFocusedSnapshot(id)
            }.map { snap ->
                val receipt = snap?.canonicalMeta?.chatChrome?.let { it.agyQuotaRefresh }
                    ?: ((snap?.nativeExt as? JsonObject)?.get("agyQuotaRefresh") as? JsonObject)?.let { raw ->
                        com.agclio.data.session.CanonicalAgyQuotaRefresh(
                            runtimeId = (raw["runtimeId"] as? JsonPrimitive)?.contentOrNull,
                            generation = (raw["generation"] as? JsonPrimitive)?.contentOrNull,
                            turnId = (raw["turnId"] as? JsonPrimitive)?.contentOrNull,
                            updatedAtMs = (raw["updatedAtMs"] as? JsonPrimitive)?.longOrNull,
                        )
                    }
                if (snap == null || receipt == null) null else Triple(snap.key, snap.bridgeEpoch, receipt)
            }.distinctUntilChanged().collectLatest { observation ->
                val (key, _, receipt) = observation ?: return@collectLatest
                val runtime = receipt.runtimeId ?: return@collectLatest
                val generation = receipt.generation ?: return@collectLatest
                fun current() = rustBackend.currentConversation.value?.id == key.conversationId &&
                    nativeRuntimeId(key.conversationId) == runtime &&
                    rustBackend.currentAgyHubOwner()?.generation == generation
                if (current()) RustBridgeControlStore.readScopedAuthStatus(ProviderId.AGY, runtime, key.profile,
                    probe = false, mayPublish = ::current)
            }
    }
    scope.launch {
        // Catalog reads use the selected environment (or an explicitly scoped
        // Cloud draft), not the account runtime of an unrelated open conversation.
        val historyRuntime = combine(
            RuntimeEnvironments.observeCurrent(application).map { it.id }.distinctUntilChanged(),
            rustBackend.currentConversation,
        ) { selected, conversation ->
            if (!LocalServerManager.ownsAgyHub()) null else {
                val cloudDraft = conversation?.takeIf {
                    it.agent == AgentKind.AGY && it.acpProvider == null && it.isCloud && rustBackend.isDraft(it.id)
                }
                cloudDraft?.id?.let(rustBackend::draftCloudTransportRuntimeId) ?: selected
            }
        }
        var lastAccount: ReadyAgyHubOwner? = null
        var lastHistory: ReadyAgyHubOwner? = null
        observeReadyAgyHubOwners(LocalServerManager.agyHubStatuses, historyRuntime, ::accountRuntimeId)
            .collect { (account, history) ->
                if (account != null && account != lastAccount) checkAgyAuthStatus(userInitiated = false)
                if (history != null && history != lastHistory) {
                    // The application/Rust host may already have answered a cold
                    // directory read before AGY Hub entered READY. Re-read now
                    // without waiting for login, sending a message or opening history.
                    rustBackend.refreshSessions()
                    refreshCloudHistoryIfEnabled()
                }
                lastAccount = account
                lastHistory = history
            }
    }
}
