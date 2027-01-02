@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package com.agclio.ui.chat

import androidx.compose.ui.draw.clip
import androidx.compose.foundation.background
import com.agclio.ui.components.openExternalUrl

import com.agclio.theme.DsPopupTriggerState
import com.agclio.core.resources.R
import androidx.compose.ui.res.stringResource
import com.agclio.ui.components.openAgentSignInBrowser
import android.net.Uri
import android.util.Log
import androidx.compose.animation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import com.agclio.data.preferences.AuthPreferences
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.agclio.data.daemon.IdeDaemonManager
import com.agclio.domain.model.ChatMessage
import com.agclio.theme.*
import com.agclio.ui.components.AttachmentSelectorBottomSheet
import com.agclio.ui.components.RawPayloadDialog
import com.agclio.ui.components.FileDetailsDialog
import com.agclio.ui.components.MarkdownDocViewerModal
import com.agclio.ui.components.SharedChatViewerModal
import com.agclio.ui.components.SharedChatLoadingDialog
import com.agclio.ui.drawer.ArtifactsDrawerContent
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.agclio.ui.files.FileLinkOpener
import com.agclio.domain.model.Conversation
import com.agclio.domain.model.ArtifactSnapshot
import com.agclio.data.daemon.ProjectItem
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsTextField

/**
 * Antigravity OAuth login URL & verification/error dialogs.
 * Subscribes to [ChatViewModel.agyLoginDialogState] so [ChatScreen] does not
 * capture login dialog state in its drawer content lambda.
 */
