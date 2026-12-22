@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.chat

import ai.antigem.theme.DsPopupTriggerState
import ai.antigem.ui.designsystem.dsSurfaceInnerRim
import ai.antigem.ui.designsystem.dsSoftPopoverShadow
import ai.antigem.ui.designsystem.DsSurfaceRimTier
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import ai.antigem.ui.components.openAgentSignInBrowser
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.compose.animation.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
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
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import ai.antigem.data.daemon.IdeApiClient
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.domain.model.ChatMessage
import ai.antigem.theme.*
import ai.antigem.ui.designsystem.DsMorphingContent
import androidx.activity.compose.rememberLauncherForActivityResult
import ai.antigem.ui.components.AttachmentSelectorBottomSheet
import ai.antigem.ui.components.RawPayloadDialog
import ai.antigem.ui.components.parseMarkdownBlocks
import ai.antigem.ui.components.FileDetailsDialog
import ai.antigem.ui.components.MarkdownDocViewerModal
import ai.antigem.ui.components.SharedChatViewerModal
import ai.antigem.ui.components.SharedChatLoadingDialog
import ai.antigem.ui.components.ProjectPickerDialog
import ai.antigem.ui.drawer.ArtifactsDrawerContent
import androidx.compose.foundation.interaction.MutableInteractionSource
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ai.antigem.ui.files.FileLinkOpener
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.ArtifactSnapshot
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.ui.cloud.cloudProjectsSection
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsFullScreenDialog
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField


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
    val pendingLoginUrl by agyBackend.pendingLoginUrl.collectAsStateWithLifecycle()
    val agyLoginIssue by agyBackend.agyLoginIssue.collectAsStateWithLifecycle()
        if (pendingLoginUrl != null) {
            val targetUrl = pendingLoginUrl!!
            val remoteSignIn = AuthPreferences.currentRemoteMode
            var pastedCallback by remember(targetUrl) { mutableStateOf("") }
            var callbackStatus by remember(targetUrl) { mutableStateOf<String?>(null) }
            var callbackTone by remember(targetUrl) { mutableStateOf(DsStatusTone.NEUTRAL) }
            var callbackBusy by remember(targetUrl) { mutableStateOf(false) }
            val openLoginBrowser: () -> Unit = {
                if (openAgentSignInBrowser(context, targetUrl) && !remoteSignIn) {
                    agyBackend.clearPendingLoginUrl()
                }
            }
            if (!remoteSignIn) {
                DsConfirmDialog(
                    title = stringResource(R.string.chat_screen_sign_in_with_browser),
                    confirmLabel = stringResource(R.string.chat_screen_open_browser),
                    dismissLabel = stringResource(R.string.accounts_ui_cancel),
                    onConfirm = openLoginBrowser,
                    onDismiss = { agyBackend.clearPendingLoginUrl() },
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
                                    agyBackend.clearPendingLoginUrl()
                                },
                                {
                                    callbackTone = DsStatusTone.DANGER
                                    callbackStatus = it.message ?: it.javaClass.simpleName
                                }
                            )
                        }
                    },
                    onDismiss = { agyBackend.clearPendingLoginUrl() },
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
                        try {
                            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(verifyUrl)).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            context.startActivity(intent)
                        } catch (e: Exception) {
                            android.util.Log.e("ChatScreen", "Failed to open browser: ${e.message}")
                        }
                    }
                    agyBackend.clearAgyLoginIssue()
                },
                onDismiss = { agyBackend.clearAgyLoginIssue() },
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
    isPaseoChat: Boolean,
    cloudEnabled: Boolean,
    cloudProjects: List<ai.antigem.data.agent.agy.AgyCloud.CloudProject>,
    usedProjects: List<ProjectItem>,
    showStopConfirmDialog: Boolean,
    onDismissStopConfirm: () -> Unit,
    showLocalServerOutputDialog: Boolean,
    onDismissLocalServerOutput: () -> Unit,
    showRawPayloadDialog: String?,
    onDismissRawPayload: () -> Unit,
    showAttachmentSelector: Boolean,
    attachmentAnchor: androidx.compose.ui.unit.IntRect?,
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
    onOpenSkills: (() -> Unit)? = null,
    onOpenMcp: (() -> Unit)? = null,
    onOpenNativeCli: (() -> Unit)? = null,
    onOpenNativeChildren: (() -> Unit)? = null,
    onOpenSessionSettings: (() -> Unit)? = null,
    onOpenCodexGoal: (() -> Unit)? = null,
    onOpenBackgroundTerminals: (() -> Unit)? = null,
    onOpenSessionChanges: (() -> Unit)? = null,
    onOpenAgyHooksRules: (() -> Unit)? = null,
    onOpenAgyCliSettings: (() -> Unit)? = null,
    onOpenClaudeMemory: (() -> Unit)? = null,
    onOpenClaudeHooks: (() -> Unit)? = null,
    onOpenClaudePlugins: (() -> Unit)? = null,
    onDelegatePaseoTask: (() -> Unit)? = null,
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
        ai.antigem.ui.components.LocalServerOutputDialog(
            onDismiss = { onDismissLocalServerOutput() }
        )
    }

    // Raw Request Payload Inspector Dialog (Developer Mode / Debug Builds)
    if (showRawPayloadDialog != null && ai.antigem.data.preferences.AppBuildConfig.isDebug) {
        RawPayloadDialog(
            payloadJson = showRawPayloadDialog,
            onDismiss = { onDismissRawPayload() }
        )
    }

    val hasMcpSessionSummary = currentConv.hasCodexMcpSessionSummary()
    var mcpSummaryOpen by androidx.compose.runtime.remember(currentConv?.id, onOpenMcp != null, hasMcpSessionSummary) {
        androidx.compose.runtime.mutableStateOf(false)
    }
    if (mcpSummaryOpen && onOpenMcp != null && hasMcpSessionSummary) {
        ChatMcpSummaryDialog(
            conversation = currentConv,
            backend = viewModel.codexBackend,
            onDismiss = { mcpSummaryOpen = false },
            onManage = { mcpSummaryOpen = false; onOpenMcp() },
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
            onOpenSkills = onOpenSkills,
            onOpenMcp = if (onOpenMcp != null) {
                if (hasMcpSessionSummary) ({ mcpSummaryOpen = true }) else onOpenMcp
            } else null,
            onOpenNativeCli = onOpenNativeCli,
            onOpenNativeChildren = onOpenNativeChildren,
            onOpenSessionSettings = onOpenSessionSettings,
            onOpenCodexGoal = onOpenCodexGoal,
            onOpenBackgroundTerminals = onOpenBackgroundTerminals,
            onOpenSessionChanges = onOpenSessionChanges,
            onOpenAgyHooksRules = onOpenAgyHooksRules,
            onOpenAgyCliSettings = onOpenAgyCliSettings,
            onOpenClaudeMemory = onOpenClaudeMemory,
            onOpenClaudeHooks = onOpenClaudeHooks,
            onOpenClaudePlugins = onOpenClaudePlugins,
            onDelegatePaseoTask = onDelegatePaseoTask,
            onOpenDshSessionRef = onOpenDshSessionRef,
            onOpenDshTrajectory = onOpenDshTrajectory,
            onOpenDshGoal = onOpenDshGoal,
            anchor = attachmentAnchor,
            trigger = attachmentMenuTrigger,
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
                fileLinkOpener.open(filePath)
            }
        )
    }

    if (showProjectPickerDialog) {
        ChatWorkspacePicker(
            viewModel, currentConv, conversations, isAgyChat, isPaseoChat, cloudEnabled, cloudProjects, usedProjects,
            onDismissProjectPicker, onOpenWorkspaceFolderBrowser, onOpenGitClone, onOpenCloudCreate, onOpenCloudProjects,
            onOpenProjectInstructions = onOpenProjectInstructions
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
        val initialWorkspacePath = currentConv?.workspaceUri?.removePrefix("file://")?.takeIf { it.startsWith("/") }
            ?: IdeDaemonManager.activeProject.value?.path
            ?: ai.antigem.data.local.LocalEnvironmentManager.localProjectsBrowsePath(context)
        val initialWorkspaceSide = if (!ai.antigem.data.preferences.AuthPreferences.currentRemoteMode &&
            initialWorkspacePath != null &&
            (initialWorkspacePath.startsWith("/storage/") || initialWorkspacePath == "/sdcard" || initialWorkspacePath.startsWith("/sdcard/"))
        ) ai.antigem.data.files.ExplorerSide.PHONE else ai.antigem.data.files.ExplorerSide.BRIDGE
        ai.antigem.ui.files.FileExplorerDialog(
            stateKey = "chat_workspace",
            initialPath = initialWorkspacePath,
            title = stringResource(R.string.main_ui_choose_the_chat_s_project_folder),
            confirmLabel = stringResource(R.string.main_ui_use_this_folder),
            allowPhoneTab = true,
            initialSide = initialWorkspaceSide,
            onConfirmFolder = { folder ->
                val selectedProj = ProjectItem(File(folder).name.ifBlank { folder }, folder)
                if (viewModel.selectChatWorkspace(selectedProj)) onDismissWorkspaceFolderBrowser()
            },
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

    // Centered Floating Artifacts Card Modal (V1 sheet-radius card, hugs content height)
    val drawerSession = artifactsDrawerSession()
    val canInteract = { drawerSession != null && artifactsDrawerSession() === drawerSession }
    val dismissArtifactsDrawer: () -> Unit = { if (canInteract()) onDismissArtifactsDrawer() }
    AnimatedVisibility(
        visible = drawerSession != null,
        enter = AppMotion.Transitions.sidePanelScrimEnter(LocalReducedMotion.current),
        exit = AppMotion.Transitions.sidePanelScrimExit(LocalReducedMotion.current),
        modifier = Modifier
            .fillMaxSize()
            .zIndex(90000f)
            .then(if (drawerSession != null) Modifier else Modifier.clearAndSetSemantics { hideFromAccessibility() })
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.48f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = dismissArtifactsDrawer,
                )
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = AgclioDesign.spacing.xxl),
            contentAlignment = Alignment.Center
        ) {
            val modalShape = RoundedCornerShape(AgclioDesign.radii.sheet)
            val modalIsDark = isAppInDarkTheme()
            Surface(
                modifier = Modifier
                    .animateEnterExit(
                        enter = AppMotion.Transitions.modalEnter(LocalReducedMotion.current),
                        exit = AppMotion.Transitions.modalExit(LocalReducedMotion.current)
                    )
                    .widthIn(max = 460.dp)
                    .fillMaxWidth()
                    .heightIn(max = 580.dp)
                    .dsSoftPopoverShadow(
                        elevation = if (modalIsDark) 16.dp else 18.dp,
                        cornerRadius = AgclioDesign.radii.sheet,
                        isDark = modalIsDark,
                        alphaScale = 1f,
                    )
                    .dsSurfaceInnerRim(shape = modalShape, tier = DsSurfaceRimTier.FLOATING)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { /* Absorb clicks */ },
                shape = modalShape,
                color = ai.antigem.ui.designsystem.dsGroupedCanvasColor(),
                border = null,
                shadowElevation = AgclioDesign.elevation.flat,
                tonalElevation = AgclioDesign.elevation.flat
            ) {
                ArtifactsDrawerContent(
                    artifacts = artifacts,
                    onClose = dismissArtifactsDrawer,
                    canInteract = canInteract,
                )
            }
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
            Surface(
                shape = RoundedCornerShape(AgclioDesign.radii.sm),
                color = ai.antigem.theme.AppColors.terminalBg,
                modifier = Modifier.fillMaxWidth()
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
    fileLinkOpener: ai.antigem.ui.files.FileLinkOpener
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
    onOpenProjectInstructions: (String) -> Unit = {},
    inline: Boolean = false
) {
    LaunchedEffect(Unit) {
        IdeDaemonManager.loadProjects(conversations)
    }
    val pickerContext = LocalContext.current
    val currentConvPath = ai.antigem.data.local.RuntimeEnvironments.appWorkspacePath(pickerContext, currentConv?.workspaceUri)
    val nativeLocal = !isPaseoChat && currentConv?.acpProvider == null && !AuthPreferences.currentRemoteMode &&
        currentConv?.agent in setOf(ai.antigem.domain.model.AgentKind.CODEX, ai.antigem.domain.model.AgentKind.OPENCODE)
    val activeProj = if (currentConvPath.isNotBlank()) {
        usedProjects.find {
            ai.antigem.data.local.RuntimeEnvironments.appWorkspacePath(pickerContext, it.path) == currentConvPath
        } ?: if (nativeLocal) null else ProjectItem(File(currentConvPath).name, currentConvPath)
    } else null

    val agyWorkspace = !isPaseoChat && isAgyChat
    val chatCloudId = if (agyWorkspace) {
        currentConv?.cloudProjectId ?: ai.antigem.data.agent.agy.AgyCloud.selectedProjectId.collectAsStateWithLifecycle().value
    } else null
    val cloudAvailable = agyWorkspace && cloudEnabled
    val activeAgent = currentConv?.agent ?: viewModel.newChatAgent.collectAsStateWithLifecycle().value
    val nativeCodex = !isPaseoChat && currentConv?.acpProvider == null &&
        activeAgent == ai.antigem.domain.model.AgentKind.CODEX
    val nativeClaude = !isPaseoChat && currentConv?.acpProvider == null &&
        activeAgent == ai.antigem.domain.model.AgentKind.CLAUDE
    val codexCloudEnvs by ai.antigem.data.agent.codex.CodexCloudWorkspace.savedEnvs.collectAsStateWithLifecycle()
    LaunchedEffect(nativeCodex) {
        if (nativeCodex) ai.antigem.data.agent.codex.CodexCloudWorkspace.load(pickerContext)
    }
    val codexCloudSelected = nativeCodex && currentConv?.isCloud == true
    val cloudError = if (cloudAvailable && !nativeCodex)
        ai.antigem.data.agent.agy.AgyCloud.error.collectAsStateWithLifecycle().value else null
    val cloudPickerSection: (androidx.compose.foundation.lazy.LazyListScope.() -> Unit)? = when {
        nativeCodex && !AuthPreferences.currentRemoteMode -> fun androidx.compose.foundation.lazy.LazyListScope.() {
            codexCloudSection(
                envs = codexCloudEnvs,
                cloudSelected = codexCloudSelected,
                selectedEnvId = currentConv?.cloudProjectId,
                onSelect = { envId ->
                    viewModel.codexBackend.setNewChatCloudEnv(envId)
                    onDismissProjectPicker()
                },
                onAdded = { envId ->
                    viewModel.codexBackend.setNewChatCloudEnv(envId)
                    onDismissProjectPicker()
                },
            )
        }
        nativeClaude -> fun androidx.compose.foundation.lazy.LazyListScope.() {
            claudeCloudWebSection(
                onOpened = onDismissProjectPicker,
            )
        }
        cloudAvailable -> fun androidx.compose.foundation.lazy.LazyListScope.() {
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
        else -> null
    }
    val anyCloudSelected = chatCloudId != null || codexCloudSelected
    val isAcp = currentConv?.acpProvider != null
    val acpSession = currentConv?.id?.let { id ->
        viewModel.acpBackend.sessions.collectAsStateWithLifecycle().value[id]
    }
    val editable = viewModel.canChangeChatWorkspace(currentConv)
    val allowNoWorkspace = !isAcp || acpSession?.transcript?.provider?.directory.isNullOrBlank()
    val onSelect: (ProjectItem?) -> Boolean = viewModel::selectChatWorkspace
    val createCloud = onOpenCloudCreate.takeIf { cloudAvailable }
    val manageCloud = onOpenCloudProjects.takeIf { cloudAvailable }
    // Keep editor state inside the picker so opening it never dismisses its owner.
    val directoryConversation = acpSession?.transcript?.conversation ?: currentConv
    val workingDirectoryContent: (@Composable () -> Unit)? =
        if (directoryConversation != null && viewModel.canChangeWorkingDirectory(directoryConversation) &&
            (!isAcp || acpSession != null)
        ) {
            {
                WorkingDirectoryEditor(
                    conversation = directoryConversation,
                    onSave = { path -> viewModel.changeWorkingDirectory(directoryConversation.id, path) }
                )
            }
        } else null
    val openProjectInstructions: (ProjectItem) -> Unit = { project ->
        project.path.takeIf { it.isNotBlank() }?.let(onOpenProjectInstructions)
    }
    val activeLocalGitPath = if (inline) null
        else activeProj?.path?.takeIf { it.isNotBlank() && !anyCloudSelected && !AuthPreferences.currentRemoteMode }
    val combinedExtraSection: (androidx.compose.foundation.lazy.LazyListScope.() -> Unit)? =
        if (cloudPickerSection == null && activeLocalGitPath == null) null
        else fun androidx.compose.foundation.lazy.LazyListScope.() {
            cloudPickerSection?.invoke(this)
            if (activeLocalGitPath != null) {
                item(key = "workspace_git_workbench_header") {
                    ai.antigem.ui.designsystem.DsSectionHeader(
                        title = "Git 与并行分支",
                        modifier = androidx.compose.ui.Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
                item(key = "workspace_git_workbench_row") {
                    ai.antigem.ui.components.WorkspacePickerRow(
                        title = "Git 工作台",
                        description = "查看变更、提交推送、创建或切换并行分支",
                        icon = ai.antigem.ui.designsystem.DsRoundedIcons.Code,
                        selected = false,
                        index = 0,
                        count = 1,
                    ) {
                        onDismissProjectPicker()
                        viewModel.openChatGitWorkbench(currentConv, activeLocalGitPath)
                    }
                }
            }
        }
    if (inline) {
        ai.antigem.ui.components.ProjectPickerContent(
            projects = usedProjects, activeProject = if (anyCloudSelected) null else activeProj,
            onSelectProject = onSelect, onBrowseFolder = onOpenWorkspaceFolderBrowser,
            onCloneRepo = onOpenGitClone, onCreateCloud = createCloud, onManageWorkspaces = manageCloud,
            onOpenProjectInstructions = openProjectInstructions,
            cloudSection = combinedExtraSection, cloudSelected = anyCloudSelected,
            editable = editable, allowNoWorkspace = allowNoWorkspace,
            workingDirectoryContent = workingDirectoryContent,
            onDismiss = onDismissProjectPicker, inline = true
        )
    } else {
        ProjectPickerDialog(
            projects = usedProjects, activeProject = if (anyCloudSelected) null else activeProj,
            onSelectProject = onSelect, onBrowseFolder = onOpenWorkspaceFolderBrowser,
            onCloneRepo = onOpenGitClone, onCreateCloud = createCloud, onManageWorkspaces = manageCloud,
            onOpenProjectInstructions = openProjectInstructions,
            cloudSection = combinedExtraSection, cloudSelected = anyCloudSelected,
            editable = editable, allowNoWorkspace = allowNoWorkspace,
            workingDirectoryContent = workingDirectoryContent,
            onDismiss = onDismissProjectPicker
        )
    }
}

/** Inline session CWD editor shared by the anchored and modal workspace pickers. */
@Composable
private fun WorkingDirectoryEditor(
    conversation: Conversation,
    onSave: (String) -> String?
) {
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val configuredPath = conversation.workingDirectory ?: conversation.workspaceUri.removePrefix("file://")
    val defaultPath = if (conversation.acpProvider != null || conversation.agent == ai.antigem.domain.model.AgentKind.CODEX) {
        ai.antigem.data.local.RuntimeEnvironments.current(context).homePath
    } else {
        ai.antigem.data.local.LocalEnvironmentManager.getHomeDir(context).absolutePath
    }
    val displayedPath = configuredPath.ifBlank { defaultPath }
    var editing by remember(conversation.id) { mutableStateOf(false) }
    var path by remember(conversation.id) { mutableStateOf("") }
    var error by remember(conversation.id) { mutableStateOf<String?>(null) }

    fun finishEditing() {
        focus.clearFocus(force = true)
        keyboard?.hide()
        editing = false
        error = null
    }

    DsMorphingContent(
        targetState = editing,
        modifier = Modifier.fillMaxWidth(),
        direction = { from, to ->
            if (!from && to) 1
            else if (from && !to) -1
            else 0
        },
        label = "working_directory_editor"
    ) { isEditing ->
        if (!isEditing) {
            ai.antigem.ui.designsystem.DsActionItem(
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs)) {
                        Text(stringResource(R.string.agent_working_directory))
                        Text(
                            displayedPath,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                },
                leadingIcon = { Icon(ai.antigem.ui.designsystem.DsRoundedIcons.Folder, null) },
                trailingIcon = { Icon(ai.antigem.ui.designsystem.DsRoundedIcons.Edit, null) },
                onClick = {
                    path = displayedPath
                    error = null
                    editing = true
                }
            )
        } else {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
            ) {
                Text(stringResource(R.string.agent_working_directory), style = MaterialTheme.typography.titleSmall)
                DsTextField(
                    value = path,
                    onValueChange = { path = it; error = null },
                    modifier = Modifier.fillMaxWidth(),
                    label = stringResource(R.string.agent_working_directory_path),
                    singleLine = true,
                    isError = error != null,
                    supportingText = error
                )
                ai.antigem.ui.designsystem.DsActionPair(
                    secondaryLabel = stringResource(android.R.string.cancel),
                    primaryLabel = stringResource(android.R.string.ok),
                    onSecondary = { finishEditing() },
                    onPrimary = {
                        error = onSave(path.trim())
                        if (error == null) finishEditing()
                    }
                )
            }
        }
    }
}
