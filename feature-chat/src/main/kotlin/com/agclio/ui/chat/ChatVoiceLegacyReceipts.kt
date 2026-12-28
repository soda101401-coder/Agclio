package com.agclio.ui.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.agclio.core.voice.SpeakableTextFilter
import com.agclio.core.voice.VoiceModeSessionController
import com.agclio.data.session.RustAgentChatBackend
import com.agclio.data.remote.PromptExpansion
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.MessageRole
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Legacy provider receipt projection, kept until its independent worker is implemented. */
@Composable
internal fun ObserveBoundVoiceReceipt(
    voice: Pair<RustAgentChatBackend,String>?,
    current: () -> Pair<RustAgentChatBackend,String>?,
    bound: () -> String?,
    isOriginConversation: () -> Boolean,
    releaseVoiceReceipt: () -> Unit,
    controller: VoiceModeSessionController,
) {
    // Ignore everything that existed before this voice turn, even when history is restored.
    // Cascaded calls consume a scoped Rust receipt. The separate realtime tool bridge below retains its own native path.
    LaunchedEffect(voice) {
        val receipt=voice ?: return@LaunchedEffect
        var revision:Long?=null
        var missingAttempts=0
        var lastText=""
        while(current()==receipt){
            val observed=receipt.first.readVoiceTurn(receipt.second,revision).getOrElse{
                if(it is CancellationException)throw it
                if(current()==receipt){releaseVoiceReceipt();controller.onAgentTurnEndedWithoutReply()}
                return@LaunchedEffect
            }
            if(current()!=receipt)return@LaunchedEffect
            if(observed.phase=="missing"){
                if(++missingAttempts>80){releaseVoiceReceipt();controller.onAgentTurnEndedWithoutReply();return@LaunchedEffect}
                delay(250);continue
            }
            revision=observed.revision
            if(observed.conversationId!=null&&bound()!=null&&observed.conversationId!=bound()){releaseVoiceReceipt();controller.onAgentTurnEndedWithoutReply();return@LaunchedEffect}
            if(observed.terminal){
                if(observed.phase=="completed"&&observed.text.isNotBlank()){
                    repeat(40){
                        if(current()!=receipt||isOriginConversation())return@repeat
                        if(observed.conversationId==null||bound()?.let{it!=observed.conversationId}==true)return@repeat
                        delay(25)
                    }
                    if(current()!=receipt)return@LaunchedEffect
                    if(isOriginConversation())controller.onAgentStreamingText(observed.text,false) else controller.onAgentTurnEndedWithoutReply()
                } else controller.onAgentTurnEndedWithoutReply()
                releaseVoiceReceipt();return@LaunchedEffect
            }
            if(isOriginConversation()&&observed.text.isNotBlank()&&observed.text!=lastText){lastText=observed.text;controller.onAgentStreamingText(observed.text,true)}
            if(observed.phase=="pending"&&observed.conversationId==null)delay(200)
        }
    }

}

@Composable
internal fun ObserveLegacyVoiceTask(previous: Set<String>?, activeTask: CompletableDeferred<String>?,
    dispatchedPrompt: String?, transcript: String, messages: List<ChatMessage>, conversationId: String?,
    running: Boolean, dotVoiceCallActive: Boolean, isOriginConversation: () -> Boolean,
    controller: VoiceModeSessionController, clear: (Boolean) -> Unit) {
    val expectedPrompt = dispatchedPrompt ?: transcript.trim()
    val watchingTurn = previous != null && activeTask != null
    val reply = remember(watchingTurn, previous, messages, conversationId, expectedPrompt) {
        if (!watchingTurn || previous == null) null
        else {
            val user = messages.indexOfLast { it.role == MessageRole.USER && it.conversationId == conversationId }
            if (user < 0 || messages[user].id in previous || PromptExpansion.collapse(messages[user].content).trim() != expectedPrompt) null
            else messages.subList(user + 1, messages.size).lastOrNull {
                it.role == MessageRole.ASSISTANT && it.conversationId == conversationId && it.id !in previous
            }
        }
    }
    var sawRunningForTurn by remember(previous, dispatchedPrompt) { mutableStateOf(false) }
    LaunchedEffect(running, reply?.isStreaming, watchingTurn) {
        if (watchingTurn && (running || reply?.isStreaming == true)) {
            sawRunningForTurn = true
        }
    }
    LaunchedEffect(reply?.id, reply?.content, reply?.isStreaming, running, previous, activeTask, watchingTurn, sawRunningForTurn, dotVoiceCallActive) {
        if (dotVoiceCallActive || !isOriginConversation()) return@LaunchedEffect
        if (reply != null) {
            val streaming = reply.isStreaming || running
            if (activeTask != null) {
                if (!streaming) {
                    val summary = withContext(Dispatchers.Default) {
                        SpeakableTextFilter.toSpeakableText(reply.content, skipCodeBlocks = true)
                    }
                    clear(true)
                    activeTask.complete(summary)
                }
            } else {
                controller.onAgentStreamingText(reply.content, streaming)
                if (!streaming) {
                    clear(false)
                }
            }
        } else if (watchingTurn && !running) {
            if (!sawRunningForTurn) {
                // Allow a short grace window for the backend to transition into running after send.
                delay(2_500L)
            }
            if (isOriginConversation()) {
                clear(activeTask != null)
                if (activeTask != null) {
                    activeTask.complete("Task ended without a text reply.")
                } else {
                    controller.onAgentTurnEndedWithoutReply()
                }
            }
        }
    }

}
