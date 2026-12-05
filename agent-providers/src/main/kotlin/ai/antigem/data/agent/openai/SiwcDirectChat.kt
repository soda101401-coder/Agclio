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
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.OperationSummaryCount
import ai.antigem.domain.model.ToolSemanticCategory
import ai.antigem.domain.model.PlanStepItem
import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*

/** Account-pinned Responses conversation; tools are off unless selected for this chat. Reuses the shared message/session model.
 * State belongs to an app-process Main scope, not the page. No CLI/bridge dependency.
 * Only completed turns enter subsequent requests; canceled and failed turns are UI-only.
 */
class SiwcDirectChat private constructor(
    private val accounts: SiwcAccounts,
    val account: SiwcAccount,
    private val scope: CoroutineScope,
    private val context: Context,
) {
    init { require(account.connected && account.planUsage) }
    private var closed = false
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
        if (closed || !_ready.value || _streaming.value || _historyBusy.value) return
        val chatId = conversation.id
        scope.launch {
            try {
                val options = SiwcMcpSession.options(context)
                if (closed || conversation.id != chatId || _streaming.value) return@launch
                _mcpOptions.value = options
                _mcpSelected.value = _mcpSelected.value.intersect(options.map { it.id }.toSet())
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { _error.value = "mcp_catalog_failed"; _mcpOptions.value = emptyList(); _mcpSelected.value = emptySet() }
        }
    }
    fun selectMcp(id: String, enabled: Boolean) {
        if (closed || !_ready.value || _historyBusy.value || _streaming.value || _mcpOptions.value.none { it.id == id }) return
        val next = if (enabled) _mcpSelected.value + id else _mcpSelected.value - id
        if (next.size > SiwcMcpSession.MAX_SERVERS) { _error.value = "mcp_server_limit"; return }
        _mcpSelected.value = next
        if (next.isNotEmpty()) _webSearch.value = false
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
    private val _usagePaused = MutableStateFlow(false)
    val usagePaused = _usagePaused.asStateFlow()
    fun resumePlanUsage() {
        if (!_streaming.value && _usagePaused.value) {
            _usagePaused.value = false
            _error.value = null
        }
    }
    private val _notice = MutableStateFlow<Notice?>(null)
    val notice = _notice.asStateFlow()
    @kotlinx.serialization.Serializable
    enum class Notice { STOPPED, INCOMPLETE }

    private val _conversation = MutableStateFlow(Conversation(agent = AgentKind.CODEX, sessionId = "", siwcAccountId = account.id))
    val currentConversation = _conversation.asStateFlow()
    private var conversation: Conversation
        get() = _conversation.value
        set(value) { _conversation.value = value.copy(sessionId = "", siwcAccountId = account.id) }
    private val _conversations = MutableStateFlow<List<Conversation>>(emptyList())
    val conversations = _conversations.asStateFlow()
    private val completed = mutableListOf<SiwcMessage>()
    private var turn: Job? = null
    private val disk = SiwcWorkStore(context, account.id)
    private val _runState = MutableStateFlow(AgentRunSnapshot.IDLE)
    val runState = _runState.asStateFlow()
    private val _ready = MutableStateFlow(false)
    val ready = _ready.asStateFlow()
    private val _historyError = MutableStateFlow<String?>(null)
    val historyError = _historyError.asStateFlow()
    private val _historyBusy = MutableStateFlow(false)
    val historyBusy = _historyBusy.asStateFlow()
    private val _history = MutableStateFlow<List<SiwcWorkHistoryItem>>(emptyList())
    val history = _history.asStateFlow()
    private val _conversationId = MutableStateFlow(conversation.id)
    val conversationId = _conversationId.asStateFlow()
    private val _budget = MutableStateFlow(SiwcWorkBudget.QUICK)
    val budget = _budget.asStateFlow()
    private val _webSearch = MutableStateFlow(false)
    val webSearch = _webSearch.asStateFlow()
    private val _workTools = MutableStateFlow(false)
    val workTools = _workTools.asStateFlow()
    private val _plan = MutableStateFlow<List<PlanStepItem>>(emptyList())
    val plan = _plan.asStateFlow()
    private val _artifacts = MutableStateFlow<List<SiwcWorkArtifact>>(emptyList())
    val artifacts = _artifacts.asStateFlow()
    private val _workInstructions = MutableStateFlow("")
    val workInstructions = _workInstructions.asStateFlow()
    private val _projects = MutableStateFlow<List<SiwcWorkProject>>(emptyList())
    val projects = _projects.asStateFlow()
    private val _projectId = MutableStateFlow<String?>(null)
    val projectId = _projectId.asStateFlow()
    private val _projectsAvailable = MutableStateFlow(false)
    val projectsAvailable = _projectsAvailable.asStateFlow()

    private fun canChangeProject() = _ready.value && _projectsAvailable.value && !_streaming.value && !_historyBusy.value && !_loading.value

    private fun mutateProjects(change: (List<SiwcWorkProject>) -> List<SiwcWorkProject>) {
        if (!canChangeProject()) return
        _historyBusy.value = true
        scope.launch {
            try {
                val next = change(_projects.value)
                disk.saveProjects(next)
                _projects.value = next
                _historyError.value = null
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { _historyError.value = "project_save_failed" }
            finally { _historyBusy.value = false }
        }
    }
    fun saveProject(id: String?, name: String, instructions: String) {
        mutateProjects { old ->
            val title = name.trim()
            require(title.length in 1..80 && instructions.length <= 12_000)
            if (id == null) old + SiwcWorkProject(java.util.UUID.randomUUID().toString(), title, instructions.trim())
            else {
                require(old.any { it.id == id })
                old.map { if (it.id == id) it.copy(name = title, instructions = instructions.trim()) else it }
            }
        }
    }
    fun startProjectChat(id: String?) {
        if (closed || !_ready.value || _streaming.value || _historyBusy.value || _loading.value) return
        if (id != null && (!_projectsAvailable.value || _projects.value.none { it.id == id })) return
        resetConversation(id)
    }
    fun promoteArtifact(artifactId: String) {
        val id = _projectId.value ?: return
        val artifact = _artifacts.value.singleOrNull { it.id == artifactId } ?: return
        mutateProjects { old -> old.map { if (it.id == id) SiwcProjectPolicy.promote(it, artifact) else it } }
    }
    fun removeProjectSource(id: String, sourceId: String) {
        mutateProjects { old -> old.map { if (it.id == id) it.copy(sources = it.sources.filterNot { source -> source.id == sourceId }) else it } }
    }
    fun deleteProject(id: String) {
        if (!canChangeProject()) return
        _historyBusy.value = true
        scope.launch {
            try {
                // Fail closed on unreadable history: never silently orphan a private conversation.
                require(disk.list().none { it.unreadable || it.projectId == id })
                require(_projectId.value != id)
                val next = _projects.value.filterNot { it.id == id }
                disk.saveProjects(next)
                _projects.value = next
                _historyError.value = null
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { _historyError.value = "project_delete_blocked" }
            finally { _historyBusy.value = false }
        }
    }

    /** User-authored instructions, scoped to this conversation. Never import runtime facts or other accounts. */
    fun saveWorkInstructions(value: String) {
        if (!_ready.value || _streaming.value || _historyBusy.value || value.length > 12_000) return
        val previous = conversation
        val previousText = _workInstructions.value
        _historyBusy.value = true
        conversation = conversation.copy(customSystemPrompt = value.trim().ifBlank { null }, updatedAt = System.currentTimeMillis())
        _workInstructions.value = conversation.customSystemPrompt.orEmpty()
        scope.launch {
            try { checkpoint(); _historyError.value = null }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { conversation = previous; _workInstructions.value = previousText; _historyError.value = "history_save_failed" }
            finally { _historyBusy.value = false }
        }
    }
    fun setWorkTools(enabled: Boolean) { if (!_streaming.value && !_historyBusy.value) _workTools.value = enabled }

    companion object {
        private val processScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private val accountsById = mutableMapOf<String, SiwcDirectChat>()
        @Synchronized fun get(context: Context, account: SiwcAccount): SiwcDirectChat =
            accountsById.getOrPut(account.id) { SiwcDirectChat(SiwcAccounts.get(context), account,
                CoroutineScope(SupervisorJob(processScope.coroutineContext[Job]) + Dispatchers.Main.immediate),
                context.applicationContext).also { it.initialize() } }
        suspend fun savedConversations(context: Context, accountId: String): List<Conversation> =
            SiwcWorkStore(context, accountId).conversations().map { it.copy(sessionId = "", siwcAccountId = accountId) }

        suspend fun savedMessages(context: Context, accountId: String, id: String): List<ChatMessage> =
            SiwcWorkStore(context, accountId).load(id).withPreviewBytes()

        internal suspend fun stopAccount(id: String) = withContext(Dispatchers.Main.immediate) {
            val chat = synchronized(Companion) { accountsById[id] }
            chat?.let {
                it.closed = true
                it._ready.value = false
                it._models.value = emptyList()
                // Cancel and drain refresh, persistence and inference; turn finalizers finish their snapshot.
                it.scope.coroutineContext[Job]?.cancelAndJoin()
                it._ready.value = false
                it._mcpSelected.value = emptySet()
                it._webSearch.value = false
                it._workTools.value = false
                it._models.value = emptyList()
                it.catalog = emptyList()
                it.updateEfforts()
                it.resetConversation(null)
                synchronized(Companion) {
                    if (accountsById[id] === it) accountsById.remove(id)
                }
            }
        }
    }

    private fun initialize() {
        if (closed || _historyBusy.value || _ready.value) return
        _historyBusy.value = true
        scope.launch {
            try {
                _projects.value = disk.loadProjects()
                _projectsAvailable.value = true
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { _historyError.value = "project_restore_failed" }
            try {
                _conversations.value = savedConversations(context, account.id)
                disk.latest()?.let(::restore)
            }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { _historyError.value = "history_restore_failed" }
            finally { _historyBusy.value = false }
            // Corrupt or inaccessible history never blocks new sessions or overwrites old files.
            _ready.value = true
            refreshModels()
        }
    }

    private fun restore(snapshot: SiwcWorkSnapshot) {
        conversation = snapshot.conversation
        _conversationId.value = conversation.id
        _projectId.value = snapshot.projectId
        completed.clear(); completed.addAll(snapshot.completed)
        store.messages.value = snapshot.withPreviewBytes()
        store.attachments.value = emptyList()
        _runState.value = snapshot.run
        _modelId.value = snapshot.model
        _effort.value = snapshot.effort
        _budget.value = snapshot.budget
        _notice.value = snapshot.notice
        _plan.value = snapshot.plan
        _artifacts.value = snapshot.artifacts
        _workInstructions.value = conversation.customSystemPrompt.orEmpty()
        _workTools.value = false
        _error.value = null
        _mcpSelected.value = emptySet()
        _webSearch.value = false
        if (catalog.isNotEmpty() && catalog.none { it.slug == _modelId.value })
            _modelId.value = catalog.firstOrNull()?.slug.orEmpty()
        if (catalog.isNotEmpty()) updateEfforts()
    }

    fun retryHistory() { if (!_ready.value && !_historyBusy.value) initialize() }
    fun refreshHistory() {
        if (!_ready.value || _historyBusy.value || _streaming.value) return
        _historyBusy.value = true
        scope.launch {
            try { _history.value = disk.list(); _historyError.value = null }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { _historyError.value = "history_read_failed" }
            finally { _historyBusy.value = false }
        }
    }
    fun openHistory(id: String) {
        if (!_ready.value || _historyBusy.value || _streaming.value || id == conversation.id) return
        _historyBusy.value = true
        scope.launch {
            try { restore(disk.load(id)); _historyError.value = null }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { _historyError.value = "history_restore_failed" }
            finally { _historyBusy.value = false }
        }
    }
    fun deleteHistory(id: String) {
        if (!_ready.value || _historyBusy.value || _streaming.value) return
        _historyBusy.value = true
        scope.launch {
            try {
                disk.delete(id)
                _conversations.value = _conversations.value.filterNot { it.id == id }
                _history.value = _history.value.filterNot { it.id == id }
                if (id == conversation.id) resetConversation()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { _historyError.value = "history_delete_failed" }
            finally { _historyBusy.value = false }
        }
    }
    fun updateHistory(id: String, title: String? = null, archived: Boolean? = null) {
        if (!_ready.value || _historyBusy.value || _streaming.value) return
        _historyBusy.value = true
        scope.launch {
            try {
                fun update(old: Conversation) = old.copy(title = title ?: old.title,
                    archived = archived ?: old.archived, updatedAt = System.currentTimeMillis())
                if (id == conversation.id) {
                    val previous = conversation
                    conversation = update(previous)
                    try { checkpoint() } catch (failure: Exception) { conversation = previous; throw failure }
                } else {
                    val snapshot = disk.load(id)
                    val updated = update(snapshot.conversation).copy(sessionId = "", siwcAccountId = account.id)
                    disk.save(snapshot.copy(conversation = updated))
                    _conversations.value = (_conversations.value.filterNot { it.id == id } + updated)
                        .sortedByDescending { it.updatedAt }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { _historyError.value = "history_save_failed" }
            finally { _historyBusy.value = false }
        }
    }

    fun selectBudget(value: SiwcWorkBudget) { if (!_streaming.value) _budget.value = value }
    fun setWebSearch(enabled: Boolean) {
        if (_streaming.value) return
        _webSearch.value = enabled
        if (enabled) _mcpSelected.value = emptySet()
    }

    private fun phase(value: AgentRunPhase, steps: Int = _runState.value.completedSteps, target: String? = null,
        remoteSteps: Int = _runState.value.operationCounts.firstOrNull { it.category == ToolSemanticCategory.MCP }?.count ?: 0) {
        val old = _runState.value
        val now = System.currentTimeMillis()
        _runState.value = AgentRunSnapshot(conversationId = conversation.id, agent = AgentKind.CODEX,
            phase = value, targetObject = target, startedAtMs = if (old.conversationId != conversation.id || !old.isActive && value.isActive) now else old.startedAtMs,
            updatedAtMs = now, completedSteps = steps, pendingApprovalCount = if (value == AgentRunPhase.WAITING_APPROVAL) 1 else 0,
            operationCounts = if (remoteSteps == 0) emptyList() else listOf(OperationSummaryCount(ToolSemanticCategory.MCP, remoteSteps)))
        conversation = conversation.copy(updatedAt = now, runPhase = value, isRunning = value.isActive, notFullyIdle = value.isActive)
    }
    private suspend fun checkpoint() {
        try {
            disk.save(SiwcWorkSnapshot(conversation, store.messages.value, completed.toList(), _runState.value,
                _modelId.value, _effort.value, _budget.value, _notice.value, _plan.value, _artifacts.value, _projectId.value))
            _conversations.value = (listOf(conversation) + _conversations.value.filterNot { it.id == conversation.id })
                .sortedByDescending { it.updatedAt }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { throw SiwcException("history_save_failed") }
    }


    fun refreshModels() {
        if (closed || !_ready.value || _loading.value || _streaming.value || _historyBusy.value) return
        _loading.value = true
        if (!_usagePaused.value) _error.value = null
        scope.launch {
            try {
                val state = accounts.state()
                if (state.accounts.none { it.id == account.id && it.connected && it.planUsage })
                    throw SiwcException("plan_usage_not_enabled")
                val loadedCatalog = accounts.models(account.id)
                ensureActive()
                if (closed) return@launch
                catalog = loadedCatalog
                val list = catalog.map {
                    AiModel(id = it.slug, displayName = it.displayName, family = ModelFamily.OTHER,
                        supportsThinking = it.reasoningEfforts.isNotEmpty(), key = it.slug,
                        baseName = it.displayName, supportsImages = it.supportsImages)
                }
                _models.value = list
                if (list.none { it.id == _modelId.value }) _modelId.value = list.firstOrNull()?.id.orEmpty()
                updateEfforts()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: SiwcException) {
                _error.value = failure.diagnostic
                if (isAccountUnavailable(failure)) clearCatalog()
                if (failure.code == "subscription_sharing_invalid_user" || failure.httpStatus == 401) {
                    try { accounts.renewOnNextRequest(account.id) } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { }
                }
            }
            catch (_: Exception) { _error.value = "model_catalog_failed" }
            finally { _loading.value = false }
        }
    }

    private fun isAccountUnavailable(failure: SiwcException): Boolean =
        failure.code in setOf("signed_out", "sign_out_in_progress", "reauthorization_required",
            "plan_usage_not_enabled", "subscription_sharing_user_not_eligible",
            "chatpass_v2_scope_not_authorized", "chatpass_v2_invalid_authorization_context")

    private fun clearCatalog() {
        _models.value = emptyList()
        _modelId.value = ""
        catalog = emptyList()
        updateEfforts()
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
        if (!_ready.value || _historyBusy.value || _streaming.value) return "inference_in_progress"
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
        if (!_ready.value || _streaming.value || _historyBusy.value) return
        val project = _projectId.value?.takeIf { id -> _projectsAvailable.value && _projects.value.any { it.id == id } }
        resetConversation(project)
    }
    private fun resetConversation(project: String? = _projectId.value) {
        conversation = Conversation(agent = AgentKind.CODEX, sessionId = "", siwcAccountId = account.id)
        _projectId.value = project
        _conversationId.value = conversation.id
        _runState.value = AgentRunSnapshot.IDLE
        _webSearch.value = false
        _workTools.value = false
        _plan.value = emptyList()
        _artifacts.value = emptyList()
        _workInstructions.value = ""
        completed.clear()
        _mcpSelected.value = emptySet()
        _mcpOptions.value = emptyList()
        store.attachments.value = emptyList()
        store.messages.value = emptyList()
        _error.value = null
        _notice.value = null
    }

    fun send(content: String, suppliedAttachments: List<ChatAttachment>? = null): Boolean {
        if (_usagePaused.value) {
            _error.value = "subscription_sharing_usage_limit_exceeded · Check ChatGPT Settings → Usage"
            return false
        }
        val text = content.trim()
        val model = _modelId.value
        val pending = suppliedAttachments ?: store.attachments.value
        if (closed || !_ready.value || _historyBusy.value || (text.isBlank() && pending.isEmpty()) || _streaming.value || _loading.value ||
            _models.value.none { it.id == model }) return false
        val selected = catalog.firstOrNull { it.slug == model } ?: return false
        if (pending.size > SiwcInputLimits.MAX_ATTACHMENTS_PER_TURN ||
            completed.sumOf { item -> item.attachments.sumOf { it.size } } +
            pending.sumOf { it.size } > SiwcInputLimits.MAX_HISTORY_ATTACHMENT_BYTES ||
            pending.any { it.base64 == null || it.size !in 1L..SiwcInputLimits.MAX_ATTACHMENT_BYTES.toLong() }) {
            _error.value = "unsupported_attachment"; return false
        }
        conversation = conversation.copy(modelId = model)
        val userInput = SiwcMessage("user", text, pending)
        val input = (completed.toList() + userInput).toMutableList()
        val selectedMcp = _mcpSelected.value
        val taskBudget = _budget.value
        val useWorkTools = _workTools.value
        val project = _projectId.value?.let { id -> _projects.value.singleOrNull { it.id == id } }
        if (_projectId.value != null && (!_projectsAvailable.value || project == null)) {
            _error.value = "project_context_unavailable"; return false
        }
        val instructions = SiwcProjectPolicy.instructions(project, _workInstructions.value)
        // Freeze the authorized project source versions for this turn, never scan other chats.
        val projectSources = project?.sources.orEmpty()
        val useWebSearch = _webSearch.value && selectedMcp.isEmpty()
        if (useWebSearch && completed.any { item -> item.responseItems.any { it.text("type") == "function_call" && it.text("namespace") != SiwcWorkTools.NAMESPACE } }) {
            _error.value = "web_search_requires_separate_chat"; return false
        }
        if (selected.supportsImages == false && input.any { it.attachments.any { a -> a.isImage } }) {
            _error.value = "model_does_not_support_images"; return false
        }
        val reasoning = SiwcReasoning(_effort.value, selected.supportsReasoningSummary)
        val user = ChatMessage(conversationId = conversation.id, role = MessageRole.USER, content = text,
            modelId = model, attachments = pending)
        store.attachments.value = emptyList()
        val assistant = ChatMessage(conversationId = conversation.id, role = MessageRole.ASSISTANT, content = "",
            modelId = model, isStreaming = true)
        if (store.messages.value.isEmpty()) conversation = conversation.copy(title = text.take(100).ifBlank { pending.firstOrNull()?.name ?: "New Chat" })
        store.messages.value = store.messages.value + listOf(user, assistant)
        _streaming.value = true
        _plan.value = emptyList()
        phase(AgentRunPhase.QUEUED, 0, remoteSteps = 0)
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
            val sources = linkedSetOf<String>()
            fun publish(usage: TokenUsage? = null, streaming: Boolean = true) {
                store.messages.update { messages ->
                    messages.map { message ->
                        if (message.id != assistant.id) message
                        else message.copy(content = priorText + accumulator.text + (if (streaming) "" else formatSiwcSources(sources + accumulator.sources)), thoughtText = (priorSummary + accumulator.summary).takeIf(String::isNotBlank),
                            isStreaming = streaming, tokenUsage = usage, modelId = model, toolCalls = toolCards.toList())
                    }
                }
            }
            try {
                checkpoint() // Persist intent before any network request or external side effect.
                if (selectedMcp.isNotEmpty()) phase(AgentRunPhase.CALLING_MCP, 0)
                val namespaces = (if (selectedMcp.isEmpty()) emptyList() else mcp.discover(selectedMcp)) +
                    (if (useWebSearch) listOf(buildJsonObject { put("type", "web_search") }) else emptyList()) +
                    (if (useWorkTools) listOf(SiwcWorkTools.namespace(project != null)) else emptyList())
                var rounds = 0
                while (true) {
                    phase(AgentRunPhase.WAITING_MODEL, seenCalls.size)
                    accounts.stream(account.id, model, input, instructions = instructions, reasoning = reasoning, toolNamespaces = namespaces).collect { event ->
                        accumulator.accept(event)
                        when (event.text("type")) {
                            "response.output_text.delta", "response.refusal.delta" -> if (_runState.value.phase != AgentRunPhase.GENERATING) phase(AgentRunPhase.GENERATING, seenCalls.size)
                            "response.reasoning_summary_text.delta" -> if (_runState.value.phase != AgentRunPhase.THINKING) phase(AgentRunPhase.THINKING, seenCalls.size)
                            "response.web_search_call.in_progress", "response.web_search_call.searching" -> phase(AgentRunPhase.SEARCHING, seenCalls.size)
                        }
                        publish()
                    }
                    if (!accumulator.completed) throw SiwcException("incomplete_response")
                    sources += accumulator.sources
                    if (accumulator.usage == null) usageComplete = false
                    if (usageComplete) aggregateUsage = mergeSiwcUsage(aggregateUsage, accumulator.usage)
                    else aggregateUsage = null
                    val calls = accumulator.items.filter { it.text("type") == "function_call" }
                    if (calls.isEmpty()) {
                        if ((priorText + accumulator.text).isBlank() && transcript.isEmpty()) throw SiwcException("incomplete_response")
                        completed.add(userInput)
                        if (transcript.isEmpty()) completed.add(SiwcMessage("assistant", accumulator.text))
                        else {
                            transcript += accumulator.items
                            completed.add(SiwcMessage("assistant", "", responseItems = transcript.toList()))
                        }
                        publish(aggregateUsage, streaming = false)
                        phase(AgentRunPhase.COMPLETED, seenCalls.size)
                        success = true
                        break
                    }
                    if ((!useWorkTools && selectedMcp.isEmpty()) || ++rounds > taskBudget.rounds ||
                        seenCalls.size + calls.size > taskBudget.calls)
                        throw SiwcException("mcp_call_limit")
                    val continuation = accumulator.items.toMutableList()
                    for (call in calls) {
                        val id = call.text("call_id")?.takeIf { it.isNotBlank() && it.length <= 256 }
                            ?: throw SiwcException("invalid_function_call")
                        if (!seenCalls.add(id)) throw SiwcException("duplicate_function_call")
                        if (call.text("namespace") == SiwcWorkTools.NAMESPACE) {
                            val result = if (!useWorkTools) "Work tools are not enabled." else try {
                                val args = SiwcWorkTools.arguments(call)
                                when (call.text("name")) {
                                    "update_plan" -> { _plan.value = SiwcWorkTools.plan(args); "Plan updated." }
                                    "list_artifacts" -> SiwcWorkTools.listArtifacts(args, _artifacts.value)
                                    "read_artifact" -> SiwcWorkTools.readArtifact(args, _artifacts.value)
                                    "list_project_sources" -> if (project == null) "No project selected." else SiwcWorkTools.listArtifacts(args, projectSources)
                                    "read_project_source" -> if (project == null) "No project selected." else SiwcWorkTools.readArtifact(args, projectSources)
                                    "create_artifact" -> {
                                        val artifact = SiwcWorkTools.artifact(args, _artifacts.value)
                                        _artifacts.value = _artifacts.value + artifact
                                        "Created private artifact: " + artifact.name + " (id: " + artifact.id + "). User can export from the artifacts page."
                                    }
                                    else -> "Unknown work tool."
                                }
                            } catch (_: IllegalArgumentException) { "Invalid work arguments or artifact limit exceeded." }
                              catch (_: IllegalStateException) { "Invalid work arguments." }
                            phase(AgentRunPhase.WAITING_MODEL, seenCalls.size)
                            continuation += siwcFunctionOutput(id, result)
                            // Keep the artifact/plan durable before claiming success to the model.
                            checkpoint()
                            continue
                        }
                        val request = mcp.approval(call)
                        val label = request?.let { it.server + " · " + it.tool } ?: "Unknown MCP tool"
                        val card = ToolCall(id = id, name = label, toolType = ToolType.MCP, command = label,
                            status = "RUNNING", inputRaw = request?.arguments)
                        toolCards += card
                        phase(AgentRunPhase.WAITING_APPROVAL, seenCalls.size - 1, label)
                        publish()
                        checkpoint()
                        val result = if (request == null) SiwcMcpResult("Tool or arguments not allowed.", false)
                        else if (!askMcp(request)) SiwcMcpResult("User denied the call.", false)
                        else {
                            val state = accounts.state()
                            if (state.accounts.none { it.id == account.id && it.connected && it.planUsage })
                                throw SiwcException("plan_usage_not_enabled")
                            phase(AgentRunPhase.CALLING_MCP, seenCalls.size - 1, label)
                            checkpoint() // A restart cannot mistake an admitted call for a never-issued call.
                            mcp.execute(call, request)
                        }
                        toolCards[toolCards.lastIndex] = card.copy(status = if (result.success) "SUCCESS" else "FAILED", output = result.text)
                        publish()
                        continuation += siwcFunctionOutput(id, result.text)
                        phase(AgentRunPhase.WAITING_MODEL, seenCalls.size,
                            remoteSteps = toolCards.size)
                        checkpoint()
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
                _error.value = failure.diagnostic
                _notice.value = Notice.INCOMPLETE
                if (isAccountUnavailable(failure)) clearCatalog()
                if (failure.code == "subscription_sharing_usage_limit_exceeded") _usagePaused.value = true
                if (failure.code == "subscription_sharing_invalid_user" || failure.httpStatus == 401) {
                    try { accounts.renewOnNextRequest(account.id) } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { }
                }
            } catch (_: Exception) {
                _error.value = "inference_failed"
                _notice.value = Notice.INCOMPLETE
            } finally {
                // Cleanup must not leave the turn stuck if a remote transport fails while closing.
                runCatching { mcp.close() }
                if (!success) {
                    toolCards.replaceAll { if (it.status == "RUNNING") it.copy(status = "TERMINATED",
                        output = "Interrupted; remote execution outcome may be unknown. Do not retry automatically.") else it }
                    if ((priorText + accumulator.text).isBlank() && (priorSummary + accumulator.summary).isBlank() && toolCards.isEmpty())
                        store.messages.update { list -> list.filterNot { it.id == assistant.id } }
                    else publish(streaming = false)
                    // Keep attachment previews for failed turns, but release their replay payloads.
                    store.messages.update { list -> list.map { message ->
                        if (message.id == user.id) message.copy(attachments = message.attachments.map { it.copy(base64 = null) })
                        else message
                    } }
                }
                if (!success) phase(if (_notice.value == Notice.STOPPED) AgentRunPhase.CANCELED else AgentRunPhase.FAILED, seenCalls.size)
                // The page can detach. On process death only saved evidence is restored, never tool execution.
                withContext(NonCancellable) {
                    try { checkpoint() }
                    catch (_: Exception) { _historyError.value = "history_save_failed" }
                }
                _streaming.value = false
            }
        }
        turn = job
        job.start()
        return true
    }

    /** Explicitly prepare a NEW turn from recorded evidence; no request, tool or retry is dispatched. */
    fun prepareContinuation(): String? {
        if (!_ready.value || _streaming.value || _historyBusy.value || _notice.value == null) return null
        val draft = siwcContinuationDraft(store.messages.value, _plan.value, _artifacts.value) ?: return null
        // The evidence may contain private MCP results. Do not implicitly send it to search or external services.
        _webSearch.value = false
        _mcpSelected.value = emptySet()
        return draft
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
    var sources: List<String> = emptyList()
        private set

    fun accept(event: JsonObject) {
        check(!completed) { "event_after_completion" }
        when (event.string("type")) {
            "response.output_text.delta", "response.refusal.delta" -> output.append(event.string("delta").orEmpty())
            "response.reasoning_summary_text.delta" -> reasoning.append(event.string("delta").orEmpty())
            "response.completed" -> {
                val response = event["response"] as? JsonObject ?: throw SiwcException("invalid_completion")
                items = (response["output"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
                    .filter { it.text("type") in setOf("message", "reasoning", "function_call", "web_search_call") }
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
                sources = extractSiwcSources(items)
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

/** Official Responses URL citations; only real annotated HTTP(S) URLs, not model-invented sources. */
internal fun extractSiwcSources(items: List<JsonObject>): List<String> =
    items.filter { it.text("type") == "message" && it.text("role") == "assistant" }
        .flatMap { (it["content"] as? JsonArray).orEmpty() }
        .flatMap { (it as? JsonObject)?.get("annotations") as? JsonArray ?: JsonArray(emptyList()) }
        .mapNotNull { it as? JsonObject }
        .filter { it.text("type") == "url_citation" }
        .mapNotNull { it.text("url")?.takeIf { url ->
            url.length <= 2048 && runCatching { java.net.URI(url).let { uri ->
                uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank() && uri.userInfo == null
            } }.getOrDefault(false)
        } }.distinct().take(40)

private fun formatSiwcSources(urls: Collection<String>): String =
    if (urls.isEmpty()) "" else "\n\n" + urls.distinct().take(40).mapIndexed { index, url ->
        "[${index + 1}](<${url}>)"
    }.joinToString(" ")