@Composable
internal fun PendingAgyLoginDialogsHost(
    viewModel: ChatViewModel,
    onForwardLoginCallback: (String, (Result<String>) -> Unit) -> Unit
) {
    val context = LocalContext.current
    val loginState by viewModel.agyLoginDialogState.collectAsStateWithLifecycle()
    val pendingLoginUrl = loginState.pendingLoginUrl
    val agyLoginIssue = loginState.loginIssue
        if (pendingLoginUrl != null) {
            val targetUrl = pendingLoginUrl
            val remoteSignIn = AuthPreferences.currentRemoteMode
            var pastedCallback by remember(targetUrl) { mutableStateOf("") }
            var callbackStatus by remember(targetUrl) { mutableStateOf<String?>(null) }
            var callbackTone by remember(targetUrl) { mutableStateOf(DsStatusTone.NEUTRAL) }
            var callbackBusy by remember(targetUrl) { mutableStateOf(false) }
            val openLoginBrowser: () -> Unit = {
                if (!viewModel.agyBackend.isPendingLoginUrlCurrent(targetUrl)) {
                    viewModel.clearPendingAgyLoginUrl()
                } else if (openAgentSignInBrowser(context, targetUrl) && !remoteSignIn) {
                    viewModel.clearPendingAgyLoginUrl()
                }
            }
            if (!remoteSignIn) {
                DsConfirmDialog(
                    title = stringResource(R.string.chat_screen_sign_in_with_browser),
                    confirmLabel = stringResource(R.string.chat_screen_open_browser),
                    dismissLabel = stringResource(R.string.accounts_ui_cancel),
                    onConfirm = openLoginBrowser,
                    onDismiss = { viewModel.clearPendingAgyLoginUrl() },
                    message = stringResource(R.string.chat_screen_antigravity_requires_google_authentication_to_access_g)
                ) {
                    Text(
                        text = stringResource(R.string.chat_screen_do_you_want_to_open_your_browser),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            } else {
                DsConfirmDialog(
                    title = stringResource(R.string.chat_screen_sign_in_with_browser),
                    confirmLabel = stringResource(R.string.chat_screen_finish),
                    dismissLabel = stringResource(R.string.accounts_ui_cancel),
                    onConfirm = {
                        callbackBusy = true
                        callbackTone = DsStatusTone.NEUTRAL
                        callbackStatus = context.getString(R.string.main_ui_sending_to_the_server)
                        onForwardLoginCallback(pastedCallback) { result ->
                            callbackBusy = false
                            result.fold(
                                {
                                    callbackTone = DsStatusTone.SUCCESS
                                    callbackStatus = context.getString(R.string.main_ui_sent_finishing_sign_in)
                                    viewModel.clearPendingAgyLoginUrl()
                                },
                                {
                                    callbackTone = DsStatusTone.DANGER
                                    callbackStatus = it.message ?: it.javaClass.simpleName
                                }
                            )
                        }
                    },
                    onDismiss = { viewModel.clearPendingAgyLoginUrl() },
                    message = stringResource(R.string.chat_screen_antigravity_requires_google_authentication_to_access_g),
                    confirmEnabled = pastedCallback.isNotBlank() && !callbackBusy
                ) {
                    Text(
                        text = stringResource(R.string.main_ui_1_open_the_browser_and_sign_in),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    DsButton(
                        text = stringResource(R.string.chat_screen_open_browser),
                        onClick = openLoginBrowser,
                        kind = DsButtonKind.SECONDARY,
                        modifier = Modifier.fillMaxWidth()
                    )
                    DsTextField(
                        value = pastedCallback,
                        onValueChange = { pastedCallback = it; callbackStatus = null },
                        label = stringResource(R.string.chat_screen_address_starting_with_http_localhost),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    callbackStatus?.let { status ->
                        DsHintBanner(
                            text = status,
                            tone = callbackTone
                        )
                    }
                }
            }
        }
        agyLoginIssue?.let { issue ->
            val verifyUrl = issue.verificationUrl
            DsConfirmDialog(
                title = if (verifyUrl != null) stringResource(R.string.chat_screen_account_verification_required) else stringResource(R.string.agclio_agy_hub_sign_in_error_title),
                confirmLabel = if (verifyUrl != null) stringResource(R.string.chat_screen_verify_account) else stringResource(android.R.string.ok),
                dismissLabel = if (verifyUrl != null) stringResource(R.string.accounts_ui_cancel) else stringResource(R.string.accounts_ui_close),
                onConfirm = {
                    if (verifyUrl != null) {
                        openExternalUrl(context, verifyUrl).onFailure { e ->
                            android.util.Log.e("ChatScreen", "Failed to open browser: ${e.message}")
                        }
                    }
                    viewModel.clearAgyLoginIssue()
                },
                onDismiss = { viewModel.clearAgyLoginIssue() },
                message = issue.message
            )
        }
}

/**
 * Hosts chat utility, confirmation, picker, preview, and overlay dialogs outside [ChatScreen].
 * Subscribes directly to dialog-only flows ([ChatViewModel.terminatedToolDialog],
 * [ChatViewModel.sharedChatImports],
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
    cloudEnabled: Boolean,
    cloudProjects: List<com.agclio.data.session.AgyCloudProjectV2>,
    usedProjects: List<ProjectItem>,
    showStopConfirmDialog: Boolean,
    onDismissStopConfirm: () -> Unit,
    showLocalServerOutputDialog: Boolean,
    onDismissLocalServerOutput: () -> Unit,
    showRawPayloadDialog: String?,
    onDismissRawPayload: () -> Unit,
    showAttachmentSelector: Boolean,
    attachmentAnchorState: androidx.compose.runtime.State<androidx.compose.ui.unit.IntRect?>,
    attachmentMenuTrigger: DsPopupTriggerState,
    onDismissAttachmentSelector: () -> Unit,
    showAttachFromFiles: Boolean,
    onOpenAttachFromFiles: () -> Unit,
    onDismissAttachFromFiles: () -> Unit,
    showProjectPickerDialog: Boolean,
    onDismissProjectPicker: () -> Unit,
    onOpenProjectInstructions: (String) -> Unit = {},
    showGitCloneDialog: Boolean,
    onOpenGitClone: () -> Unit,
    onDismissGitClone: () -> Unit,
    showWorkspaceFolderBrowserDialog: Boolean,
    onOpenWorkspaceFolderBrowser: () -> Unit,
    onDismissWorkspaceFolderBrowser: () -> Unit,
    artifactsDrawerSession: () -> Any?,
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
    onPickImage: () -> Unit,
    filePickerLauncher: androidx.activity.compose.ManagedActivityResultLauncher<String, List<android.net.Uri>>,
    onNavigateToIde: () -> Unit,
    onOpenVideoStudio: (() -> Unit)? = null,
    onOpenSkills: (() -> Unit)? = null,
    onOpenMcp: (() -> Unit)? = null,
    onOpenNativeCli: (() -> Unit)? = null,
    onOpenNativeChildren: (() -> Unit)? = null,
    onOpenTeamDispatch: (() -> Unit)? = null,
    onRetainTurn: (() -> Unit)? = null,
    deliveryMode: String? = null,
    onDeliveryMode: (String) -> Unit,
    onOpenCodexGoal: (() -> Unit)? = null,
    onOpenBackgroundTerminals: (() -> Unit)? = null,
    onOpenSessionChanges: (() -> Unit)? = null,
    onOpenAgyHooksRules: (() -> Unit)? = null,
    onOpenAgyCliSettings: (() -> Unit)? = null,
    onOpenClaudeMemory: (() -> Unit)? = null,
    onOpenClaudeHooks: (() -> Unit)? = null,
    onOpenClaudePlugins: (() -> Unit)? = null,
    onOpenDshSessionRef: (() -> Unit)? = null,
    onOpenDshTrajectory: (() -> Unit)? = null,
    onOpenDshGoal: (() -> Unit)? = null
) {
    val context = LocalContext.current
    if (showStopConfirmDialog) {
        DsConfirmDialog(
            title = stringResource(R.string.chat_screen_stop_generation),
            confirmLabel = stringResource(R.string.chat_screen_stop_output),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = {
                onDismissStopConfirm()
                viewModel.stopStreaming()
            },
            onDismiss = onDismissStopConfirm,
            message = stringResource(R.string.chat_screen_do_you_want_to_stop_the_model),
            destructive = true
        )
    }

    TerminatedToolDialogHost(viewModel)

    // Local Server Output & Logs Dialog
    if (showLocalServerOutputDialog) {
        com.agclio.ui.components.LocalServerOutputDialog(
            onDismiss = { onDismissLocalServerOutput() }
        )
    }

    // Raw Request Payload Inspector Dialog (Developer Mode / Debug Builds)
    if (showRawPayloadDialog != null && com.agclio.data.preferences.AppBuildConfig.isDebug) {
        RawPayloadDialog(
            payloadJson = showRawPayloadDialog,
            onDismiss = { onDismissRawPayload() }
        )
    }

    // Attachment Selector Anchored Floating Popover
    if (showAttachmentSelector) {
        AttachmentSelectorBottomSheet(
            onPickImage = onPickImage,
            onTakePhoto = onTakePhotoClick,
            onPickFile = { filePickerLauncher.launch("*/*") },
            onPickFromFiles = onOpenAttachFromFiles,
            showWorkspace = true,
            onDismiss = { onDismissAttachmentSelector() },
            onOpenVideoStudio = onOpenVideoStudio,
            onOpenSkills = onOpenSkills,
            onOpenMcp = onOpenMcp,
            onOpenNativeCli = onOpenNativeCli,
            onOpenNativeChildren = onOpenNativeChildren,
            onOpenTeamDispatch = onOpenTeamDispatch,
            onRetainTurn = onRetainTurn,
            deliveryMode = deliveryMode,
            onDeliveryMode = onDeliveryMode,
            onOpenCodexGoal = onOpenCodexGoal,
            onOpenBackgroundTerminals = onOpenBackgroundTerminals,
            onOpenSessionChanges = onOpenSessionChanges,
            onOpenAgyHooksRules = onOpenAgyHooksRules,
            onOpenAgyCliSettings = onOpenAgyCliSettings,
            onOpenClaudeMemory = onOpenClaudeMemory,
            onOpenClaudeHooks = onOpenClaudeHooks,
            onOpenClaudePlugins = onOpenClaudePlugins,
            onOpenDshSessionRef = onOpenDshSessionRef,
            onOpenDshTrajectory = onOpenDshTrajectory,
            onOpenDshGoal = onOpenDshGoal,
            anchor = attachmentAnchorState.value,
            trigger = attachmentMenuTrigger,
        )
    }

    // Files on the agent's machine, attached by path (nothing is copied)
    if (showAttachFromFiles) {
        com.agclio.ui.files.FileExplorerDialog(
            stateKey = "chat_attach",
            title = stringResource(R.string.main_ui_attach_files),
            onPickFiles = { picked ->
                onDismissAttachFromFiles()
                viewModel.addExplorerFiles(picked)
            },
            pickFilesLabel = stringResource(R.string.main_ui_attach_files),
            showClipboard = false,
            onDismiss = { onDismissAttachFromFiles() }
        )
    }

    ChatPreviewDialogs(
        viewModel = viewModel,
        activeMarkdownDoc = activeMarkdownDoc,
        onDismissMarkdownDoc = onDismissMarkdownDoc,
        onNavigateToIde = onNavigateToIde,
        fileLinkOpener = fileLinkOpener
    )

    // "Open with" sheet, archive contents and progress for tapped file paths
    com.agclio.ui.files.FileLinkOpenerHost(fileLinkOpener)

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
                fileLinkOpener.open(filePath)
            }
        )
    }

    if (showProjectPickerDialog) {
        ChatWorkspacePicker(
            viewModel, currentConv, conversations, isAgyChat, cloudEnabled, cloudProjects, usedProjects,
            onDismissProjectPicker, onOpenWorkspaceFolderBrowser, onOpenGitClone, onOpenCloudCreate, onOpenCloudProjects,
            onOpenProjectInstructions = onOpenProjectInstructions
        )
    }

    if (showGitCloneDialog) {
        com.agclio.ui.components.GitCloneDialog(
            onCloned = { clonedProj ->
                onDismissGitClone()
                if (com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint()) {
                    viewModel.selectChatWorkspace(clonedProj)
                } else {
                    // The actual clone receipt is a named project, not a new chat cwd.
                    IdeDaemonManager.setActiveProject(clonedProj, register = true)
                }
            },
            onDismiss = { onDismissGitClone() }
        )
    }

    if (showWorkspaceFolderBrowserDialog) {
        val remote = com.agclio.data.preferences.AuthPreferences.currentRemoteMode
        val initialWorkspacePath = if (remote) currentConv?.workspaceUri?.removePrefix("file://")?.takeIf { it.startsWith("/") }
            ?: IdeDaemonManager.activeProject.value?.path
            else com.agclio.data.local.RuntimeEnvironments.defaultUserWorkDirectory(context)
        val initialWorkspaceSide = if (!com.agclio.data.preferences.AuthPreferences.currentRemoteMode &&
            initialWorkspacePath != null &&
            (initialWorkspacePath.startsWith("/storage/") || initialWorkspacePath == "/sdcard" || initialWorkspacePath.startsWith("/sdcard/"))
        ) com.agclio.data.files.ExplorerSide.PHONE else com.agclio.data.files.ExplorerSide.BRIDGE
        com.agclio.ui.files.FileExplorerDialog(
            stateKey = "chat_workspace",
            initialPath = initialWorkspacePath,
            title = stringResource(if (remote) R.string.main_ui_choose_the_chat_s_project_folder else R.string.main_ui_workspace),
            confirmLabel = stringResource(R.string.main_ui_use_this_folder),
            allowPhoneTab = true,
            initialSide = initialWorkspaceSide,
            onConfirmFolder = if (remote) { folder ->
                val selectedProj = ProjectItem(File(folder).name.ifBlank { folder }, folder)
                if (viewModel.selectChatWorkspace(selectedProj)) {
                    com.agclio.data.daemon.IdeDaemonManager.setActiveProject(selectedProj, register = true)
                    onDismissWorkspaceFolderBrowser()
                }
            } else null,
            onOpenFolderInIde = if (!remote) { folder ->
                com.agclio.data.files.IdeFileLauncher.openFolderAsProject(folder)
                onDismissWorkspaceFolderBrowser()
                onNavigateToIde()
            } else null,
            onOpenedInIde = {
                onDismissWorkspaceFolderBrowser()
                onNavigateToIde()
            },
            onProjectCreated = { created ->
                if (viewModel.selectChatWorkspace(created)) onDismissWorkspaceFolderBrowser()
            },
            onDismiss = { onDismissWorkspaceFolderBrowser() }
        )
    }

    // Native Bottom Half-Screen Artifacts Sheet (reuses DsBottomSheet spring & drag-to-dismiss)
    val drawerSession = artifactsDrawerSession()
    val canInteract = { drawerSession != null && artifactsDrawerSession() === drawerSession }
    val dismissArtifactsDrawer: () -> Unit = { if (canInteract()) onDismissArtifactsDrawer() }
    if (drawerSession != null) {
        com.agclio.ui.designsystem.DsBottomSheet(
            onDismiss = dismissArtifactsDrawer,
            skipPartiallyExpanded = false,
        ) {
            ArtifactsDrawerContent(
                artifacts = artifacts,
                canInteract = canInteract,
            )
        }
    }

}


