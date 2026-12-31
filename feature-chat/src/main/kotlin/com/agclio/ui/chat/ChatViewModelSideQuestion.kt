package com.agclio.ui.chat

import androidx.lifecycle.viewModelScope
import com.agclio.domain.model.AgentKind
import com.agclio.data.session.nativeSideQuestionWasRejected
import com.agclio.ui.chat.ChatViewModel.SendOrigin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal data class OwnedSideQuestion(val owner: SendOrigin, val state: SideQuestionState)

// Explicit command only. Never rewrite a regular chat message or native steer.
internal fun explicitSideQuestion(content: String): String? {
    val trimmed = content.trim()
    val command = trimmed.takeWhile { !it.isWhitespace() }
    if (!command.equals("/btw", true) && !command.equals("/side", true)) return null
    return trimmed.drop(command.length).trim()
}

internal fun SendOrigin.sameSideQuestionOwner(other: SendOrigin): Boolean =
    copy(terminalBoundary = 0).matchesSendOwner(other.copy(terminalBoundary = 0)) &&
        localRuntimeId == other.localRuntimeId

internal fun ChatViewModel.submitExplicitSideQuestion(
    question: String, content: String, original: String?, origin: SendOrigin,
    onStored: (() -> Unit)?, onUndelivered: ((String, String) -> Unit)?,
    onOutcome: ((SendMessageResult) -> Unit)?,
): SendMessageResult {
    fun reject(message: String): SendMessageResult {
        agentUiHooks.onErrorMessage(message)
        return SendMessageResult.REJECTED.also { onOutcome?.invoke(it) }
    }
    val parent = origin.conversationId?.takeIf { it.isNotBlank() }
        ?: return reject("请先打开现有会话，再进行旁问。")
    if (question.isBlank() || origin.attachmentIds.isNotEmpty()) return reject("旁问需要非空文字，不支持附件。")
    if (origin.acpProvider != null || origin.agent !in setOf(AgentKind.CODEX, AgentKind.CLAUDE, AgentKind.AGY))
        return reject("当前原生会话未支持独立旁问。")
    if (sideQuestion.value?.let { it.state.isRunning && it.owner.sameSideQuestionOwner(origin) } == true)
        return reject("上一条旁问尚未返回。")
    val backend = composerSendFeedbackBackend(origin)
    if (origin.agent != AgentKind.AGY && backend == null) return reject("原生会话不可用。")
    val raw = original ?: content
    val input = try {
        draftStore.stagePending(pendingInputScope(origin, parent, newChatAgent.value.name), raw)
    } catch (_: Exception) { return reject("旁问原文无法保存。") }
    val submitted = OwnedSideQuestion(origin, SideQuestionState(parentConversationId = parent, question = question))
    sideQuestion.value = submitted
    onStored?.invoke()
    viewModelScope.launch {
        var dispatched = false
        try {
            if (!origin.sameSideQuestionOwner(currentSendOrigin())) throw IllegalStateException("会话已切换，旁问未提交。")
            check(draftStore.markDispatching(input, emptyList())) { "旁问原文无法保存。" }
            dispatched = true
            val receipt = (if (origin.agent == AgentKind.AGY) {
                agyBackend.requestSideQuestion(parent, question, origin.workspaceUri, origin.cloudProjectId)
            } else {
                backend!!.requestSideQuestion(parent, question)
            }).getOrThrow() as? JsonObject ?: error("原生旁问回执无效。")
            val answer = (receipt["answer"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            val nativeId = (receipt["responseId"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            val sideId = (receipt["sideCascadeId"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            val receiptParent = (receipt["parentConversationId"] as? JsonPrimitive)?.contentOrNull
            check(receiptParent == parent) { "旁问回执所属会话不匹配。" }
            val acceptedAgy = origin.agent == AgentKind.AGY && receipt["accepted"] == JsonPrimitive(true) && sideId != null
            check(answer != null && nativeId != null || acceptedAgy) { "原生旁问没有确认回答。" }
            draftStore.confirmPending(input)
            if (sideQuestion.value === submitted) sideQuestion.value = submitted.copy(state = submitted.state.copy(
                answer = answer.orEmpty(), sideCascadeId = sideId, isRunning = false,
                error = if (acceptedAgy && answer == null) "旁问已被原生服务接收，回答尚未确认。" else null,
            ))
            onOutcome?.invoke(SendMessageResult.SUBMITTED)
        } catch (e: CancellationException) {
            draftStore.unsettlePending(input)
            throw e
        } catch (e: Exception) {
            // Side requests cannot create a main conversation turn. Preserve the exact original
            // without silently resending or treating a missing response as an answer.
            val rejected = !dispatched || nativeSideQuestionWasRejected(e)
            if (rejected) {
                draftStore.releasePending(input)
                if (onUndelivered != null) {
                    draftStore.markPendingPresented(input)
                    onUndelivered(parent, raw)
                }
            } else draftStore.unsettlePending(input)
            if (sideQuestion.value === submitted) sideQuestion.value = submitted.copy(state = submitted.state.copy(
                isRunning = false, error = if (rejected) e.message ?: "旁问未提交。"
                    else "旁问结果尚未确认，原文已保留。\n" + e.message.orEmpty()))
            onOutcome?.invoke(if (rejected) SendMessageResult.REJECTED else SendMessageResult.UNCONFIRMED)
        }
    }
    return SendMessageResult.QUEUED_FOR_CONNECTION
}
