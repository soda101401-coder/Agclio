package ai.antigem.ui.chat

import ai.antigem.data.daemon.IdeDaemonManager
import java.util.UUID

internal data class ScreenshotDraftTarget(
    val focus: Pair<String?, Long>,
    val destination: SendOriginSnapshot,
    val sessionId: String?,
    val createdAt: Long?,
    val workingDirectory: String?,
    val cloudProject: String?,
    val paseoWorkspace: String?,
    val draftAgent: String?,
    val draftWorkspace: String?,
    val writable: Boolean,
)

internal data class ScreenshotPickerRequest(
    val token: String = UUID.randomUUID().toString(),
    val target: ScreenshotDraftTarget,
) {
    fun matches(callbackToken: String?, current: ScreenshotDraftTarget): Boolean =
        token == callbackToken && target.writable && target == current
}

internal fun ChatViewModel.screenshotDraftTarget(): ScreenshotDraftTarget {
    val chat = store.currentConversation.value
    return ScreenshotDraftTarget(
        attachmentFocus(), currentSendOrigin().snapshot().copy(attachmentIds = emptySet()),
        chat?.sessionId, chat?.createdAt, chat?.workingDirectory, chat?.cloudProjectId, chat?.paseoWorkspaceId,
        newChatAgent.value.name.takeIf { chat == null },
        IdeDaemonManager.activeProject.value?.path.takeIf { chat == null },
        chat?.readOnly != true,
    )
}
