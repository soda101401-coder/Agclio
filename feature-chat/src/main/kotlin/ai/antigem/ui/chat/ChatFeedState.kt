package ai.antigem.ui.chat

import ai.antigem.data.agent.isPaseoDraftId

import ai.antigem.data.agent.AgentBackendRegistry
import ai.antigem.data.agent.AgentBackendRegistry.Owner
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.animation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.FirstPromptHandoff
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.toSemanticCategory
import ai.antigem.theme.*
import ai.antigem.ui.components.CodeBlockCache
import ai.antigem.ui.components.MarkdownBlock
import ai.antigem.ui.designsystem.LocalMaterialPageActive
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.conflate

private val AGY_MODEL_SUFFIX_REGEX =
    Regex("\\s*\\((Extra Low|Extra High|XHigh|Extra|Max|High|Medium|Low|Med|Thinking)\\)", RegexOption.IGNORE_CASE)

/** ACP and Paseo own their controls; a new native chat defaults to AGY. */
internal fun nativeChatAgent(agent: AgentKind?, acp: Boolean, paseo: Boolean): AgentKind? =
    if (acp || paseo) null else agent ?: AgentKind.AGY



/** Classify the focused conversation once, outside the large composable's flow analysis. */
internal class ChatAgentMode(conversation: ai.antigem.domain.model.Conversation?, draftAgent: AgentKind = AgentKind.AGY) {
    private val owner = AgentBackendRegistry.classifyOwner(conversation)
    val isPaseo = owner == Owner.PASEO
    val isAcp = owner == Owner.ACP
    val nativeAgent = nativeChatAgent(conversation?.agent ?: draftAgent, isAcp, isPaseo)
    val isClaude = nativeAgent == AgentKind.CLAUDE
    val isOpenCode = nativeAgent == AgentKind.OPENCODE
    val isCodex = nativeAgent == AgentKind.CODEX
    val isDsh = nativeAgent == AgentKind.DSH
    val isAgy = nativeAgent == AgentKind.AGY
}

