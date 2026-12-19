package ai.antigem.data.agent.dsh

import ai.antigem.data.agent.ChatSessionStore
import ai.antigem.data.agent.RuntimeFailureStage
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.protocol.dsh.DshPromptImage
import android.content.Context
import android.net.Uri
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val DSH_MAX_UPLOAD_BYTES = 50L * 1024 * 1024

internal fun readBoundedDshStream(
    input: InputStream,
    name: String,
    maxBytes: Long = DSH_MAX_UPLOAD_BYTES,
): ByteArray {
    val out = ByteArrayOutputStream()
    val buf = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
        val n = input.read(buf)
        if (n < 0) break
        total += n
        require(total <= maxBytes) { "附件超过允许的大小：$name" }
        out.write(buf, 0, n)
    }
    return out.toByteArray()
}

internal fun resolveDshAttachmentBytes(
    att: ChatAttachment,
    openLocalUri: (String) -> InputStream?,
    resolveHostFile: (String) -> File?,
    maxBytes: Long = DSH_MAX_UPLOAD_BYTES,
): ByteArray? {
    att.localUri?.takeIf { it.isNotBlank() }?.let { uriStr ->
        openLocalUri(uriStr)?.use { return readBoundedDshStream(it, att.name, maxBytes) }
    }
    att.path.takeIf { it.isNotBlank() }?.let { rawPath ->
        resolveHostFile(rawPath)?.takeIf { it.isFile }?.inputStream()?.use {
            return readBoundedDshStream(it, att.name, maxBytes)
        }
    }
    att.base64?.takeIf { it.isNotBlank() }?.let { b64 ->
        val decoded = Base64.decode(b64, Base64.DEFAULT)
        require(decoded.size.toLong() <= maxBytes) { "附件超过允许的大小：${att.name}" }
        return decoded
    }
    return null
}

internal fun buildDshWireText(text: String, atts: List<ChatAttachment>): String {
    if (ai.antigem.data.files.AttachedFiles.parse(text).isNotEmpty()) return text
    val refs = ai.antigem.data.files.AttachedFiles.refsOf(atts)
    return if (refs.isEmpty()) text else listOf(text, ai.antigem.data.files.AttachedFiles.block(refs))
        .filter { it.isNotBlank() }.joinToString("\n\n")
}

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
        val target = store?.currentConversation?.value ?: service.currentConversation.value
        val targetConversationId = target?.id.orEmpty()
        val dotProfile = ai.antigem.data.context.DotSessionProfileRegistry.resolve(target)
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
            val current = store?.currentConversation?.value
            if (owner != service.currentConversation.value?.id.orEmpty() ||
                (target != null && target.id.isBlank() && store != null && current?.sessionId != target.sessionId)) {
                failSend("SESSION_CHANGED")
                return@launch
            }
            val sessionId = service.ensureActiveSessionId(dotProfile).getOrElse { err ->
                failSend(err.message ?: "创建 DSH 会话失败")
                return@launch
            }
            if (owner.isNotEmpty() && owner != sessionId) {
                failSend("SESSION_CHANGED")
                return@launch
            }
            if (dotProfile != null && target != null) {
                ai.antigem.data.context.DotSessionProfileRegistry.bind(target, sessionId, dotProfile)
            }
            owner = sessionId
            val images = withContext(Dispatchers.IO) {
                atts.filter { it.isImage && !it.reference }.mapNotNull { it.toDshPromptImage() }
            }
            val nonImageFiles = atts.filter { !it.isImage && !it.reference }
            val fileReceiptIds = ArrayList<String>(nonImageFiles.size)
            if (nonImageFiles.isNotEmpty()) {
                for (att in nonImageFiles) {
                    val bytes = runCatching {
                        withContext(Dispatchers.IO) { readAttachmentBytes(att) }
                    }.getOrElse { err ->
                        failSend("读取附件失败（${att.name}）：${err.message}")
                        return@launch
                    }
                    if (bytes == null) {
                        failSend("无法读取附件：${att.name}")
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
            val wireText = buildDshWireText(text, atts)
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

    private fun readAttachmentBytes(att: ChatAttachment): ByteArray? = resolveDshAttachmentBytes(
        att = att,
        openLocalUri = { uriStr ->
            val uri = Uri.parse(uriStr)
            if (uri.scheme == "file") {
                uri.path?.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isFile }?.inputStream()
            } else {
                app.contentResolver.openInputStream(uri)
            }
        },
        resolveHostFile = { rawPath ->
            File(ai.antigem.data.local.RuntimeEnvironments.hostProjectPath(app, rawPath))
        },
    )

    private fun ChatAttachment.toDshPromptImage(): DshPromptImage? {
        if (!isImage) return null
        val encoded = base64?.takeIf { it.isNotBlank() } ?: runCatching {
            readAttachmentBytes(this)?.let { Base64.encodeToString(it, Base64.NO_WRAP) }
        }.getOrNull() ?: return null
        return DshPromptImage(
            mediaType = mimeType?.takeIf { it.isNotBlank() } ?: "image/png",
            base64Data = encoded,
            name = name.takeIf { it.isNotBlank() }
        )
    }
}