/** Tool-stop state is only consumed by the confirmation dialog. */
@Composable
private fun TerminatedToolDialogHost(viewModel: ChatViewModel) {
    val terminatedToolDialogState by viewModel.terminatedToolDialog.collectAsStateWithLifecycle()
    // Command Terminated Action Dialog (When user clicks Stop during command execution)
    terminatedToolDialogState?.let { (toolCall, msgId) ->
        var userFeedback by remember(toolCall.id) { mutableStateOf("") }

        DsConfirmDialog(
            title = stringResource(R.string.chat_screen_command_terminated),
            confirmLabel = stringResource(R.string.chat_screen_send_to_ai_proceed),
            dismissLabel = stringResource(R.string.chat_screen_stop_turn_here),
            onConfirm = {
                viewModel.proceedAfterTermination(toolCall, msgId, userFeedback)
            },
            onDismiss = { viewModel.dismissTerminatedToolDialog() },
            message = stringResource(R.string.chat_screen_you_stopped_the_running_command)
        ) {
            val cmdShape = RoundedCornerShape(AgclioDesign.radii.sm)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(cmdShape)
                    .background(com.agclio.theme.AppColors.terminalBg, cmdShape)
            ) {
                Text(
                    text = "$ ${toolCall.command}",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = AppColors.terminalFg,
                    modifier = Modifier.padding(10.dp)
                )
            }
            DsTextField(
                value = userFeedback,
                onValueChange = { userFeedback = it },
                label = stringResource(R.string.chat_screen_explain_why_or_give_new_instructions_to),
                placeholder = stringResource(R.string.chat_screen_e_g_it_was_taking_too_long),
                singleLine = false,
                maxLines = 3,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

/** Shared and local preview dialogs have an independent lifetime from the utility controls. */
@Composable
private fun ChatPreviewDialogs(
    viewModel: ChatViewModel,
    activeMarkdownDoc: Pair<String, String>?,
    onDismissMarkdownDoc: () -> Unit,
    onNavigateToIde: () -> Unit,
    fileLinkOpener: com.agclio.ui.files.FileLinkOpener
) {
    val scope = rememberCoroutineScope()
    val incomingMarkdownPreview by viewModel.incomingMarkdownPreview.collectAsStateWithLifecycle()
    val sharedChatImport by viewModel.sharedChatImports.state.collectAsStateWithLifecycle()
    fun openMarkdownInIde(path: String, fallbackContent: String, dismiss: () -> Unit) {
        dismiss()
        scope.launch {
            val content = withContext(Dispatchers.IO) {
                try { File(path).readText() } catch (e: Exception) { fallbackContent }
            }
            IdeDaemonManager.openOrSelectTab(path, File(path).name, content)
            onNavigateToIde()
        }
    }

    activeMarkdownDoc?.let { (docPath, docContent) ->
        MarkdownDocViewerModal(
            filePath = docPath,
            content = docContent,
            onDismiss = onDismissMarkdownDoc,
            onOpenInIde = { path ->
                onDismissMarkdownDoc()
                fileLinkOpener.open(path, line = 1)
            }
        )
    }

    incomingMarkdownPreview?.let { (docPath, docContent) ->
        MarkdownDocViewerModal(
            filePath = docPath,
            content = docContent,
            onDismiss = viewModel::dismissIncomingMarkdownPreview,
            onOpenInIde = { path -> openMarkdownInIde(path, docContent, viewModel::dismissIncomingMarkdownPreview) }
        )
    }

    when (val state = sharedChatImport) {
        is SharedChatImport.Loading -> key(state) {
            SharedChatLoadingDialog(onCancel = { viewModel.cancelSharedConversationLoading(state) })
        }
        is SharedChatImport.Ready -> key(state.load) {
            SharedChatViewerModal(data = state.data, onDismiss = { viewModel.sharedChatImports.clear(state) })
        }
        null -> Unit
    }
}