/** Resolve the model pill once, retaining each native agent's own fallback semantics. */
@Composable
internal fun chatDisplayModel(
    mode: ChatAgentMode,
    conversation: ai.antigem.domain.model.Conversation?,
    paseoSelection: ai.antigem.data.agent.paseo.PaseoSelectionState,
    paseoProviders: List<ai.antigem.data.agent.paseo.PaseoProvider>,
    selectedModelId: String,
    availableModels: List<AiModel>,
    enabledModels: List<AiModel>,
    preferredModelName: String,
    refreshing: Boolean,
    claudeModelsFailed: Boolean,
    openCodeModelsFailed: Boolean,
    codexModelsFailed: Boolean,
    dshModelsFailed: Boolean = false,
    codexModelScope: String? = null,
): AiModel {
    val model = when {
        mode.isAcp -> enabledModels.find { it.id == selectedModelId }
            ?: AiModel(selectedModelId, "选择模型", family = ai.antigem.domain.model.ModelFamily.OTHER, supportsThinking = false)
        mode.isPaseo -> {
            val provider = conversation?.paseoProvider ?: paseoSelection.provider
            val id = selectedModelId.ifBlank {
                paseoSelection.model.orEmpty().takeIf { isPaseoDraftId(conversation?.id) }.orEmpty()
            }
            AiModel(
                id = id.ifBlank { provider.orEmpty() },
                displayName = paseoProviders.firstOrNull { it.id == provider }?.models
                    ?.firstOrNull { it.id == id }?.label
                    ?: id.takeIf(String::isNotBlank)
                    ?: stringResource(R.string.main_ui_choose_model),
                family = ai.antigem.domain.model.ModelFamily.OTHER,
            )
        }
        mode.isClaude || mode.isOpenCode || mode.isCodex || mode.isDsh -> {
            val models = if (mode.isClaude) availableModels else enabledModels
            val matchedModel = models.find { it.id == selectedModelId }
                ?: if (mode.isDsh && selectedModelId.isNotBlank()) {
                    val bareSelected = selectedModelId.substringAfter(':', selectedModelId)
                    models.find { it.id.substringAfter(':', it.id).equals(bareSelected, ignoreCase = true) }
                } else null
                ?: if (models.isNotEmpty() && (selectedModelId.isBlank() || selectedModelId == "default")) {
                    models.firstOrNull { it.isDefault } ?: models.first()
                } else null
            val retainedCodexLabel = if (mode.isCodex) {
                val handoff = conversation?.firstPromptHandoff
                var label by remember(codexModelScope, handoff?.draftId ?: conversation?.id, selectedModelId) {
                    mutableStateOf<String?>(null)
                }
                matchedModel?.let { matched -> SideEffect { label = matched.displayName } }
                label.takeIf { handoff != null && !codexModelsFailed }
            } else null
            matchedModel ?: run {
                val failed = when {
                    mode.isClaude -> claudeModelsFailed
                    mode.isOpenCode -> openCodeModelsFailed
                    mode.isDsh -> dshModelsFailed
                    else -> codexModelsFailed
                }
                val name = when {
                    retainedCodexLabel != null -> retainedCodexLabel
                    refreshing -> stringResource(R.string.main_ui_loading_models)
                    failed && mode.isClaude -> stringResource(R.string.main_ui_models_unavailable)
                    failed -> stringResource(R.string.main_ui_no_models)
                    !mode.isClaude && selectedModelId.isNotBlank() -> when {
                        mode.isOpenCode -> selectedModelId.substringAfter('/')
                        mode.isDsh -> selectedModelId.substringAfter(':')
                        else -> selectedModelId
                    }
                    else -> stringResource(R.string.main_ui_choose_model)
                }
                val fallback = AiModel(selectedModelId.ifBlank { "default" }, name)
                when {
                    mode.isClaude -> fallback.copy(family = ai.antigem.domain.model.ModelFamily.CLAUDE)
                    mode.isCodex || mode.isDsh -> fallback.copy(family = ai.antigem.domain.model.ModelFamily.OTHER)
                    else -> fallback
                }
            }
        }
        else -> AiModel.findInList(enabledModels, selectedModelId, preferredModelName)
    }
    if (!mode.isAgy || mode.isAcp) return model
    val cleanName = model.displayName
        .replace(AGY_MODEL_SUFFIX_REGEX, "")
        .trim()
    return if (cleanName.isNotBlank() && cleanName != model.displayName) model.copy(displayName = cleanName) else model
}

/** Observe and refresh only the focused owner's native command catalog. */
@Composable
internal fun rememberChatSlashCommands(
    mode: ChatAgentMode,
    conversation: ai.antigem.domain.model.Conversation?,
    listedConversationId: String?,
    agyHubUrl: String,
    hubOnline: Boolean,
    paseoConnected: Boolean,
    viewModel: ChatViewModel,
): List<ai.antigem.data.remote.SlashCommandItem> {
    val commands by viewModel.focusedBackendSlashCommands.collectAsStateWithLifecycle()
    if (mode.isAgy && !mode.isAcp && !mode.isPaseo) {
        val scope = agyCommandScope(agyHubUrl, conversation, listedConversationId)
        val identity by ai.antigem.data.local.LocalServerManager.agyHubPreviewStatus.collectAsStateWithLifecycle()
        LaunchedEffect(scope, hubOnline, identity.accountRevision, identity.generation) {
            if (hubOnline) ai.antigem.data.remote.SlashCommandsCache.getCommands(agyHubUrl, scope = scope)
        }
    }

    // the "/" menu follows the open chat's project
    LaunchedEffect(conversation?.id, conversation?.workspaceUri, conversation?.agent, conversation?.paseo, conversation?.paseoProvider, conversation?.modelId, paseoConnected) {
        viewModel.refreshFocusedSlashCommands(mode)
    }

    return commands
}

