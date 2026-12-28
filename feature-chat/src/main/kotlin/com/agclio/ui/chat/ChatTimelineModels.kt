@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package com.agclio.ui.chat



import androidx.compose.animation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import com.agclio.domain.model.ChatMessage
import com.agclio.theme.*
import com.agclio.domain.model.Conversation
import com.agclio.domain.model.ArtifactSnapshot
import com.agclio.data.checkpoint.CheckpointSummary
import com.agclio.data.remote.SlashCommandItem

@Stable
internal data class ChatTimelineUiState(
    val currentConv: Conversation?,
    val isExistingConversation: Boolean,
    val messages: List<ChatMessage>,
    val hasLocalAcpHistoryMessages: Boolean,
    val feedItems: List<ChatFeedItem>,
    val artifacts: List<ArtifactSnapshot>,
    val attachments: List<com.agclio.domain.model.ChatAttachment>,
    val messageCheckpoints: Map<String, CheckpointSummary>,
    val expandedToolRuns: Set<String>,
    val activeConversationKey: String,
    val agyHubUrl: String,
    val isAgyChat: Boolean,
    val isClaudeChat: Boolean,
    val isOpenCodeChat: Boolean,
    val isCodexChat: Boolean,
    val isDshChat: Boolean = false,
    val isReadOnlyChat: Boolean,
    val isActivelyRunning: Boolean,
    val systemConnectionState: com.agclio.data.remote.SystemConnectionState,
    val conversationError: String?,
    val connectingAcp: Boolean,
    val engineStatus: com.agclio.ui.agents.AgentStatusEntry?,
    val effectiveSlashCommands: List<SlashCommandItem>,
    val slashTrigger: SlashTrigger?,
    val mentionTrigger: MentionTrigger?,
    val isAtBottom: Boolean,
    val shouldAutoScroll: Boolean,
    val isUserDragging: Boolean,
    val showScrollButton: Boolean,
    val backgroundTaskCount: Int? = null,
    val backgroundTaskSummary: String? = null,
    val workingSnapshot: com.agclio.domain.model.AgentRunSnapshot? = null,
    val dockedQuestionId: String? = null,
    val showToolResults: Boolean = true,
    val speakingMessageId: String? = null
)

@Stable
internal data class ChatTimelineCallbacks(
    val handleClaudeCommand: (com.agclio.data.agent.claude.ClaudeAppCommand) -> Unit,
    val handleCodexCommand: (com.agclio.data.agent.codex.CodexSessionFacade.AppCommand) -> Unit,
    val onOpenLocalServerOutput: () -> Unit,
    val onShowRawPayload: ((String) -> Unit)?,
    val onOpenReplyTelemetry: (ChatMessage) -> Unit,
    val onPendingMessageAction: (PendingMessageAction?) -> Unit,
    val onRestoreCheckpoint: (Pair<ChatMessage, CheckpointSummary>?) -> Unit,
    val onOpenArtifactsDrawer: () -> Unit,
    val onSetExpandedToolRuns: (Set<String>) -> Unit,
    val onUserSentMessage: () -> Unit,
    val onResumeFollowTail: () -> Unit,
    val onPauseFollowTail: () -> Unit,
    val onQuote: (String) -> Unit,
    val onSwipeQuote: (String) -> Unit,
    val onOpenCodexNativeChild: (String) -> Unit = {},
    val onOpenBackgroundTasks: (() -> Unit)? = null,
    val onToggleSpeak: (ChatMessage, String) -> Unit = { _, _ -> }
)
