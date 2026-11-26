@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.chat

import ai.antigem.data.agent.paseo.PaseoConnectionMode
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import ai.antigem.ui.components.ChatToast
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.components.AppToastHelper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.util.Log
import android.view.WindowManager
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.compose.animation.*
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.activity.compose.BackHandler
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material3.*
import androidx.compose.runtime.*
import ai.antigem.data.preferences.AuthPreferences
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.zIndex
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.runtime.collectAsState
import ai.antigem.data.daemon.FileNode
import ai.antigem.data.daemon.IdeApiClient
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ToolType
import ai.antigem.theme.*
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import ai.antigem.ui.components.ActiveContextSummaryCard
import ai.antigem.ui.components.AttachmentSelectorBottomSheet
import ai.antigem.ui.components.ChatInputBar
import ai.antigem.ui.components.ChatTelemetryDialog
import ai.antigem.ui.components.LiveSummarizingCard
import ai.antigem.ui.components.MessageBubble
import ai.antigem.ui.components.RawPayloadDialog
import ai.antigem.ui.components.TerminalInspectorDialog
import ai.antigem.ui.components.LocalTerminalDialog
import ai.antigem.ui.components.LocalTerminalContent
import ai.antigem.ui.settings.LocalToolsInstallDialog
import ai.antigem.data.local.LocalEnvironmentManager
import ai.antigem.ui.drawer.ChatHistoryDrawer
import ai.antigem.ui.models.ModelSelectorBottomSheet
import ai.antigem.ui.models.ThinkingSelectorBottomSheet
import ai.antigem.ui.settings.SettingsDialog
import ai.antigem.ui.components.MarkdownBlock
import ai.antigem.ui.components.MarkdownBlockView
import ai.antigem.ui.components.parseMarkdownBlocks
import ai.antigem.ui.components.UserMessageBubble
import ai.antigem.ui.components.ThinkingAccordion
import ai.antigem.ui.components.ConnectionStatusBadge
import ai.antigem.ui.components.FileLinkHandler
import ai.antigem.ui.components.LocalFileLinkHandler
import ai.antigem.ui.components.FileDetailsDialog
import ai.antigem.ui.components.MarkdownDocViewerModal
import ai.antigem.ui.components.SharedChatViewerModal
import ai.antigem.ui.components.SharedChatLoadingDialog
import ai.antigem.ui.components.ProjectPickerDialog
import ai.antigem.ui.components.ToolCallExpansionCache
import ai.antigem.ui.components.CodeBlockExpansionCache
import android.app.Activity
import ai.antigem.ui.drawer.ArtifactsDrawerContent
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.foundation.interaction.MutableInteractionSource
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import ai.antigem.ui.files.FileLinkOpener
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.ArtifactSnapshot
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.ui.cloud.cloudProjectsSection


/**
 * Antigravity OAuth login URL & verification/error dialogs.
 * Subscribes directly to [ai.antigem.data.agent.agy.AgyChatBackend] so [ChatScreen] does not
 * capture login dialog state in its drawer content lambda.
 */
