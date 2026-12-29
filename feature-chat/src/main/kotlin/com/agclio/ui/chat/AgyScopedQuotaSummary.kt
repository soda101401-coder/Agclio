package com.agclio.ui.chat

import com.agclio.data.local.LocalServerManager
import com.agclio.data.session.AuthPhase
import com.agclio.data.session.ProviderAuthStatus
import com.agclio.data.session.ProviderId
import com.agclio.data.session.RustBridgeControlStore
import com.agclio.data.session.SessionRuntimeJson
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.QuotaSummaryResponse
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement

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
    val generation = (ext?.get("generation") as? JsonPrimitive)?.contentOrNull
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
                val receipt = (snap?.nativeExt as? JsonObject)?.get("agyQuotaRefresh") as? JsonObject
                if (snap == null || receipt == null) null else Triple(snap.key, snap.bridgeEpoch, receipt)
            }.distinctUntilChanged().collectLatest { observation ->
                val (key, _, receipt) = observation ?: return@collectLatest
                val runtime = (receipt["runtimeId"] as? JsonPrimitive)?.contentOrNull ?: return@collectLatest
                val generation = (receipt["generation"] as? JsonPrimitive)?.contentOrNull ?: return@collectLatest
                fun current() = rustBackend.currentConversation.value?.id == key.conversationId &&
                    nativeRuntimeId(key.conversationId) == runtime &&
                    ((rustBackend.nativeExt.value as? JsonObject)?.get("agyHub") as? JsonObject)?.let {
                        (it["generation"] as? JsonPrimitive)?.contentOrNull == generation
                    } == true
                if (current()) RustBridgeControlStore.readScopedAuthStatus(ProviderId.AGY, runtime, key.profile,
                    probe = false, mayPublish = ::current)
            }
    }
    scope.launch {
        LocalServerManager.agyHubStatuses
            .map { statuses ->
                val runtime = accountRuntimeId() ?: return@map null
                statuses[runtime]?.takeIf { it.phase == LocalServerManager.AgyHubPreviewPhase.READY }?.let {
                    Triple(runtime, it.generation, it.accountRevision)
                }
            }
            .distinctUntilChanged()
            .collect { ready ->
                if (ready != null) checkAgyAuthStatus(userInitiated = false)
            }
    }
}
