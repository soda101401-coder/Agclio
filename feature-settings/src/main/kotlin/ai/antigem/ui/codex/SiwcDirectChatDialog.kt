package ai.antigem.ui.codex

import ai.antigem.core.resources.R
import ai.antigem.data.agent.openai.SiwcAccount
import ai.antigem.data.agent.openai.SiwcAccounts
import ai.antigem.data.agent.openai.SiwcDirectChat
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ModelFamily
import ai.antigem.ui.components.ChatInputBar
import ai.antigem.ui.components.MessageBubble
import ai.antigem.ui.components.UserMessageBubble
import ai.antigem.ui.components.ProviderBrandLogo
import ai.antigem.ui.designsystem.*
import ai.antigem.ui.models.ModelChoiceSheet
import ai.antigem.ui.models.ModelChoiceRow
import ai.antigem.ui.models.ModelChoiceMessage
import ai.antigem.ui.models.modelMatches
import ai.antigem.ui.settings.SettingsSubPage
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

/** Temporary tool-free chat using the existing composer, message and model choice components. */
@Composable
fun SiwcDirectChatDialog(account: SiwcAccount, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val chat = remember(account.id) { SiwcDirectChat(SiwcAccounts.get(context), account, scope) }
    val messages by chat.messages.collectAsState()
    val models by chat.models.collectAsState()
    val modelId by chat.modelId.collectAsState()
    val loading by chat.loading.collectAsState()
    val streaming by chat.streaming.collectAsState()
    val error by chat.error.collectAsState()
    val notice by chat.notice.collectAsState()
    val draft = rememberTextFieldState()
    val listState = rememberLazyListState()
    var modelSheet by remember { mutableStateOf(false) }
    var confirmNew by remember { mutableStateOf(false) }
    var confirmClose by remember { mutableStateOf(false) }
    LaunchedEffect(chat) { chat.refreshModels() }
    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) listState.scrollToItem(messages.lastIndex)
    }
    val selection = models.firstOrNull { it.id == modelId }
    SettingsSubPage(title = stringResource(R.string.siwc_direct_chat), scrollContent = false,
        onBack = { if (messages.isNotEmpty() || streaming) confirmClose = true else onDismiss() }) {
        DsSettingsGroup(1) {
            DsSettingsRow(title = account.email ?: stringResource(R.string.siwc_registration),
                subtitle = stringResource(R.string.siwc_plan_enabled), icon = DsRoundedIcons.Account,
                trailing = { DsButton(text = stringResource(R.string.siwc_direct_new), kind = DsButtonKind.TEXT,
                    enabled = !streaming, onClick = { if (messages.isNotEmpty()) confirmNew = true else { chat.newConversation(); draft.clearText() } }) })
        }
        if (messages.isEmpty()) DsHintBanner(text = stringResource(R.string.siwc_direct_chat_temporary))
        if (loading) DsLoadingRow(label = stringResource(R.string.shared_tools_working))
        error?.let { code ->
            DsHintBanner(text = stringResource(R.string.siwc_error, code), tone = DsStatusTone.DANGER,
                actionLabel = stringResource(R.string.agent_sheet_ui_refresh), onAction = { chat.refreshModels() })
        }
        notice?.let {
            DsHintBanner(text = stringResource(if (it == SiwcDirectChat.Notice.STOPPED)
                R.string.siwc_direct_stopped else R.string.siwc_direct_incomplete))
        }
        LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(vertical = 8.dp)) {
            items(messages, key = { it.id }) { message ->
                if (message.role == MessageRole.USER) UserMessageBubble(message = message, canEdit = false)
                else MessageBubble(message = message, modelId = message.modelId.orEmpty(), canRetry = false)
            }
        }
        ChatInputBar(
            selectedModel = selection ?: AiModel("", stringResource(R.string.siwc_direct_select_model),
                family = ModelFamily.OTHER, supportsThinking = false, supportsImages = false),
            quota = null, textFieldState = draft,
            onOpenModelSelector = { if (!streaming) modelSheet = true },
            isStreaming = streaming,
            onSendMessage = { if (chat.send(it)) draft.clearText() },
            onStopStreaming = chat::stop,
            isOnline = selection != null && !loading,
            offlineMessage = stringResource(R.string.siwc_direct_select_model),
            modelAgent = AgentKind.CODEX,
            showAttachmentButton = false, allowQueueWhileStreaming = false,
        )
    }
    if (modelSheet) ModelChoiceSheet(
        onDismiss = { modelSheet = false }, refreshing = loading, onRefresh = chat::refreshModels,
        modelCount = models.size
    ) { query, noMatches, choose ->
        val shown = models.filter { modelMatches(query, it.id, it.displayName) }
        itemsIndexed(shown, key = { _, model -> model.id }) { index, model ->
            ModelChoiceRow(title = model.displayName, description = model.id, index = index, count = shown.size,
                selected = model.id == modelId, onSelect = { choose { chat.selectModel(model.id) } },
                leading = { ProviderBrandLogo(providerId = "openai", size = 24.dp) })
        }
        if (shown.isEmpty()) item("empty") {
            ModelChoiceMessage(if (query.isNotBlank()) noMatches else stringResource(R.string.siwc_no_models))
        }
    }
    if (confirmNew) DsConfirmDialog(title = stringResource(R.string.siwc_direct_new),
        message = stringResource(R.string.siwc_direct_new_confirm),
        confirmLabel = stringResource(R.string.siwc_direct_new), dismissLabel = stringResource(R.string.accounts_ui_cancel),
        onConfirm = { confirmNew = false; chat.newConversation(); draft.clearText() },
        onDismiss = { confirmNew = false })
    if (confirmClose) DsConfirmDialog(title = stringResource(R.string.siwc_direct_close),
        message = stringResource(R.string.siwc_direct_close_confirm),
        confirmLabel = stringResource(R.string.siwc_direct_close), dismissLabel = stringResource(R.string.accounts_ui_cancel),
        onConfirm = { confirmClose = false; chat.stop(); onDismiss() },
        onDismiss = { confirmClose = false })
}