@Composable
internal fun PendingAgyLoginDialogsHost(
    agyBackend: ai.antigem.data.agent.agy.AgyChatBackend,
    onForwardLoginCallback: (String, (Result<String>) -> Unit) -> Unit
) {
    val context = LocalContext.current
    val pendingLoginUrl by agyBackend.pendingLoginUrl.collectAsState()
    val agyLoginIssue by agyBackend.agyLoginIssue.collectAsState()
        if (pendingLoginUrl != null) {
            val targetUrl = pendingLoginUrl!!
            val remoteSignIn = AuthPreferences.currentRemoteMode
            var pastedCallback by remember(targetUrl) { mutableStateOf("") }
            var callbackStatus by remember(targetUrl) { mutableStateOf<String?>(null) }
            var callbackBusy by remember(targetUrl) { mutableStateOf(false) }
            AlertDialog(
                onDismissRequest = { agyBackend.clearPendingLoginUrl() },
                title = {
                    Text(
                        text = stringResource(R.string.chat_screen_sign_in_with_browser),
                        fontWeight = FontWeight.Bold,
                        fontSize = 17.sp
                    )
                },
                text = {
                    Column {
                        Text(
                            text = stringResource(R.string.chat_screen_antigravity_requires_google_authentication_to_access_g),
                            fontSize = 13.5.sp,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        if (!remoteSignIn) {
                            Text(
                                text = stringResource(R.string.chat_screen_do_you_want_to_open_your_browser),
                                fontSize = 13.5.sp,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        } else {
                            Text(
                                text = stringResource(R.string.main_ui_1_open_the_browser_and_sign_in),
                                fontSize = 13.sp,
                                lineHeight = 18.sp,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Spacer(modifier = Modifier.height(10.dp))
                            OutlinedTextField(
                                value = pastedCallback,
                                onValueChange = { pastedCallback = it; callbackStatus = null },
                                label = { Text(stringResource(R.string.chat_screen_address_starting_with_http_localhost)) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            callbackStatus?.let {
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = it,
                                    fontSize = 12.sp,
                                    color = if (it.startsWith("✓")) ai.antigem.theme.AppColors.success else Color.Red
                                )
                            }
                        }
                    }
                },
                confirmButton = {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (remoteSignIn) {
                            Button(
                                onClick = {
                                    callbackBusy = true
                                    callbackStatus = context.getString(R.string.main_ui_sending_to_the_server)
                                    onForwardLoginCallback(pastedCallback) { result ->
                                        callbackBusy = false
                                        result.fold(
                                            {
                                                callbackStatus = context.getString(R.string.main_ui_sent_finishing_sign_in)
                                                agyBackend.clearPendingLoginUrl()
                                            },
                                            { callbackStatus = "✗ ${it.message}" }
                                        )
                                    }
                                },
                                enabled = pastedCallback.isNotBlank() && !callbackBusy,
                                colors = ButtonDefaults.buttonColors(containerColor = AppColors.primary)
                            ) {
                                Text(stringResource(R.string.chat_screen_finish), fontWeight = FontWeight.SemiBold)
                            }
                        }
                        Button(
                            onClick = {
                                try {
                                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl)).apply {
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    }
                                    context.startActivity(intent)
                                } catch (e: Exception) {
                                    android.util.Log.e("ChatScreen", "Failed to open browser: ${e.message}")
                                }
                                // a remote sign-in stays open for the paste step
                                if (!remoteSignIn) agyBackend.clearPendingLoginUrl()
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = AppColors.primary)
                        ) {
                            Text(stringResource(R.string.chat_screen_open_browser), fontWeight = FontWeight.SemiBold)
                        }
                    }
                },
                dismissButton = {
                    TextButton(onClick = { agyBackend.clearPendingLoginUrl() }) {
                        Text(stringResource(R.string.accounts_ui_cancel))
                    }
                }
            )
        }
        agyLoginIssue?.let { issue ->
            val verifyUrl = issue.verificationUrl
            AlertDialog(
                onDismissRequest = { agyBackend.clearAgyLoginIssue() },
                title = {
                    Text(
                        text = if (verifyUrl != null) stringResource(R.string.chat_screen_account_verification_required) else "无法登录 Antigravity",
                        fontWeight = FontWeight.Bold,
                        fontSize = 17.sp
                    )
                },
                text = {
                    Text(
                        text = issue.message,
                        fontSize = 13.5.sp,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                },
                confirmButton = {
                    if (verifyUrl != null) {
                        Button(
                            onClick = {
                                try {
                                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(verifyUrl)).apply {
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    }
                                    context.startActivity(intent)
                                } catch (e: Exception) {
                                    android.util.Log.e("ChatScreen", "Failed to open browser: ${e.message}")
                                }
                                agyBackend.clearAgyLoginIssue()
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = AppColors.primary)
                        ) {
                            Text(stringResource(R.string.chat_screen_verify_account), fontWeight = FontWeight.SemiBold)
                        }
                    } else {
                        Button(
                            onClick = { agyBackend.clearAgyLoginIssue() },
                            colors = ButtonDefaults.buttonColors(containerColor = AppColors.primary)
                        ) {
                            Text("确定", fontWeight = FontWeight.SemiBold)
                        }
                    }
                },
                dismissButton = if (verifyUrl != null) {
                    {
                        TextButton(onClick = { agyBackend.clearAgyLoginIssue() }) {
                            Text(stringResource(R.string.accounts_ui_cancel))
                        }
                    }
                } else null
            )
        }
}

/**
 * Hosts chat utility, confirmation, picker, preview, and overlay dialogs outside [ChatScreen].
 * Subscribes directly to dialog-only flows ([ChatViewModel.terminatedToolDialogState],
 * [ChatViewModel.sharedConversationPreview], [ChatViewModel.isSharedConversationLoading],
 * [ChatViewModel.incomingMarkdownPreview]) so [ChatScreen] does not retain them.
 */
@Composable
internal fun BoxScope.ChatUtilityDialogsHost(
    viewModel: ChatViewModel,
    currentConv: Conversation?,
    conversations: List<Conversation>,
    messages: List<ChatMessage>,
    artifacts: List<ArtifactSnapshot>,
    isAgyChat: Boolean,
    isPaseoChat: Boolean,
    hasChosenAgents: Boolean,
    cloudEnabled: Boolean,
    cloudProjects: List<ai.antigem.data.agent.agy.AgyCloud.CloudProject>,
    usedProjects: List<ProjectItem>,
    currentToast: ChatToast?,
    onDismissToast: () -> Unit,
    showStopConfirmDialog: Boolean,
    onDismissStopConfirm: () -> Unit,
    showTerminalInspector: Boolean,
    onDismissTerminalInspector: () -> Unit,
    showLocalTerminalDialog: Boolean,
    onDismissLocalTerminal: () -> Unit,
    showLocalServerOutputDialog: Boolean,
    onDismissLocalServerOutput: () -> Unit,
    showLocalToolsInstallDialog: Boolean,
    onDismissLocalToolsInstall: () -> Unit,
    showRawPayloadDialog: String?,
    onDismissRawPayload: () -> Unit,
    showAttachmentSelector: Boolean,
    onDismissAttachmentSelector: () -> Unit,
    showAttachFromFiles: Boolean,
    onOpenAttachFromFiles: () -> Unit,
    onDismissAttachFromFiles: () -> Unit,
    showChatTelemetryDialog: Boolean,
    onDismissChatTelemetry: () -> Unit,
    showProjectPickerDialog: Boolean,
    onDismissProjectPicker: () -> Unit,
    showGitCloneDialog: Boolean,
    onOpenGitClone: () -> Unit,
    onDismissGitClone: () -> Unit,
    showWorkspaceFolderBrowserDialog: Boolean,
    onOpenWorkspaceFolderBrowser: () -> Unit,
    onDismissWorkspaceFolderBrowser: () -> Unit,
    showArtifactsDrawer: Boolean,
    onDismissArtifactsDrawer: () -> Unit,
    activeFileDetailsPath: String?,
    onDismissFileDetails: () -> Unit,
    activeMarkdownDoc: Pair<String, String>?,
    onOpenMarkdownDoc: (Pair<String, String>) -> Unit,
    onDismissMarkdownDoc: () -> Unit,
    onOpenCloudProjects: () -> Unit,
    onOpenCloudCreate: () -> Unit,
    fileLinkOpener: FileLinkOpener,
    onTakePhotoClick: () -> Unit,
    photoPickerLauncher: androidx.activity.compose.ManagedActivityResultLauncher<String, List<android.net.Uri>>,
    filePickerLauncher: androidx.activity.compose.ManagedActivityResultLauncher<String, List<android.net.Uri>>,
    snackbarHostState: SnackbarHostState,
    isInFloatingWindow: Boolean,
    agentStepPending: Boolean,
    launcherStepPending: Boolean,
    setupSteps: Int,
    onNavigateToIde: () -> Unit,
    onNavigateToTerminal: () -> Unit,
    onNavigateToFiles: (() -> Unit)?,
    onOpenSkills: (() -> Unit)? = null,
    onOpenMcp: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val terminatedToolDialogState by viewModel.terminatedToolDialog.collectAsState()
    val sharedConversationPreview by viewModel.sharedConversationPreview.collectAsState()
    val isSharedConversationLoading by viewModel.isSharedConversationLoading.collectAsState()
    val incomingMarkdownPreview by viewModel.incomingMarkdownPreview.collectAsState()
    if (showStopConfirmDialog) {
        AlertDialog(
            onDismissRequest = { onDismissStopConfirm() },
            shape = RoundedCornerShape(16.dp),
            containerColor = MaterialTheme.colorScheme.surface,
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Default.Cancel,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.chat_screen_stop_generation),
                        fontWeight = FontWeight.Bold,
                        fontSize = 17.5.sp
                    )
                }
            },
            text = {
                Text(
                    text = stringResource(R.string.chat_screen_do_you_want_to_stop_the_model),
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f)
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        onDismissStopConfirm()
                        viewModel.stopStreaming()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text(
                        text = stringResource(R.string.chat_screen_stop_output),
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onError
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { onDismissStopConfirm() }) {
                    Text(text = stringResource(R.string.accounts_ui_cancel), color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                }
            }
        )
    }

    // Command Terminated Action Dialog (When user clicks Stop during command execution)
    terminatedToolDialogState?.let { (toolCall, msgId) ->
        var userFeedback by remember(toolCall.id) { mutableStateOf("") }

        AlertDialog(
            onDismissRequest = { viewModel.dismissTerminatedToolDialog() },
            shape = RoundedCornerShape(16.dp),
            containerColor = MaterialTheme.colorScheme.surface,
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Default.Cancel,
                        contentDescription = null,
                        tint = ai.antigem.theme.AppColors.danger,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.chat_screen_command_terminated),
                        fontWeight = FontWeight.Bold,
                        fontSize = 17.sp
                    )
                }
            },
            text = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = stringResource(R.string.chat_screen_you_stopped_the_running_command),
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = ai.antigem.theme.AppColors.terminalBg,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "$ ${toolCall.command}",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = AppColors.primary,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = stringResource(R.string.chat_screen_explain_why_or_give_new_instructions_to),
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    OutlinedTextField(
                        value = userFeedback,
                        onValueChange = { userFeedback = it },
                        placeholder = { Text(stringResource(R.string.chat_screen_e_g_it_was_taking_too_long), fontSize = 12.5.sp) },
                        textStyle = androidx.compose.ui.text.TextStyle(fontSize = 13.sp),
                        modifier = Modifier.fillMaxWidth(),
                        maxLines = 3,
                        shape = RoundedCornerShape(8.dp)
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.proceedAfterTermination(toolCall, msgId, userFeedback)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = AppColors.primary),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text(text = stringResource(R.string.chat_screen_send_to_ai_proceed), fontWeight = FontWeight.Bold, fontSize = 12.5.sp)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { viewModel.dismissTerminatedToolDialog() }
                ) {
                    Text(text = stringResource(R.string.chat_screen_stop_turn_here), color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f), fontSize = 12.5.sp)
                }
            }
        )
    }




    // Termux Terminal Inspector Dialog
    if (showTerminalInspector) {
        TerminalInspectorDialog(
            authPreferences = viewModel.authPreferences,
            onDismiss = { onDismissTerminalInspector() }
        )
    }



    // Fully Working Local Terminal (Termux Shell with close button above)
    if (showLocalTerminalDialog) {
        if (isInFloatingWindow) {
            Surface(
                modifier = Modifier
                    .fillMaxSize()
                    .zIndex(100f),
                color = MaterialTheme.colorScheme.background
            ) {
                LocalTerminalContent(
                    onClose = { onDismissLocalTerminal() }
                )
            }
        } else {
            LocalTerminalDialog(
                onDismiss = { onDismissLocalTerminal() }
            )
        }
    }

    // Local Server Output & Logs Dialog
    if (showLocalServerOutputDialog) {
        ai.antigem.ui.components.LocalServerOutputDialog(
            onDismiss = { onDismissLocalServerOutput() }
        )
    }

    // Local Tools Setup & Progress Dialog
    if (showLocalToolsInstallDialog) {
        LocalToolsInstallDialog(
            authPreferences = viewModel.authPreferences,
            onOpenTerminal = onNavigateToTerminal,
            onDismiss = { onDismissLocalToolsInstall() }
        )
    }

    // Raw Request Payload Inspector Dialog (Developer Mode)
    if (showRawPayloadDialog != null) {
        RawPayloadDialog(
            payloadJson = showRawPayloadDialog!!,
            onDismiss = { onDismissRawPayload() }
        )
    }

    // Terminal Launcher First-Launch Onboarding Dialog: tells users the separate terminal icon exists,
    // with "hidden" preselected (the icon is off by default; most users only need the in-app terminal)
    if (launcherStepPending && hasChosenAgents && !agentStepPending) {
        ai.antigem.ui.onboarding.TerminalLauncherOnboardingDialog(
            step = if (setupSteps == 2) 2 else 1,
            total = if (setupSteps == 2) 2 else 1,
            initialEnabled = remember(context) { ai.antigem.data.preferences.TerminalLauncherManager.isLauncherEnabled(context) },
            initialStyle = remember(context) { ai.antigem.data.preferences.TerminalLauncherManager.getLauncherStyle(context) },
            onConfirm = { enabled, style ->
                scope.launch {
                    viewModel.authPreferences.setTerminalLauncherEnabled(enabled)
                    viewModel.authPreferences.setTerminalLauncherStyle(style)
                    viewModel.authPreferences.setHasSeenTerminalLauncherOnboarding(true)
                    ai.antigem.data.preferences.TerminalLauncherManager.applyLauncherSetting(
                        context = context,
                        enabled = enabled,
                        style = style
                    )
                }
            },
            onDismiss = {
                scope.launch {
                    viewModel.authPreferences.setHasSeenTerminalLauncherOnboarding(true)
                }
            }
        )
    }

    // Attachment Selector Anchored Floating Popover
    if (showAttachmentSelector) {
        AttachmentSelectorBottomSheet(
            onPickImage = { photoPickerLauncher.launch("image/*") },
            onTakePhoto = onTakePhotoClick,
            onPickFile = { filePickerLauncher.launch("*/*") },
            onPickFromFiles = { onOpenAttachFromFiles() },
            onDismiss = { onDismissAttachmentSelector() },
            onOpenWorkspace = { onOpenAttachFromFiles() },
            onOpenSkills = onOpenSkills,
            onOpenMcp = onOpenMcp
        )
    }

    // Files on the agent's machine, attached by path (nothing is copied)
    if (showAttachFromFiles) {
        ai.antigem.ui.files.FileExplorerDialog(
            stateKey = "chat_attach",
            title = stringResource(R.string.main_ui_attach_files),
            onPickFiles = { picked ->
                onDismissAttachFromFiles()
                viewModel.addExplorerFiles(picked)
            },
            pickFilesLabel = "Attach",
            showClipboard = false,
            onDismiss = { onDismissAttachFromFiles() }
        )
    }

    // Chat Telemetry & Tokens Dialog
    if (showChatTelemetryDialog) {
        val activeContextState by viewModel.activeContextState.collectAsState()
        val activeSessionUsage by viewModel.activeSessionUsage.collectAsState()
        val latestTurnUsage = remember(messages) {
            messages.lastOrNull { it.role == MessageRole.ASSISTANT && it.turnUsage != null }?.turnUsage
        }
        ChatTelemetryDialog(
            conversation = currentConv,
            messages = messages,
            onDismiss = { onDismissChatTelemetry() },
            contextState = activeContextState,
            sessionUsage = activeSessionUsage,
            activeTurnUsage = latestTurnUsage
        )
    }

    // Markdown Document Fullscreen Viewer Modal (.md files)
    activeMarkdownDoc?.let { (docPath, docContent) ->
        MarkdownDocViewerModal(
            filePath = docPath,
            content = docContent,
            onDismiss = { onDismissMarkdownDoc() },
            onOpenInIde = { path ->
                onDismissMarkdownDoc()
                scope.launch {
                    val content = try { File(path).readText() } catch (e: Exception) { docContent }
                    IdeDaemonManager.openOrSelectTab(path, File(path).name, content)
                    onNavigateToIde()
                }
            }
        )
    }

    // External / Shared Incoming Markdown Document Viewer
    incomingMarkdownPreview?.let { (docPath, docContent) ->
        MarkdownDocViewerModal(
            filePath = docPath,
            content = docContent,
            onDismiss = { viewModel.dismissIncomingMarkdownPreview() },
            onOpenInIde = { path ->
                viewModel.dismissIncomingMarkdownPreview()
                scope.launch {
                    val content = try { File(path).readText() } catch (e: Exception) { docContent }
                    IdeDaemonManager.openOrSelectTab(path, File(path).name, content)
                    onNavigateToIde()
                }
            }
        )
    }

    // Shared Conversation Viewer Modal (.antigem / .jsonl shared chats)
    sharedConversationPreview?.let { previewData ->
        SharedChatViewerModal(
            data = previewData,
            onDismiss = { viewModel.dismissSharedConversation() }
        )
    }

    if (isSharedConversationLoading) {
        SharedChatLoadingDialog(
            onCancel = { viewModel.cancelSharedConversationLoading() }
        )
    }

    // "Open with" sheet, archive contents and progress for tapped file paths
    ai.antigem.ui.files.FileLinkOpenerHost(fileLinkOpener)

    // File Details & Quick Action Dialog (Long press / metadata)
    activeFileDetailsPath?.let { path ->
        FileDetailsDialog(
            filePath = path,
            onDismiss = { onDismissFileDetails() },
            onOpenInIde = { filePath ->
                onDismissFileDetails()
                fileLinkOpener.open(filePath)
            },
            onOpenWith = { filePath ->
                onDismissFileDetails()
                fileLinkOpener.openWith(filePath)
            },
            onOpenMarkdownViewer = { filePath ->
                onDismissFileDetails()
                scope.launch {
                    val content = try { File(filePath).readText() } catch (e: Exception) { IdeApiClient.readFile(filePath) ?: "" }
                    onOpenMarkdownDoc(filePath to content)
                }
            }
        )
    }

    if (showProjectPickerDialog) {
        ChatWorkspacePicker(
            viewModel, currentConv, conversations, isAgyChat, isPaseoChat, cloudEnabled, cloudProjects, usedProjects,
            onDismissProjectPicker, onOpenWorkspaceFolderBrowser, onOpenGitClone, onOpenCloudCreate, onOpenCloudProjects
        )
    }

    if (showGitCloneDialog) {
        ai.antigem.ui.components.GitCloneDialog(
            onCloned = { clonedProj ->
                onDismissGitClone()
                viewModel.selectChatWorkspace(clonedProj)
            },
            onDismiss = { onDismissGitClone() }
        )
    }

    if (showWorkspaceFolderBrowserDialog) {
        ai.antigem.ui.files.FileExplorerDialog(
            stateKey = "chat_workspace",
            title = stringResource(R.string.main_ui_choose_the_chat_s_project_folder),
            confirmLabel = stringResource(R.string.main_ui_use_this_folder),
            onConfirmFolder = { folder ->
                val selectedProj = ProjectItem(File(folder).name.ifBlank { folder }, folder)
                if (viewModel.selectChatWorkspace(selectedProj)) onDismissWorkspaceFolderBrowser()
            },
            onOpenedInIde = {
                onDismissWorkspaceFolderBrowser()
                onNavigateToIde()
            },
            onProjectCreated = { created ->
                onDismissWorkspaceFolderBrowser()
                IdeDaemonManager.setActiveProject(created)
                viewModel.onProjectChanged(created.path)
            },
            onDismiss = { onDismissWorkspaceFolderBrowser() }
        )
    }

    // Right-side Artifacts Drawer Modal Overlay (Opened via topbar/message button, 0 gesture conflicts, standard LTR)
    AnimatedVisibility(
        visible = showArtifactsDrawer,
        enter = fadeIn(animationSpec = tween(220)),
        exit = fadeOut(animationSpec = tween(200)),
        modifier = Modifier
            .fillMaxSize()
            .zIndex(90000f)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.55f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) { onDismissArtifactsDrawer() }
        ) {
            AnimatedVisibility(
                visible = showArtifactsDrawer,
                enter = slideInHorizontally(
                    initialOffsetX = { it },
                    animationSpec = tween(260, easing = FastOutSlowInEasing)
                ),
                exit = slideOutHorizontally(
                    targetOffsetX = { it },
                    animationSpec = tween(220, easing = FastOutSlowInEasing)
                ),
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .fillMaxHeight()
                    .fillMaxWidth(0.85f)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { /* Absorb clicks */ }
            ) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.surface,
                    shadowElevation = 16.dp
                ) {
                    ArtifactsDrawerContent(
                        artifacts = artifacts,
                        onClose = { onDismissArtifactsDrawer() }
                    )
                }
            }
        }
    }

    // Bottom-Level Floating Toast Banner (Renders above all drawers, sidebar, dialogs, and scaffolds)
    AnimatedVisibility(
        visible = currentToast != null,
        enter = slideInVertically(initialOffsetY = { it }) + fadeIn(),
        exit = slideOutVertically(targetOffsetY = { it }) + fadeOut(),
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .zIndex(99999f)
    ) {
        currentToast?.let { toast ->
            ChatToastBanner(
                toast = toast,
                onDismiss = { onDismissToast() },
                modifier = Modifier
                    .navigationBarsPadding()
                    .imePadding()
                    .padding(horizontal = 16.dp, vertical = 12.dp)
            )
        }
    }

    // Bottom-Level SnackbarHost (Renders above all drawers, sidebar, dialogs, and scaffolds with Open button)
    SnackbarHost(
        hostState = snackbarHostState,
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .navigationBarsPadding()
            .imePadding()
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .zIndex(99999f)
    ) { data ->
        Snackbar(
            snackbarData = data,
            shape = RoundedCornerShape(12.dp),
            containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            contentColor = MaterialTheme.colorScheme.onSurface,
            actionColor = AppColors.primary,
            actionContentColor = AppColors.primary,
            dismissActionContentColor = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }


}


