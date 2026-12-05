package ai.antigem.data.agent

import android.content.Context
import ai.antigem.data.agent.openai.SiwcAccount
import ai.antigem.data.agent.openai.SiwcAccounts
import ai.antigem.data.agent.openai.SiwcDirectChat
import ai.antigem.domain.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Direct ChatGPT inference is a conversation owner, not a local CLI or ACP provider. */
@OptIn(ExperimentalCoroutinesApi::class)
class SiwcChatProvider(private val context: Context, private val scope: CoroutineScope) : AgentChatControlBackend {
    private val accounts = SiwcAccounts.get(context)
    private val engines = mutableMapOf<String, SiwcDirectChat>()
    private val watchers = mutableMapOf<String, Job>()
    private var saved = emptyList<Conversation>()
    private var indexedAccounts = emptySet<String>()
    private val _active = MutableStateFlow<SiwcDirectChat?>(null)
    val active = _active.asStateFlow()
    private val _conversations = MutableStateFlow<List<Conversation>>(emptyList())
    val conversations = _conversations.asStateFlow()

    private fun <T> observe(default: T, flow: (SiwcDirectChat) -> Flow<T>): StateFlow<T> =
        active.flatMapLatest { chat -> if (chat == null) flowOf(default) else flow(chat) }
            .stateIn(scope, SharingStarted.Eagerly, default)

    val current = observe<Conversation?>(null) { it.currentConversation }
    val messages = observe<List<ChatMessage>>(emptyList()) { it.messages }
    val models = observe<List<AiModel>>(emptyList()) { it.models }
    val modelId = observe("") { it.modelId }
    val loading = observe(false) { it.loading }
    val historyBusy = observe(false) { it.historyBusy }
    val streaming = observe(false) { it.streaming }
    val error = observe<String?>(null) { chat ->
        combine(chat.error, chat.historyError) { request, history -> request ?: history }
    }
    val runState = observe(AgentRunSnapshot.IDLE) { it.runState }

    val controls = observe<AgentChatControls?>(null) { chat ->
        val selection = combine(chat.models, chat.modelId, chat.efforts, chat.effort, chat.approval) { models, id, efforts, effort, approval ->
            AgentChatControls(conversationId = "", models = models, modelId = id,
                options = if (efforts.isEmpty()) emptyList() else listOf(
                    AgentControl("reasoning_effort", "Reasoning", effort ?: "default",
                        listOf(AgentControlChoice("default", "Default")) + efforts.map { AgentControlChoice(it, it) },
                        category = "thought_level")),
                approval = approval?.let {
                    AgentApproval(it.id, it.server + " · " + it.tool, it.arguments,
                        listOf(AgentControlChoice("allow", "Allow"), AgentControlChoice("deny", "Deny")), "deny")
                })
        }
        val connection = combine(chat.currentConversation, chat.ready, chat.loading, chat.historyBusy) { conv, ready, loading, history ->
            Triple(conv.id, ready, loading || history)
        }
        combine(selection, connection, chat.usagePaused) { selected, (id, ready, busy), paused ->
            val available = selected.models.any { it.id == selected.modelId }
            selected.copy(conversationId = id,
                connection = when {
                    busy || !ready -> AgentConnection.CONNECTING
                    available -> AgentConnection.READY
                    else -> AgentConnection.DISCONNECTED
                },
                canSend = ready && !busy && available && !paused)
        }
    }

    private fun publish() {
        _conversations.value = (saved.filter { it.siwcAccountId !in engines } +
            engines.values.flatMap { it.conversations.value }).distinctBy { it.id }.sortedByDescending { it.updatedAt }
    }

    suspend fun selectedAccount(): SiwcAccount? {
        val state = accounts.state()
        return state.accounts.firstOrNull { it.id == state.activeId && it.connected && it.planUsage }
    }

    suspend fun refreshAccounts() {
        val state = accounts.state()
        val usable = state.accounts.filter { it.connected && it.planUsage }.map { it.id }.toSet()
        (engines.keys - usable).forEach { id ->
            watchers.remove(id)?.cancel()
            val old = engines.remove(id)
            if (_active.value === old) _active.value = null
        }
        val newAccounts = usable - indexedAccounts - engines.keys
        saved = saved.filter { it.siwcAccountId in usable } + newAccounts.flatMap { SiwcDirectChat.savedConversations(context, it) }
        indexedAccounts = usable
        publish()
    }

