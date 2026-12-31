package com.agclio.data.agent.team

import com.agclio.data.local.RuntimeBridgeHooks.BrowserSessionOwner

internal data class DotBrowserCandidate(val memberId: String, val owner: BrowserSessionOwner, val active: Boolean)

/** Do not infer a responsible agent from recency: use the configured owner or a unique active turn. */
internal fun chooseDotBrowserOwner(candidates: List<DotBrowserCandidate>, preferredMember: String?): BrowserSessionOwner? =
    if (preferredMember != null) candidates.singleOrNull { it.memberId == preferredMember }?.owner
    else candidates.singleOrNull { it.active }?.owner

internal fun TeamNativeOwner.browserOwner(bridgeGeneration: String): BrowserSessionOwner? {
    val runtime = runtimeId?.takeIf { it.isNotBlank() } ?: return null
    val nativeGeneration = (generation ?: executionId)?.takeIf { it.isNotBlank() } ?: return null
    if (bridgeGeneration.isBlank() || profile.isBlank() || provider.isBlank() || conversationId.isBlank()) return null
    return BrowserSessionOwner(profile, provider, runtime, conversationId, nativeGeneration, bridgeGeneration)
}