internal data class FeedInput(
    val messages: List<ChatMessage>,
    val model: String,
    val names: (String) -> String,
    val policy: ai.antigem.domain.model.ChatDisplayPolicy,
    val minimum: Int,
    val planInComposer: Boolean,
    val firstPromptHandoff: FirstPromptHandoff? = null,
)

/** Own the message projection and cache warming for one conversation. */
@Composable
internal fun rememberChatFeedItems(convKey: String, input: FeedInput): State<List<ChatFeedItem>> {
    val keyedInput by rememberUpdatedState(convKey to input)
    val codeToWarm = remember { MutableStateFlow<List<MarkdownBlock.Code>>(emptyList()) }
    // Keep a single produceState across convKey transitions so draft -> created thread ID promotion
    // can retain the same user row without rendering another conversation's feed.
    val projectedFeed by produceState(convKey to emptyList<ChatFeedItem>()) {
        var activeConvKey = convKey
        var awaitingSelectedMessages = true
        var parser = ChatFeedCache.SessionParser()
        var previousInput: FeedInput? = null
        var previousWindow = emptyList<ChatMessage>()
        var previousFeed: List<ChatFeedItem> = emptyList()
        var lastProjectionNanos = 0L
        snapshotFlow { keyedInput }.conflate().collect { (currentConvKey, currentInput) ->
            if (currentConvKey == activeConvKey && lastProjectionNanos != 0L) {
                val elapsedMs = (System.nanoTime() - lastProjectionNanos) / 1_000_000L
                val remainingMs = 16L - elapsedMs
                if (remainingMs > 0L) kotlinx.coroutines.delay(remainingMs)
            }
            if (currentConvKey != activeConvKey) {
                activeConvKey = currentConvKey
                awaitingSelectedMessages = true
                parser = ChatFeedCache.SessionParser()
                previousInput = null
                previousWindow = emptyList()
                previousFeed = emptyList()
                codeToWarm.value = emptyList()
            }
            if (awaitingSelectedMessages) {
                // Focus and message flows publish independently; do not relabel inputs from
                // the old chat just because a new conversation key has arrived.
                if (currentInput.messages.isEmpty() ||
                    currentInput.messages.any { !it.belongsToFeed(currentConvKey) }
                ) return@collect
                awaitingSelectedMessages = false
            }
            if (currentInput.messages.isEmpty()) {
                previousInput = currentInput
                previousWindow = emptyList()
                previousFeed = emptyList()
                codeToWarm.value = emptyList()
                value = currentConvKey to emptyList()
                return@collect
            }
            val currentParser = parser
            val itemsForKey = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                val previous = previousInput
                val items = if (previous != null && previous.messages === currentInput.messages &&
                    previous.model == currentInput.model && previous.names === currentInput.names) previousFeed
                else ChatFeedCache.buildFeedItems(currentInput.messages, currentInput.model, dividers = true,
                    modelName = currentInput.names, parser = currentParser)
                if (previous?.messages !== currentInput.messages) {
                    val recent = ChatFeedCache.prewarmWindow(currentInput.messages)
                    if (recent != previousWindow) {
                        codeToWarm.value = currentParser.completedCode(recent)
                        previousWindow = recent
                    }
                }
                previousInput = currentInput
                previousFeed = items
                currentParser.applyDisplayPolicy(
                    items = items,
                    policy = currentInput.policy,
                    expandedKeys = emptySet(),
                    foldMinimum = currentInput.minimum
                ).let { displayed ->
                    withExactUserRenderIdentity(if (currentInput.planInComposer) withoutCurrentTurnPlans(displayed) else displayed)
                }
            }
            value = currentConvKey to itemsForKey
            lastProjectionNanos = System.nanoTime()
        }
    }
    // Inline text keys include actual display density and handlers. A null-density warmup
    // cannot hit those entries. Only syntax highlighting is independent of the rendered row.
    if (LocalMaterialPageActive.current != false) {
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        val isDarkTheme = ai.antigem.theme.isAppInDarkTheme()
        LaunchedEffect(codeToWarm, lifecycle, isDarkTheme) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                    codeToWarm.collect { blocks ->
                        for (block in blocks) {
                            ensureActive()
                            CodeBlockCache.prewarm(block.code, block.language)
                        }
                    }
                }
            }
        }
    }

    // Snapshot reads filter synchronously; a completed projection is never shown under another
    // conversation just because its background successor has not finished.
    return remember {
        derivedStateOf {
            val (owner, items) = projectedFeed
            val (selected, latest) = keyedInput
            feedForSelection(owner, items, selected, latest.messages, latest.firstPromptHandoff)
        }
    }
}

