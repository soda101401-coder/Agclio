package ai.antigem.data.agent.dsh

import ai.antigem.data.agent.ChatSessionStore
import ai.antigem.data.agent.RuntimeFailureStage
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.protocol.dsh.DshPromptImage
import android.content.Context
import android.util.Base64
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal class DshChatSubmission(
    private val service: DshBackendService,
    private val scope: CoroutineScope,
    private val store: ChatSessionStore?,
    private val app: Context,
) {
    fun submit(
        content: String,
        recover: (String) -> Unit,
        onAccepted: (String) -> Unit,
        diagnosed: Boolean = false,
    ): Boolean {
        val text = content.trim()
        val atts = store?.attachments?.value.orEmpty()
        if (text.isEmpty() && atts.isEmpty()) return false
        val targetConversationId = store?.currentConversation?.value?.id
            ?: service.currentConversation.value?.id.orEmpty()
        if (store != null && atts.isNotEmpty()) {
            store.attachments.value = emptyList()
        }
        val firstToken = text.substringBefore(' ').substringBefore('\n')
        fun isKnownHostSlash() = firstToken.startsWith("/") && (
            firstToken.equals("/compact", ignoreCase = true) ||
                service.slashCommands.value.any { it.type == "command" && it.command.equals(firstToken, ignoreCase = true) }
            )
        val submissionCheckpoint = service.runtimeFailures.submissionCheckpoint()
        val isLikelyHostSlash = atts.isEmpty() && isKnownHostSlash()
        val optimisticRequestId = if (!isLikelyHostSlash && !service.isStreaming.value) {
            service.stageOptimisticUserMessage(
                sessionId = targetConversationId,
                text = text,
                attachments = atts
            )
        } else null
        scope.launch {
            var owner = targetConversationId
            fun failSend(message: String, phase: RuntimeFailureStage = RuntimeFailureStage.SEND, source: String = "prepare") {
                optimisticRequestId?.let { service.clearOptimisticUserMessage(it) }
                if (store != null && atts.isNotEmpty() && store.attachments.value.isEmpty() &&
                    store.currentConversation.value?.let { it.agent == AgentKind.DSH && it.id == owner } == true) {
                    store.attachments.value = atts
                }
                if (owner == service.currentConversation.value?.id.orEmpty()) service.reportError(message)
                val stage = if (dshSessionSaveFailed(message)) RuntimeFailureStage.SAVE else phase
                if (diagnosed || stage != RuntimeFailureStage.SEND) {
                    service.runtimeFailures.recordDshFailure(
                        owner, message, source, stage = stage, submissionCheckpoint = submissionCheckpoint,
                    )
                }
                if (diagnosed || stage == RuntimeFailureStage.SEND) recover(owner)
            }
            if (!service.connected.value) {
                val conn = service.connectLocal(userInitiated = true)
                if (conn.isFailure) {
                    failSend(conn.exceptionOrNull()?.message ?: "DSH 本地引擎未连接")
                    return@launch
                }
            }
            if (atts.isEmpty() && isKnownHostSlash()) {
                if (text == "/compact" && targetConversationId != service.currentConversation.value?.id) {
                    failSend("SESSION_CHANGED")
                    return@launch
                }
                service.slashCommandUnavailableReason(text)?.let { reason ->
                    failSend(reason)
                    return@launch
                }
            }
            if (owner != service.currentConversation.value?.id.orEmpty()) {
                failSend("SESSION_CHANGED")
                return@launch
            }
            val sessionId = service.ensureActiveSessionId().getOrElse { err ->
                failSend(err.message ?: "创建 DSH 会话失败")
                return@launch
            }
            if (owner.isNotEmpty() && owner != sessionId) {
                failSend("SESSION_CHANGED")
                return@launch
            }
            owner = sessionId
            val images = atts.filter { it.isImage && !it.reference }.mapNotNull { it.toDshPromptImage() }
            val nonImageFiles = atts.filter { !it.isImage && !it.reference }
            val fileReceiptIds = ArrayList<String>(nonImageFiles.size)
            if (nonImageFiles.isNotEmpty()) {
                for (att in nonImageFiles) {
                    val file = File(ai.antigem.data.local.RuntimeEnvironments.hostProjectPath(app, att.path))
                    if (!file.isFile) {
                        failSend("无法读取附件：${att.name}")
                        return@launch
                    }
                    val bytes = runCatching { file.readBytes() }.getOrElse { err ->
                        failSend("读取附件失败（${att.name}）：${err.message}")
                        return@launch
                    }
                    val receiptId = service.uploadFile(sessionId, bytes, att.name).getOrElse { err ->
                        failSend("上传附件失败（${att.name}）：${err.message}")
                        return@launch
                    }
                    fileReceiptIds += receiptId
                }
            }
            val refs = ai.antigem.data.files.AttachedFiles.refsOf(atts)
            val wireText = if (refs.isEmpty()) text else listOf(text, ai.antigem.data.files.AttachedFiles.block(refs))
                .filter { it.isNotBlank() }.joinToString("\n\n")
            val isHostSlashCommand = images.isEmpty() && fileReceiptIds.isEmpty() && refs.isEmpty() &&
                isKnownHostSlash()
            if (!isHostSlashCommand) {
                val conv = service.currentConversation.value
                val workspaceUri = conv?.workspaceUri
                val checkpointRuntime = if (ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()) null else service.nativeRuntimeId()
                val checkpointStorage = if (ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint() || checkpointRuntime != null) {
                    ai.antigem.data.checkpoint.ProjectCheckpoints.storageScope(checkpointRuntime)
                } else null
                if (checkpointStorage != null && ai.antigem.data.checkpoint.ProjectCheckpoints.mayCheckpoint(workspaceUri, checkpointStorage)) {
                    val afterSeq = service.messages.value.lastOrNull { it.role == ai.antigem.domain.model.MessageRole.USER }?.sequence ?: 0
                    val tempKey = "dsh-pending-${java.util.UUID.randomUUID()}"
                    val checkpoint = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        ai.antigem.data.checkpoint.ProjectCheckpoints.beforeTurn(
                            AgentKind.DSH, sessionId, workspaceUri, tempKey, text, storage = checkpointStorage
                        )
                    }
                    if (checkpoint != null) {
                        service.registerPendingCheckpoint(sessionId, workspaceUri, afterSeq, checkpoint)
                    }
                }
            }
            if (sessionId != service.currentConversation.value?.id) {
                failSend("SESSION_CHANGED")
                return@launch
            }
            val result = if (isHostSlashCommand) {
                service.executeSlashCommand(text, expectedId = sessionId).map { "cmd-${System.currentTimeMillis()}" }
            } else {
                service.sendMessageImpl(wireText, images, fileReceiptIds, expectedSession = sessionId,
                    optimisticRequestId = optimisticRequestId)
            }
            result.onSuccess { onAccepted(sessionId) }
                .onFailure { err ->
                    val rejection = err is ai.antigem.protocol.dsh.DshRemoteException || err.message == "SESSION_CHANGED"
                    failSend(
                        err.message ?: "发送给 DSH 失败",
                        if (rejection) RuntimeFailureStage.SEND else RuntimeFailureStage.UNKNOWN,
                        if (isHostSlashCommand) "command" else "session/prompt",
                    )
                }
        }
        return true
    }

    private fun ChatAttachment.toDshPromptImage(): DshPromptImage? {
        if (!isImage) return null
        val encoded = base64?.takeIf { it.isNotBlank() } ?: runCatching {
            val file = File(ai.antigem.data.local.RuntimeEnvironments.hostProjectPath(app, path))
            if (file.isFile) Base64.encodeToString(file.readBytes(), Base64.NO_WRAP) else null
        }.getOrNull() ?: return null
        return DshPromptImage(
            mediaType = mimeType?.takeIf { it.isNotBlank() } ?: "image/png",
            base64Data = encoded,
            name = name.takeIf { it.isNotBlank() }
        )
    }
}