/** One workspace selection path shared by the inline composer and other entry points. */
@Composable
internal fun ChatWorkspacePicker(
    viewModel: ChatViewModel,
    currentConv: Conversation?,
    conversations: List<Conversation>,
    isAgyChat: Boolean,
    isPaseoChat: Boolean,
    cloudEnabled: Boolean,
    cloudProjects: List<ai.antigem.data.agent.agy.AgyCloud.CloudProject>,
    usedProjects: List<ProjectItem>,
    onDismissProjectPicker: () -> Unit,
    onOpenWorkspaceFolderBrowser: () -> Unit,
    onOpenGitClone: () -> Unit,
    onOpenCloudCreate: () -> Unit,
    onOpenCloudProjects: () -> Unit,
    inline: Boolean = false
) {
    val scope = rememberCoroutineScope()
    val currentConvPath = currentConv?.workspaceUri?.removePrefix("file://")?.trimEnd('/') ?: ""
    val activeProj = if (currentConvPath.isNotBlank()) {
        usedProjects.find { it.path == currentConvPath } ?: ProjectItem(File(currentConvPath).name, currentConvPath)
    } else null

    val cloudSelectedId by ai.antigem.data.agent.agy.AgyCloud.selectedProjectId.collectAsState()
    val cloudError by ai.antigem.data.agent.agy.AgyCloud.error.collectAsState()
    val chatCloudId = if (!isPaseoChat && isAgyChat) currentConv?.cloudProjectId ?: cloudSelectedId else null
    val cloudAvailable = !isPaseoChat && isAgyChat && cloudEnabled
    val cloudPickerSection: (androidx.compose.foundation.lazy.LazyListScope.() -> Unit)? = if (!cloudAvailable) null else fun androidx.compose.foundation.lazy.LazyListScope.() {
        cloudProjectsSection(
            projects = cloudProjects,
            selectedId = chatCloudId,
            error = cloudError,
            onSelect = { id ->
                viewModel.agyBackend.setNewChatCloudProject(id)
                onDismissProjectPicker()
            }
        )
    }
    val acpSessions by viewModel.acpBackend.sessions.collectAsState()
    val isAcp = currentConv?.acpProvider != null
    val acpSession = currentConv?.id?.let { acpSessions[it] }
    val editable = !isAcp || (acpSession != null && viewModel.acpBackend.canUpdateWorkspace(currentConv!!.id))
    val onSelect: (ProjectItem?) -> Boolean = viewModel::selectChatWorkspace
    val createCloud = onOpenCloudCreate.takeIf { cloudAvailable }
    val manageCloud = onOpenCloudProjects.takeIf { cloudAvailable }
    val refresh: () -> Unit = { scope.launch { IdeDaemonManager.loadProjects(conversations) }; Unit }
    if (inline) {
        ai.antigem.ui.components.ProjectPickerContent(
            projects = usedProjects, activeProject = if (chatCloudId != null) null else activeProj,
            onSelectProject = onSelect, onBrowseFolder = onOpenWorkspaceFolderBrowser,
            onCloneRepo = onOpenGitClone, onCreateCloud = createCloud, onManageWorkspaces = manageCloud,
            onRefresh = refresh, cloudSection = cloudPickerSection, cloudSelected = chatCloudId != null,
            editable = editable, allowNoWorkspace = !isAcp,
            onDismiss = onDismissProjectPicker, inline = true
        )
    } else {
        ProjectPickerDialog(
            projects = usedProjects, activeProject = if (chatCloudId != null) null else activeProj,
            onSelectProject = onSelect, onBrowseFolder = onOpenWorkspaceFolderBrowser,
            onCloneRepo = onOpenGitClone, onCreateCloud = createCloud, onManageWorkspaces = manageCloud,
            onRefresh = refresh, cloudSection = cloudPickerSection, cloudSelected = chatCloudId != null,
            editable = editable, allowNoWorkspace = !isAcp,
            onDismiss = onDismissProjectPicker
        )
    }

}