internal fun feedForSelection(
    owner: String,
    items: List<ChatFeedItem>,
    selected: String,
    messages: List<ChatMessage>,
    handoff: FirstPromptHandoff?,
): List<ChatFeedItem> {
    if (handoff?.draftId == owner && handoff.conversationId == selected) {
        val draftItems = items.ifEmpty { firstUserFeed(owner, messages) }
        val draftUser = draftItems.filterIsInstance<ChatFeedItem.User>().singleOrNull()
        if (draftUser?.message?.conversationId == owner && draftUser.stableClientKey == handoff.clientId &&
            draftItems.all { it is ChatFeedItem.User || it is ChatFeedItem.Divider } &&
            !draftUser.message.isSupplement && ConversationScrollCache.get(selected) == null
        ) {
            // The backend binds this exact prompt to the new conversation.
            val samePrompt = messages.singleOrNull {
                it.role == MessageRole.USER && it.renderClientId == handoff.clientId && !it.isSupplement
            }
            val userRow = when {
                messages.isNotEmpty() && messages.all { it.belongsToFeed(selected) } ->
                    samePrompt?.let(ChatFeedCache::userRow)
                messages.isEmpty() || (samePrompt != null && messages.all { it.belongsToFeed(owner) }) ->
                    draftUser.copy(message = draftUser.message.copy(conversationId = selected))
                else -> null
            }
            if (userRow != null) {
                return withExactUserRenderIdentity(draftItems.map { if (it is ChatFeedItem.User) userRow else it })
            }
        }
    }
    if (messages.isEmpty()) return emptyList()
    val current = if (owner == selected) items
        else retainDraftSendAcrossPromotion(owner, selected, items, messages)
    return current.ifEmpty { firstUserFeed(selected, messages) }
}

internal fun focusedChatRunSnapshot(
    conversation: Conversation?,
    snapshots: ai.antigem.data.session.SessionRunDirectory,
): AgentRunSnapshot {
    if (conversation == null) return AgentRunSnapshot.IDLE
    return snapshots[conversation]
        ?: conversation.firstPromptHandoff?.takeIf { it.conversationId == conversation.id }?.let { handoff ->
            snapshots[conversation.copy(id = handoff.draftId)]
                ?.takeIf { it.agent == conversation.agent && it.phase == AgentRunPhase.WAITING_MODEL }
                ?.copy(conversationId = conversation.id)
        }
        ?: AgentRunSnapshot.IDLE
}


private fun ChatMessage.belongsToFeed(conversationKey: String): Boolean =
    if (conversationKey == "empty") conversationId.isEmpty() || conversationId == "empty" || conversationId == "new"
    else conversationId == conversationKey

/** Only live first sends can use the short feed; history needs its complete list to restore scrolling. */
internal fun firstUserFeed(conversationKey: String, messages: List<ChatMessage>): List<ChatFeedItem> {
    if (ConversationScrollCache.get(conversationKey) != null) return emptyList()
    val first = messages.indexOfFirst { it.role != MessageRole.SYSTEM }
    val user = messages.getOrNull(first) ?: return emptyList()
    if (user.role != MessageRole.USER || user.isSupplement || messages.indices.any { index ->
            val message = messages[index]
            !message.belongsToFeed(conversationKey) ||
                (index != first && message.role != MessageRole.SYSTEM &&
                    (message.role != MessageRole.ASSISTANT || !message.isStreaming))
        }
    ) return emptyList()
    return withExactUserRenderIdentity(ChatFeedCache.buildFeedItems(listOf(user), "", dividers = true))
}

