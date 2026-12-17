package ai.antigem.ui.chat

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
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import ai.antigem.theme.*
import ai.antigem.ui.components.CodeBlockCache
import ai.antigem.ui.components.MarkdownBlock
import ai.antigem.ui.designsystem.LocalMaterialPageActive
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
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
    private val nativeAgent = nativeChatAgent(conversation?.agent ?: draftAgent, isAcp, isPaseo)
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
): AiModel {
    val model = when {
        mode.isAcp -> enabledModels.find { it.id == selectedModelId }
            ?: AiModel(selectedModelId, "选择模型", family = ai.antigem.domain.model.ModelFamily.OTHER, supportsThinking = false)
        mode.isPaseo -> {
            val provider = conversation?.paseoProvider ?: paseoSelection.provider
            val id = selectedModelId.ifBlank {
                paseoSelection.model.orEmpty().takeIf { conversation?.id?.startsWith("paseo-draft:") == true }.orEmpty()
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
            matchedModel ?: run {
                val failed = when {
                    mode.isClaude -> claudeModelsFailed
                    mode.isOpenCode -> openCodeModelsFailed
                    mode.isDsh -> dshModelsFailed
                    else -> codexModelsFailed
                }
                val name = when {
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
    controls: ai.antigem.data.agent.AgentChatControls?,
    listedConversationId: String?,
    agyHubUrl: String,
    hubOnline: Boolean,
    paseoConnected: Boolean,
    viewModel: ChatViewModel,
): List<ai.antigem.data.remote.SlashCommandItem> {
    // Only the focused agent's native command list is needed.
    val commands = when {
        mode.isAcp -> controls.liveAcpCommands(conversation?.id).map { command ->
            ai.antigem.data.remote.SlashCommandItem(
                name = command.label,
                command = "/" + command.id.trimStart('/'),
                description = command.description,
                type = "command",
                argumentHint = command.argumentHint
            )
        }
        mode.isPaseo -> viewModel.paseoBackend.slashCommands.collectAsStateWithLifecycle().value
        mode.isClaude -> viewModel.claudeBackend.slashCommands.collectAsStateWithLifecycle().value
        mode.isCodex -> viewModel.codexBackend.slashCommands.collectAsStateWithLifecycle().value
        mode.isOpenCode -> viewModel.openCodeBackend.slashCommands.collectAsStateWithLifecycle().value
        mode.isDsh -> viewModel.dshBackend.slashCommands.collectAsStateWithLifecycle().value
        mode.isAgy -> {
            val agySlashScope = agyCommandScope(agyHubUrl, conversation, listedConversationId)
            val agySlashSnapshot by ai.antigem.data.remote.SlashCommandsCache.snapshot.collectAsStateWithLifecycle()
            val agyAccountRevision by ai.antigem.data.local.LocalServerManager.agyHubPreviewStatus.collectAsStateWithLifecycle()
            LaunchedEffect(agySlashScope, hubOnline, agyAccountRevision.accountRevision, agyAccountRevision.generation) {
                if (hubOnline) {
                    ai.antigem.data.remote.SlashCommandsCache.getCommands(agyHubUrl, scope = agySlashScope)
                }
            }
            agySlashSnapshot.items.takeIf { agySlashSnapshot.scope == agySlashScope }.orEmpty()
        }
        else -> emptyList()
    }

    // the "/" menu follows the open chat's project
    LaunchedEffect(conversation?.id, conversation?.workspaceUri, conversation?.agent, conversation?.paseo, conversation?.paseoProvider, conversation?.modelId, paseoConnected) {
        when {
            mode.isPaseo -> viewModel.paseoBackend.refreshSlashCommands()
            mode.isClaude -> viewModel.claudeBackend.refreshInfoForChat()
            mode.isCodex -> viewModel.codexBackend.refreshSkills(force = false)
            mode.isOpenCode -> viewModel.openCodeBackend.refreshSlashCommands()
            mode.isDsh -> viewModel.dshBackend.refreshSlashCommands()
        }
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
        snapshotFlow { keyedInput }.conflate().collect { (currentConvKey, currentInput) ->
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
            if (latest.messages.isEmpty()) emptyList()
            else {
                val current = if (owner == selected) items
                else retainDraftSendAcrossPromotion(owner, selected, items, latest.messages)
                current.ifEmpty { firstUserFeed(selected, latest.messages) }
            }
        }
    }
}

private fun ChatMessage.belongsToFeed(conversationKey: String): Boolean =
    if (conversationKey == "empty") conversationId.isEmpty() || conversationId == "empty" || conversationId == "new"
    else conversationId == conversationKey

/** The first bubble and its divider are cheap to project before the full feed is ready. */
internal fun firstUserFeed(conversationKey: String, messages: List<ChatMessage>): List<ChatFeedItem> {
    val user = messages.firstOrNull { it.role != MessageRole.SYSTEM } ?: return emptyList()
    if (user.role != MessageRole.USER || user.isSupplement ||
        messages.count { it.role == MessageRole.USER } != 1 ||
        messages.any { !it.belongsToFeed(conversationKey) }
    ) return emptyList()
    return withExactUserRenderIdentity(ChatFeedCache.buildFeedItems(listOf(user), "", dividers = true))
}

internal fun retainDraftSendAcrossPromotion(
    owner: String,
    selected: String,
    items: List<ChatFeedItem>,
    latestMessages: List<ChatMessage>,
): List<ChatFeedItem> {
    fun isDraft(key: String) = key == "new" || key == "empty" || key.startsWith("paseo-draft:")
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
    return withExactUserRenderIdentity(items.map { if (it is ChatFeedItem.User) ChatFeedItem.User(promoted) else it })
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
internal fun isLatestTurnInFeed(messages: List<ChatMessage>, feedItems: List<ChatFeedItem>): Boolean {
    val userMessage = messages.lastOrNull { it.role == MessageRole.USER && !it.isSupplement } ?: return true
    val displayed = feedItems.lastOrNull { it is ChatFeedItem.User && !it.message.isSupplement } as? ChatFeedItem.User
    return displayed?.message?.id == userMessage.id
}

/** Owns the tail's effects and transient working-row visibility independently of the screen. */
@Composable
internal fun rememberChatTailWorkingRow(
    convKey: String,
    messages: List<ChatMessage>,
    activeRunState: ai.antigem.domain.model.AgentRunSnapshot,
    isActivelyRunning: Boolean,
    feedItems: List<ChatFeedItem>,
    pendingNativeInteraction: Boolean,
): Boolean {
    // The working row follows the actual run state; the timeline owns scrolling.
    val lastMsg = messages.lastOrNull()
    val lastToolCalls = lastMsg?.toolCalls.orEmpty()
    val isRunningOrStreaming = if (activeRunState.phase.isTerminal) {
        false
    } else {
        activeRunState.isActive || isActivelyRunning || lastMsg?.isStreaming == true
    }

    // The end of a turn is one step: the working row stays until the reply's footer (tokens, actions) exists, then
    // the footer replaces it in place without a separate scroll animation
    val lastIsAssistantWithText = lastMsg?.role == ai.antigem.domain.model.MessageRole.ASSISTANT && lastMsg.content.isNotEmpty()
    val footerShown = feedItems.lastOrNull() is ChatFeedItem.AssistantFooter
    var tailFinishing by remember(convKey) { mutableStateOf(false) }
    var wasRunning by remember(convKey) { mutableStateOf(isRunningOrStreaming) }
    LaunchedEffect(convKey, isRunningOrStreaming) {
        val finished = wasRunning && !isRunningOrStreaming
        wasRunning = isRunningOrStreaming
        if (!finished) {
            tailFinishing = false
            return@LaunchedEffect
        }
        tailFinishing = true
        delay(1_000) // safety: never hold the end longer than this
        tailFinishing = false
    }
    LaunchedEffect(tailFinishing, footerShown, lastIsAssistantWithText) {
        if (tailFinishing && (footerShown || !lastIsAssistantWithText)) {
            tailFinishing = false
        }
    }
    val holdingTail = tailFinishing && lastIsAssistantWithText && !footerShown

    // The Claude Code-style working row: under the reply for as long as the agent works, but not while it waits for
    // the user (an approval or a question)
    val waitingForUser = activeRunState.phase in setOf(
        ai.antigem.domain.model.AgentRunPhase.WAITING_APPROVAL,
        ai.antigem.domain.model.AgentRunPhase.WAITING_INPUT
    ) || pendingNativeInteraction ||
        lastToolCalls.any { it.status == "PENDING_APPROVAL" || it.status == "AWAITING_CHOICE" }
    // Insert the new bubble and its working row in the same feed update, so the
    // shared tail anchor does not scroll to this row under the previous turn first.
    val showActive = isRunningOrStreaming && isLatestTurnInFeed(messages, feedItems)
    val showFinishing = holdingTail && !footerShown &&
        (!activeRunState.phase.isTerminal || activeRunState.phase == ai.antigem.domain.model.AgentRunPhase.COMPLETED)
    return (showActive || showFinishing) && !waitingForUser
}
