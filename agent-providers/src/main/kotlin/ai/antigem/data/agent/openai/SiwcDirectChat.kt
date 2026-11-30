package ai.antigem.data.agent.openai

import ai.antigem.data.agent.ChatSessionStore
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ModelFamily
import ai.antigem.domain.model.TokenUsage
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType
import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*

/** Account-pinned Responses conversation; tools are off unless selected for this chat. Reuses the shared message/session model.
 * All actions and state publications belong to the UI scope (Main). No CLI/bridge dependency.
 * Only completed turns enter subsequent requests; canceled and failed turns are UI-only.
 */
class SiwcDirectChat(
    private val accounts: SiwcAccounts,
    val account: SiwcAccount,
    private val scope: CoroutineScope,
    private val context: Context,
) {
    init { require(account.connected && account.planUsage) }
    private val store = ChatSessionStore()
    val messages = store.messages.asStateFlow()
    val attachments = store.attachments.asStateFlow()
    private var catalog = emptyList<SiwcModel>()
    private val _mcpOptions = MutableStateFlow<List<SiwcMcpOption>>(emptyList())
    val mcpOptions = _mcpOptions.asStateFlow()
    private val _mcpSelected = MutableStateFlow<Set<String>>(emptySet())
    val mcpSelected = _mcpSelected.asStateFlow()
    private val _approval = MutableStateFlow<SiwcMcpApproval?>(null)
    val approval = _approval.asStateFlow()
    private var decision: CompletableDeferred<Boolean>? = null

    fun refreshMcp() {
        if (_streaming.value) return
        scope.launch {
            try {
                val options = SiwcMcpSession.options(context)
                _mcpOptions.value = options
                _mcpSelected.value = _mcpSelected.value.intersect(options.map { it.id }.toSet())
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { _error.value = "mcp_catalog_failed"; _mcpOptions.value = emptyList(); _mcpSelected.value = emptySet() }
        }
    }
    fun selectMcp(id: String, enabled: Boolean) {
        if (_streaming.value || _mcpOptions.value.none { it.id == id }) return
        val next = if (enabled) _mcpSelected.value + id else _mcpSelected.value - id
        if (next.size > SiwcMcpSession.MAX_SERVERS) { _error.value = "mcp_server_limit"; return }
        _mcpSelected.value = next
    }
    fun answerMcp(id: String, allowed: Boolean) {
        if (_approval.value?.id == id) decision?.complete(allowed)
    }
    private suspend fun askMcp(request: SiwcMcpApproval): Boolean {
        val result = CompletableDeferred<Boolean>()
        decision = result
        _approval.value = request
        return try { result.await() } finally { _approval.value = null; decision = null }
    }
    private val _effort = MutableStateFlow<String?>(null)
    val effort = _effort.asStateFlow()
    private val _efforts = MutableStateFlow<List<String>>(emptyList())
    val efforts = _efforts.asStateFlow()
    private val _models = MutableStateFlow<List<AiModel>>(emptyList())
    val models = _models.asStateFlow()
    private val _modelId = MutableStateFlow("")
    val modelId = _modelId.asStateFlow()
    private val _loading = MutableStateFlow(false)
    val loading = _loading.asStateFlow()
    private val _streaming = MutableStateFlow(false)
    val streaming = _streaming.asStateFlow()
    private val _error = MutableStateFlow<String?>(null)
    val error = _error.asStateFlow()
    private val _notice = MutableStateFlow<Notice?>(null)
    val notice = _notice.asStateFlow()
    enum class Notice { STOPPED, INCOMPLETE }

    private var conversation = Conversation(agent = AgentKind.CODEX)
    private val completed = mutableListOf<SiwcMessage>()
    private var turn: Job? = null

    fun refreshModels() {
        if (_loading.value || _streaming.value) return
        _loading.value = true
        _error.value = null
        scope.launch {
            try {
                val state = accounts.state()
                if (state.accounts.none { it.id == account.id && it.connected && it.planUsage })
                    throw SiwcException("plan_usage_not_enabled")
                catalog = accounts.models(account.id)
                val list = catalog.map {
                    AiModel(id = it.slug, displayName = it.displayName, family = ModelFamily.OTHER,
                        supportsThinking = it.reasoningEfforts.isNotEmpty(), key = it.slug,
                        baseName = it.displayName, supportsImages = it.supportsImages)
                }
                _models.value = list
                if (list.none { it.id == _modelId.value }) _modelId.value = list.firstOrNull()?.id.orEmpty()
                updateEfforts()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: SiwcException) { _error.value = failure.code; _models.value = emptyList(); _modelId.value = ""; catalog = emptyList(); updateEfforts() }
            catch (_: Exception) { _error.value = "model_catalog_failed"; _models.value = emptyList(); _modelId.value = ""; catalog = emptyList(); updateEfforts() }
            finally { _loading.value = false }
        }
    }

    fun selectModel(id: String) {
        if (!_streaming.value && !_loading.value && _models.value.any { it.id == id }) {
            if (_modelId.value != id) _effort.value = null
            _modelId.value = id
            updateEfforts()
        }
    }

    private fun updateEfforts() {
        _efforts.value = catalog.firstOrNull { it.slug == _modelId.value }?.reasoningEfforts.orEmpty()
        if (_effort.value !in _efforts.value) _effort.value = null
    }

    fun selectEffort(value: String?) {
        if (!_streaming.value && !_loading.value && (value == null || value in _efforts.value)) _effort.value = value
    }

    /** Return a safe error code for batch preparation; never silently drop a selected file. */
    fun addAttachment(attachment: ChatAttachment): String? {
        if (_streaming.value) return "inference_in_progress"
        val pending = store.attachments.value
        if (pending.size >= SiwcInputLimits.MAX_ATTACHMENTS_PER_TURN ||
            completed.sumOf { item -> item.attachments.sumOf { it.size } } +
            pending.sumOf { it.size } + attachment.size > SiwcInputLimits.MAX_HISTORY_ATTACHMENT_BYTES) {
            return "attachment_history_limit"
        }
        if (attachment.isImage && _models.value.firstOrNull { it.id == _modelId.value }?.supportsImages == false) {
            return "model_does_not_support_images"
        }
        store.attachments.value = pending + attachment
        _error.value = null
        return null
    }

    fun removeAttachment(id: String) { store.attachments.update { list -> list.filterNot { it.id == id } } }
    fun attachmentError(code: String) { _error.value = code }

    fun newConversation() {
        if (_streaming.value) return
        conversation = Conversation(agent = AgentKind.CODEX)
        completed.clear()
        _mcpSelected.value = emptySet()
        store.attachments.value = emptyList()
        store.messages.value = emptyList()
        _error.value = null
        _notice.value = null
    }

    fun send(content: String): Boolean {
        val text = content.trim()
        val model = _modelId.value
        val pending = store.attachments.value
        if ((text.isBlank() && pending.isEmpty()) || _streaming.value || _loading.value ||
            _models.value.none { it.id == model }) return false
        val selected = catalog.firstOrNull { it.slug == model } ?: return false
        val userInput = SiwcMessage("user", text, pending)
        val input = (completed.toList() + userInput).toMutableList()
        val selectedMcp = _mcpSelected.value
        if (selected.supportsImages == false && input.any { it.attachments.any { a -> a.isImage } }) {
            _error.value = "model_does_not_support_images"; return false
        }
        val reasoning = SiwcReasoning(_effort.value, selected.supportsReasoningSummary)
        val user = ChatMessage(conversationId = conversation.id, role = MessageRole.USER, content = text,
            modelId = model, attachments = pending)
        store.attachments.value = emptyList()
        val assistant = ChatMessage(conversationId = conversation.id, role = MessageRole.ASSISTANT, content = "",
            modelId = model, isStreaming = true)
        store.messages.value = store.messages.value + listOf(user, assistant)
        _streaming.value = true
        _error.value = null
        _notice.value = null
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var accumulator = SiwcTextResponse()
            var success = false
            val mcp = SiwcMcpSession(context)
            val toolCards = mutableListOf<ToolCall>()
            val transcript = mutableListOf<JsonObject>()
            val seenCalls = mutableSetOf<String>()
            var aggregateUsage: TokenUsage? = null
            var usageComplete = true
            var priorText = ""
            var priorSummary = ""
            fun publish(usage: TokenUsage? = null, streaming: Boolean = true) {
                store.messages.update { messages ->
                    messages.map { message ->
                        if (message.id != assistant.id) message
                        else message.copy(content = priorText + accumulator.text, thoughtText = (priorSummary + accumulator.summary).takeIf(String::isNotBlank),
                            isStreaming = streaming, tokenUsage = usage, modelId = model, toolCalls = toolCards.toList())
                    }
                }
            }
            try {
                val namespaces = if (selectedMcp.isEmpty()) emptyList() else mcp.discover(selectedMcp)
                var rounds = 0
                while (true) {
                    accounts.stream(account.id, model, input, reasoning = reasoning, toolNamespaces = namespaces).collect { event ->
                        accumulator.accept(event)
                        publish()
                    }
                    if (!accumulator.completed) throw SiwcException("incomplete_response")
                    if (accumulator.usage == null) usageComplete = false
                    if (usageComplete) aggregateUsage = mergeSiwcUsage(aggregateUsage, accumulator.usage)
                    else aggregateUsage = null
                    val calls = accumulator.items.filter { it.text("type") == "function_call" }
                    if (calls.isEmpty()) {
                        if ((priorText + accumulator.text).isBlank()) throw SiwcException("incomplete_response")
                        completed.add(userInput)
                        if (transcript.isEmpty()) completed.add(SiwcMessage("assistant", accumulator.text))
                        else {
                            transcript += accumulator.items
                            completed.add(SiwcMessage("assistant", "", responseItems = transcript.toList()))
                        }
                        success = true
                        publish(aggregateUsage, streaming = false)
                        break
                    }
                    if (namespaces.isEmpty() || ++rounds > SiwcMcpSession.MAX_ROUNDS ||
                        seenCalls.size + calls.size > SiwcMcpSession.MAX_CALLS)
                        throw SiwcException("mcp_call_limit")
                    val continuation = accumulator.items.toMutableList()
                    for (call in calls) {
                        val id = call.text("call_id")?.takeIf { it.isNotBlank() && it.length <= 256 }
                            ?: throw SiwcException("invalid_function_call")
                        if (!seenCalls.add(id)) throw SiwcException("duplicate_function_call")
                        val request = mcp.approval(call)
                        val label = request?.let { it.server + " · " + it.tool } ?: "Unknown MCP tool"
                        val card = ToolCall(id = id, name = label, toolType = ToolType.MCP, command = label,
                            status = "RUNNING", inputRaw = request?.arguments)
                        toolCards += card
                        publish()
                        val result = if (request == null) SiwcMcpResult("Tool or arguments not allowed.", false)
                        else if (!askMcp(request)) SiwcMcpResult("User denied the call.", false)
                        else {
                            val state = accounts.state()
                            if (state.accounts.none { it.id == account.id && it.connected && it.planUsage })
                                throw SiwcException("plan_usage_not_enabled")
                            mcp.execute(call, request)
                        }
                        toolCards[toolCards.lastIndex] = card.copy(status = if (result.success) "SUCCESS" else "FAILED", output = result.text)
                        publish()
                        continuation += siwcFunctionOutput(id, result.text)
                    }
                    transcript += continuation
                    input += SiwcMessage("assistant", "", responseItems = continuation)
                    priorText += accumulator.text
                    priorSummary += accumulator.summary
                    accumulator = SiwcTextResponse()
                }
            } catch (timeout: TimeoutCancellationException) {
                _error.value = "mcp_discovery_timeout"
                _notice.value = Notice.INCOMPLETE
            } catch (cancelled: CancellationException) {
                _notice.value = Notice.STOPPED
                throw cancelled
            } catch (failure: SiwcException) {
                _error.value = failure.code
                _notice.value = Notice.INCOMPLETE
                if (failure.code in setOf("signed_out", "reauthorization_required", "plan_usage_not_enabled")) {
                    _models.value = emptyList()
                    _modelId.value = ""
                    catalog = emptyList()
                    updateEfforts()
                }
            } catch (_: Exception) {
                _error.value = "inference_failed"
                _notice.value = Notice.INCOMPLETE
            } finally {
                mcp.close()
                if (!success) {
                    toolCards.replaceAll { if (it.status == "RUNNING") it.copy(status = "TERMINATED") else it }
                    if ((priorText + accumulator.text).isBlank() && (priorSummary + accumulator.summary).isBlank() && toolCards.isEmpty())
                        store.messages.update { list -> list.filterNot { it.id == assistant.id } }
                    else publish(streaming = false)
                    // Keep attachment previews for failed turns, but release their replay payloads.
                    store.messages.update { list -> list.map { message ->
                        if (message.id == user.id) message.copy(attachments = message.attachments.map { it.copy(base64 = null) })
                        else message
                    } }
                }
                _streaming.value = false
            }
        }
        turn = job
        job.start()
        return true
    }

    fun stop() { turn?.cancel() }
}

