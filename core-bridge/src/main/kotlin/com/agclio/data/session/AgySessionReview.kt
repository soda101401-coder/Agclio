package com.agclio.data.session

import com.agclio.data.remote.services.AgyTrajectoryReview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.*

/** An Android view can render native review, but Rust alone resolves and talks to the Hub. */
data class AgyReviewOwner(val key: SessionKey, val bridgeEpoch: Long, val runtimeId: String, val generation: Long)

private fun SessionSnapshot.agyReviewOwner(): AgyReviewOwner? {
    val agy = (nativeExt as? JsonObject)?.get("agyHub") as? JsonObject ?: return null
    val runtimeId = (agy["runtimeId"] as? JsonPrimitive)?.contentOrNull ?: return null
    val generation = (agy["generation"] as? JsonPrimitive)?.longOrNull ?: return null
    return AgyReviewOwner(key, bridgeEpoch, runtimeId, generation)
}

fun RustAgentChatBackend.observeAgyReviewOwner(conversationId: String): Flow<AgyReviewOwner?> =
    observeFocusedSnapshot(conversationId).map { it?.agyReviewOwner() }.distinctUntilChanged()

internal suspend fun RustAgentChatBackend.agyOwnedNativeAction(
    expected: AgyReviewOwner, action: String, params: JsonObject = buildJsonObject {},
): JsonElement {
    val owner = checkNotNull(focus?.takeIf(::isCurrentFocus))
    check(owner.key == expected.key && owner.key.provider == ProviderId.AGY)
    val conversationId = owner.key.conversationId
    suspend fun verifyOwner() {
        check(isCurrentFocus(owner) && observeAgyReviewOwner(conversationId).first() == expected) {
            "AGY 会话或执行环境已切换，请重新读取。"
        }
    }
    verifyOwner()
    val receipt = client.nativeAction(
        owner.key, action,
        buildJsonObject {
            params.forEach { (name, value) -> put(name, value) }
            put("generation", expected.generation)
        },
        extraHeaders = headersForSession(owner.key), runtimeId = expected.runtimeId,
        mayDispatch = { isCurrentFocus(owner) }, prepareHostTransport = false,
    ).getOrThrow()
    verifyOwner()
    return receipt
}

suspend fun RustAgentChatBackend.readAgySessionReview(expected: AgyReviewOwner): AgyTrajectoryReview.Snapshot =
    AgyTrajectoryReview.fromRust(expected.key.conversationId, agyOwnedNativeAction(expected,
        "GetTrajectoryFileDiffs", buildJsonObject { put("includeTurnMetadata", true) }))