internal fun retainDraftSendAcrossPromotion(
    owner: String,
    selected: String,
    items: List<ChatFeedItem>,
    latestMessages: List<ChatMessage>,
): List<ChatFeedItem> {
    fun isDraft(key: String) = key == "new" || key == "empty" || isPaseoDraftId(key)
    if (!isDraft(owner) || isDraft(selected) || items.any { it !is ChatFeedItem.User && it !is ChatFeedItem.Divider }) {
        return emptyList()
    }
    val user = items.filterIsInstance<ChatFeedItem.User>().singleOrNull() ?: return emptyList()
    val promoted = latestMessages.singleOrNull {
        it.role == MessageRole.USER && it.conversationId == selected &&
            (it.id == user.message.id ||
                (user.stableClientKey != null && it.renderClientId == user.stableClientKey))
    } ?: return emptyList()
    // Rebuild from the new conversation's source message so actions point at the new ID.
    return withExactUserRenderIdentity(items.map { if (it is ChatFeedItem.User) ChatFeedCache.userRow(promoted) else it })
}

private val CHAT_LEADING_SLASH_CMD_REGEX = Regex("""^/([A-Za-z][A-Za-z0-9_-]*)(?:\s|$)""")

/**
 * Unified fallback run status for slash commands across all agent backends (AGY, Codex, Claude,
 * DeepSeek/DSH, OpenCode, ACP, Paseo). Never overrides an explicit backend label or active tool phase.
 */
internal fun applySlashCommandRunStatus(
    snapshot: ai.antigem.domain.model.AgentRunSnapshot,
    messages: List<ChatMessage>,
): ai.antigem.domain.model.AgentRunSnapshot {
    if (!snapshot.isActive || snapshot.label.isNotBlank()) return snapshot
    val turnStartIndex = messages.indexOfLast { it.role == MessageRole.USER && !it.isSupplement }
    if (turnStartIndex < 0) return snapshot
    val firstLine = messages[turnStartIndex].content.trimStart().lineSequence().firstOrNull()?.trim() ?: return snapshot
    val slashCmd = CHAT_LEADING_SLASH_CMD_REGEX.find(firstLine)?.groupValues?.get(1)?.lowercase() ?: return snapshot
    val hasAssistantText = messages.subList(turnStartIndex + 1, messages.size)
        .any { it.role == MessageRole.ASSISTANT && it.content.isNotBlank() }
    return when {
        slashCmd == "compact" && !hasAssistantText && snapshot.phase in setOf(
            ai.antigem.domain.model.AgentRunPhase.QUEUED,
            ai.antigem.domain.model.AgentRunPhase.WAITING_MODEL,
            ai.antigem.domain.model.AgentRunPhase.THINKING,
            ai.antigem.domain.model.AgentRunPhase.GENERATING,
        ) -> snapshot.copy(phase = ai.antigem.domain.model.AgentRunPhase.COMPACTING)
        slashCmd != "compact" && snapshot.phase in setOf(
            ai.antigem.domain.model.AgentRunPhase.QUEUED,
            ai.antigem.domain.model.AgentRunPhase.WAITING_MODEL,
        ) -> snapshot.copy(label = "正在执行 /$slashCmd")
        else -> snapshot
    }
}

/** The send state can update before the asynchronously projected chat rows. */
internal fun isLatestTurnInFeed(
    messages: List<ChatMessage>,
    feedItems: List<ChatFeedItem>,
    handoff: FirstPromptHandoff? = null,
): Boolean {
    val user = messages.lastOrNull { it.role == MessageRole.USER && !it.isSupplement } ?: return true
    val displayed = feedItems.lastOrNull { it is ChatFeedItem.User && !it.message.isSupplement } as? ChatFeedItem.User
        ?: return false
    if (displayed.message.conversationId != user.conversationId &&
        (handoff?.draftId != user.conversationId || handoff.conversationId != displayed.message.conversationId ||
            displayed.stableClientKey != handoff.clientId ||
            user.renderClientId != handoff.clientId)
    ) return false
    if (displayed.message.id == user.id) return true
    // The optimistic bubble and provider echo may be published on different frames.
    val clientKey = displayed.stableClientKey ?: return false
    return user.renderClientId == clientKey && messages.count {
        it.role == MessageRole.USER && it.renderClientId == clientKey
    } == 1
}