/** Only mapped text and public reasoning-summary events. No tool invocation or raw event persistence. */
internal class SiwcTextResponse {
    private val output = StringBuilder()
    private val reasoning = StringBuilder()
    val text get() = output.toString()
    val summary get() = reasoning.toString()
    var completed = false
        private set
    var usage: TokenUsage? = null
        private set
    var items: List<JsonObject> = emptyList()
        private set

    fun accept(event: JsonObject) {
        check(!completed) { "event_after_completion" }
        when (event.string("type")) {
            "response.output_text.delta", "response.refusal.delta" -> output.append(event.string("delta").orEmpty())
            "response.reasoning_summary_text.delta" -> reasoning.append(event.string("delta").orEmpty())
            "response.completed" -> {
                val response = event["response"] as? JsonObject ?: throw SiwcException("invalid_completion")
                items = (response["output"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
                    .filter { it.text("type") in setOf("message", "reasoning", "function_call") }
                val parts = items
                    .filter { it.string("type") == "message" && it.string("role") == "assistant" }
                    .flatMap { (it["content"] as? JsonArray).orEmpty().mapNotNull { part -> part as? JsonObject } }
                    .mapNotNull { part ->
                        when (part.string("type")) {
                            "output_text" -> part.string("text")
                            "refusal" -> part.string("refusal")
                            else -> null
                        }
                    }
                if (parts.isNotEmpty()) { output.clear(); output.append(parts.joinToString("\n")) }
                val data = response["usage"] as? JsonObject
                val input = data?.number("input_tokens")
                val emitted = data?.number("output_tokens")
                val total = data?.number("total_tokens")
                if (data != null && input != null && emitted != null && total != null) {
                    val cached = (data["input_tokens_details"] as? JsonObject)?.number("cached_tokens")
                        ?.coerceIn(0, input) ?: 0
                    val thinking = (data["output_tokens_details"] as? JsonObject)?.number("reasoning_tokens")
                        ?.coerceIn(0, emitted) ?: 0
                    usage = TokenUsage(promptTokens = input - cached, cachedTokens = cached, outputTokens = emitted,
                        totalTokens = total, reasoningTokens = thinking, requestCount = 1)
                }
                completed = true
            }
        }
    }

    private fun JsonObject.string(key: String): String? =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    private fun JsonObject.number(key: String): Int? =
        (get(key) as? JsonPrimitive)?.intOrNull?.takeIf { it >= 0 }
}

/** Only aggregate exact counts when every round supplied usage. */
private fun mergeSiwcUsage(previous: TokenUsage?, next: TokenUsage?): TokenUsage? {
    if (next == null) return null
    if (previous == null) return next
    return next.copy(promptTokens = previous.promptTokens + next.promptTokens,
        outputTokens = previous.outputTokens + next.outputTokens, cachedTokens = previous.cachedTokens + next.cachedTokens,
        totalTokens = previous.totalTokens + next.totalTokens, reasoningTokens = previous.reasoningTokens + next.reasoningTokens,
        requestCount = previous.requestCount + next.requestCount)
}
