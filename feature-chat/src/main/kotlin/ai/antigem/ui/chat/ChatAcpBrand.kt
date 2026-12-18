package ai.antigem.ui.chat

import ai.antigem.data.agent.acp.AcpProvider
import ai.antigem.domain.model.Conversation

internal data class ChatAcpBrand(
    val registryId: String?,
    val name: String,
    val iconUrl: String?,
)

/** A custom ACP conversation's route kind is not its brand. Resolve it from the saved provider instead. */
internal fun Conversation.acpBrand(providers: List<AcpProvider>): ChatAcpBrand? {
    val id = acpProvider?.takeIf { it.isNotBlank() } ?: return null
    if (id.equals(agent.name, ignoreCase = true)) return null
    val provider = providers.firstOrNull { it.id == id }
    return ChatAcpBrand(
        registryId = provider?.registryId ?: id,
        name = provider?.name?.takeIf { it.isNotBlank() }
            ?: acpProviderName?.takeIf { it.isNotBlank() }
            ?: "ACP",
        iconUrl = provider?.iconUrl,
    )
}