/** Resolve the row and its label from the same inputs; terminal state never remounts a running row. */
internal fun chatTailWorkingSnapshot(
    messages: List<ChatMessage>,
    run: AgentRunSnapshot,
    isActivelyRunning: Boolean,
    feedItems: List<ChatFeedItem>,
    pendingNativeInteraction: Boolean,
    handoff: FirstPromptHandoff? = null,
): AgentRunSnapshot? {
    val last = messages.lastOrNull()
    val turnStart = messages.indexOfLast { it.role == MessageRole.USER && !it.isSupplement }
        .let { if (it < 0) 0 else it + 1 }
    val hasPendingTurnInteraction = (turnStart until messages.size).any { idx ->
        val msg = messages[idx]
        msg.role == MessageRole.ASSISTANT && (
            msg.toolCalls.any { it.isPendingInteraction() } ||
                msg.structuredBlocks.any { block ->
                    block is StructuredBlock.ToolExecution && block.toolCall.isPendingInteraction()
                }
            )
    }
    if (run.phase.isTerminal || pendingNativeInteraction ||
        run.phase == AgentRunPhase.WAITING_APPROVAL || run.phase == AgentRunPhase.WAITING_INPUT ||
        hasPendingTurnInteraction ||
        (!run.isActive && !isActivelyRunning && last?.isStreaming != true) ||
        !isLatestTurnInFeed(messages, feedItems, handoff)
    ) return null
    val streamingReply = last?.takeIf { it.role == MessageRole.ASSISTANT && it.isStreaming }
    val snapshot = if (run.isActive) run else run.copy(
        phase = when {
            !streamingReply?.content.isNullOrBlank() -> AgentRunPhase.GENERATING
            !streamingReply?.thoughtText.isNullOrBlank() -> AgentRunPhase.THINKING
            else -> AgentRunPhase.WAITING_MODEL
        }
    )
    // Rust owns the turn and the event. Refine only a coarse Running label from a
    // tool that is still running in the current reply, never from a previous turn.
    val coarseRunning = snapshot.phase == AgentRunPhase.GENERATING && !snapshot.isCanceling && (
        snapshot.label.isBlank() || snapshot.label == snapshot.phase.defaultLabel() ||
            (snapshot.agent == AgentKind.AGY && snapshot.label in setOf("CASCADE_RUN_STATUS_RUNNING", "CASCADE_RUN_STATUS_BUSY"))
        )
    val currentReply = last?.takeIf {
        it.role == MessageRole.ASSISTANT && it.conversationId == snapshot.conversationId
    }
    val turn = snapshot.turnId
    val tool = if (coarseRunning) currentReply?.let { reply ->
        reply.toolCalls.lastOrNull { candidate ->
            val current = when {
                turn == null -> reply.isStreaming
                reply.nativeTurnId == turn -> true
                // AGY reports trajectory as the run ID and step:N as the tool message ID.
                snapshot.agent == AgentKind.AGY && turn == reply.conversationId &&
                    reply.isStreaming && candidate.stepIndex != null ->
                    reply.nativeTurnId == "step:${candidate.stepIndex}"
                else -> false
            }
            current && ExecutionState.fromLegacyStatus(candidate.status) == ExecutionState.RUNNING
        }
    } else null
    val phase = tool?.let { AgentRunPhase.fromToolCategory(it.toolType.toSemanticCategory(it.name, it.command)) }
    return applySlashCommandRunStatus(
        if (phase == null || phase == snapshot.phase) snapshot else snapshot.copy(phase = phase, label = ""),
        messages,
    )
}

private fun ToolCall.isPendingInteraction(): Boolean =
    status == "PENDING_APPROVAL" || status == "AWAITING_CHOICE"