    fun refresh() {
        scope.launch {
            try { refreshAccounts() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* existing sessions remain visible */ }
        }
    }

    private suspend fun engine(accountId: String): SiwcDirectChat? {
        val account = accounts.state().accounts.firstOrNull { it.id == accountId && it.connected && it.planUsage } ?: return null
        val chat = SiwcDirectChat.get(context, account)
        if (engines[accountId] !== chat) {
            watchers.remove(accountId)?.cancel()
            engines[accountId] = chat
            watchers[accountId] = scope.launch { chat.conversations.collect { publish() } }
        }
        if (withTimeoutOrNull(15_000L) { chat.ready.first { it }; true } != true) return null
        publish()
        return chat
    }

    private fun accountFor(id: String): String? =
        active.value?.takeIf { it.currentConversation.value.id == id }?.account?.id
            ?: conversations.value.firstOrNull { it.id == id }?.siwcAccountId

    fun owns(id: String): Boolean = accountFor(id) != null

    suspend fun open(accountId: String, id: String? = null, fresh: Boolean = false): Conversation? {
        val chat = engine(accountId) ?: return null
        if (id != null && chat.currentConversation.value.id != id) {
            if (chat.streaming.value || chat.historyBusy.value) return null
            chat.openHistory(id)
            if (withTimeoutOrNull(15_000L) { chat.historyBusy.first { !it }; true } != true ||
                chat.currentConversation.value.id != id) return null
        } else if (fresh && !chat.streaming.value) {
            if (chat.historyBusy.value) return null
            chat.newConversation()
        } else if (fresh && chat.streaming.value) return null
        _active.value = chat
        if (chat.models.value.isEmpty()) chat.refreshModels()
        return chat.currentConversation.value
    }

    private fun focused(id: String): SiwcDirectChat? = active.value?.takeIf { it.currentConversation.value.id == id }
    override fun controls(conversationId: String): AgentChatControls? = controls.value?.takeIf { it.conversationId == conversationId }
    override fun connect(conversationId: String) { focused(conversationId)?.refreshModels() }
    override fun sendPrompt(conversationId: String, content: String, attachments: List<ChatAttachment>): Boolean =
        focused(conversationId)?.send(content, attachments) == true
    override fun selectModel(conversationId: String, modelId: String) { focused(conversationId)?.selectModel(modelId) }
    override fun selectOption(conversationId: String, optionId: String, choiceId: String) {
        if (optionId == "reasoning_effort") focused(conversationId)?.selectEffort(choiceId.takeUnless { it == "default" })
    }
    override fun answerApproval(conversationId: String, requestId: String, choiceId: String?) {
        focused(conversationId)?.answerMcp(requestId, choiceId == "allow")
    }
    fun stop(id: String) {
        accountFor(id)?.let(engines::get)?.takeIf { it.currentConversation.value.id == id }?.stop()
    }
    suspend fun delete(id: String): Boolean {
        val chat = accountFor(id)?.let { engine(it) } ?: return false
        if (chat.streaming.value || chat.historyBusy.value) return false
        chat.deleteHistory(id)
        return withTimeoutOrNull(15_000L) {
            chat.historyBusy.first { !it }
            val removed = chat.conversations.value.none { it.id == id } && chat.currentConversation.value.id != id
            publish()
            removed
        } == true
    }
    fun rename(id: String, title: String) {
        scope.launch { accountFor(id)?.let { engine(it)?.updateHistory(id, title = title) } }
    }
    fun archive(id: String, archived: Boolean) {
        scope.launch { accountFor(id)?.let { engine(it)?.updateHistory(id, archived = archived) } }
    }
    suspend fun loadMessages(id: String): List<ChatMessage> {
        focused(id)?.let { return it.messages.value }
        val accountId = accountFor(id) ?: return emptyList()
        return SiwcDirectChat.savedMessages(context, accountId, id)
    }
}
