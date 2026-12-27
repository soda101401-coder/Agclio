package ai.antigem.ui.chat

import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.remote.services.AgyHubPinnedOperation
import ai.antigem.data.session.prepareAgyVoiceConversation
import ai.antigem.data.session.followAgyVoiceConversation
import ai.antigem.domain.model.AgentKind

internal suspend fun AgySessionFacade.ensureCascadeStartedForVoice(conversationId: String, onCreated: (String) -> Unit = {}): Result<AgySessionFacade.NativeVoiceStart> = runCatching {
    val cid = conversationId.trim()
    val conv = (rustBackend.currentConversation.value?.takeIf { it.id == cid }
        ?: rustBackend.conversations.value.firstOrNull { it.id == cid })
        ?.takeIf { cid.isNotBlank() && it.agent == AgentKind.AGY && it.acpProvider == null }
        ?: throw IllegalStateException("Open an AGY Hub chat before starting native voice.")
    if (conv.isCloud || !conv.cloudProjectId.isNullOrBlank()) {
        throw IllegalStateException("cloud_chat_no_voice")
    }
    val manager = LocalServerManager
    val local = manager.ownsAgyHub()
    val target = if (local) {
        if (rustBackend.isDraft(cid)) RuntimeEnvironments.current(application).id
        else nativeRuntimeId(cid) ?: RuntimeEnvironments.current(application).id
    } else null
    if (local && target != null && manager.currentAgyHubRpcBinding(target) == null) {
        manager.prepareLocalChatHost(application)
        manager.prepareAgyChat(application, target)
    }
    val pinned = AgyHubPinnedOperation.capture(target)
    val localBinding = if (local) {
        checkNotNull(target?.let { manager.currentAgyHubRpcBinding(it) }) { "AGY Hub instance is unavailable." }
    } else null
    val nativeId = rustBackend.prepareAgyVoiceConversation(cid, target, onCreated)
    pinned.verify()
    val hubUrl = localBinding?.let { "http://127.0.0.1:${it.port}" } ?: activeHubUrl(nativeId)
    AgySessionFacade.NativeVoiceStart(
        conversationId = nativeId,
        localBinding = localBinding,
        hubUrl = hubUrl,
        isCurrent = { runCatching { pinned.verify() }.isSuccess },
    )
}

internal suspend fun AgySessionFacade.followVoiceConversation(from: String, to: String, mayBind: () -> Boolean, onBound: (String) -> Unit): Boolean =
    rustBackend.followAgyVoiceConversation(from, to, mayBind, onBound)

