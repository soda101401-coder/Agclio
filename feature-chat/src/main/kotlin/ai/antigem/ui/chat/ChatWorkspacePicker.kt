@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.animation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import ai.antigem.data.preferences.AuthPreferences
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.theme.*
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.components.ProjectPickerDialog
import java.io.File
import ai.antigem.domain.model.Conversation
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.ui.cloud.cloudProjectsSection
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsTextField

/** One workspace selection path shared by the inline composer and other entry points. */
@Composable
internal fun ChatWorkspacePicker(
    viewModel: ChatViewModel,
    currentConv: Conversation?,
    conversations: List<Conversation>,
    isAgyChat: Boolean,
    cloudEnabled: Boolean,
    cloudProjects: List<ai.antigem.data.session.AgyCloudProjectV2>,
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
    val currentConvPath = if (currentConv?.isCloud == true) "" else
        ai.antigem.data.local.RuntimeEnvironments.appWorkspacePath(pickerContext, currentConv?.workspaceUri)
    val nativeLocal = currentConv?.acpProvider == null && !AuthPreferences.currentRemoteMode &&
        currentConv?.agent in setOf(ai.antigem.domain.model.AgentKind.CODEX, ai.antigem.domain.model.AgentKind.OPENCODE)
    val activeProj = if (currentConvPath.isNotBlank()) {
        usedProjects.find {
            ai.antigem.data.local.RuntimeEnvironments.appWorkspacePath(pickerContext, it.path) == currentConvPath
        } ?: if (nativeLocal) null else ProjectItem(File(currentConvPath).name, currentConvPath)
    } else null

    val agyWorkspace = isAgyChat
    val chatCloudId = if (agyWorkspace) {
        currentConv?.cloudProjectId
    } else null
    val cloudAvailable = agyWorkspace && cloudEnabled
    LaunchedEffect(cloudAvailable) {
        if (cloudAvailable) ai.antigem.data.session.RustBridgeControlStore.refreshAgyCloudProjects(prepare = true)
    }
    val activeAgent = currentConv?.agent ?: viewModel.newChatAgent.collectAsStateWithLifecycle().value
    val nativeCodex = currentConv?.acpProvider == null &&
        activeAgent == ai.antigem.domain.model.AgentKind.CODEX
    val nativeClaude = currentConv?.acpProvider == null &&
        activeAgent == ai.antigem.domain.model.AgentKind.CLAUDE
    val codexCloudCatalog = rememberCodexCloudCatalog(nativeCodex && !AuthPreferences.currentRemoteMode)
    val codexCloudEnvs = codexCloudCatalog.entries
    val codexCloudSelected = nativeCodex && currentConv?.isCloud == true
    val reviewedCloudOwner = ai.antigem.data.session.RustBridgeControlStore.currentAgyCloudOwner()
    val cloudError = if (cloudAvailable && !nativeCodex)
        ai.antigem.data.session.RustBridgeControlStore.agyCloudError.collectAsStateWithLifecycle().value else null
    val cloudPickerSection: (androidx.compose.foundation.lazy.LazyListScope.() -> Unit)? = when {
        nativeCodex && !AuthPreferences.currentRemoteMode -> fun androidx.compose.foundation.lazy.LazyListScope.() {
            codexCloudSection(
                envs = codexCloudEnvs,
                selectedId = currentConv?.takeIf { it.isCloud && it.agent == ai.antigem.domain.model.AgentKind.CODEX }?.cloudProjectId,
                error = codexCloudCatalog.error,
                onSelect = { envId ->
                    viewModel.selectCodexCloudEnvironment(envId)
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
                projects = cloudProjects.takeIf { reviewedCloudOwner != null }.orEmpty(),
                selectedId = chatCloudId,
                error = cloudError,
                onSelect = { id ->
                    if (reviewedCloudOwner != null && reviewedCloudOwner == ai.antigem.data.session.RustBridgeControlStore.currentAgyCloudOwner()) {
                        if (!viewModel.setNewAgyChatCloudProject(id, reviewedCloudOwner)) viewModel.startCloudChat(id)
                        onDismissProjectPicker()
                    }
                }
            )
        }
        else -> null
    }
    val anyCloudSelected = currentConv?.isCloud == true || codexCloudSelected
    val isAcp = currentConv?.acpProvider != null
    val editable = viewModel.canChangeChatWorkspace(currentConv)
    val allowNoWorkspace = true
    val onSelect: (ProjectItem?) -> Boolean = viewModel::selectChatWorkspace
    val createCloud = onOpenCloudCreate.takeIf { cloudAvailable }
    val manageCloud = onOpenCloudProjects.takeIf { cloudAvailable }
    // Keep editor state inside the picker so opening it never dismisses its owner.
    val directoryConversation = currentConv
    val workingDirectoryContent: (@Composable () -> Unit)? =
        if (directoryConversation != null && !directoryConversation.isCloud && viewModel.canChangeWorkingDirectory(directoryConversation) && !isAcp) {
            {
                WorkingDirectoryEditor(
                    conversation = directoryConversation,
                    anchored = inline,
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

/** The anchored picker shows only the row; the sheet keeps its in-place editor. */
@Composable
private fun WorkingDirectoryEditor(
    conversation: Conversation,
    anchored: Boolean,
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

    fun savePath() {
        error = onSave(path.trim())
        if (error == null) finishEditing()
    }

    val pathField: @Composable () -> Unit = {
        DsTextField(
            value = path,
            onValueChange = { path = it; error = null },
            modifier = Modifier.fillMaxWidth(),
            label = stringResource(R.string.agent_working_directory_path),
            singleLine = true,
            isError = error != null,
            supportingText = error
        )
    }

    DsMorphingContent(
        targetState = editing && !anchored,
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
                pathField()
                ai.antigem.ui.designsystem.DsActionPair(
                    secondaryLabel = stringResource(android.R.string.cancel),
                    primaryLabel = stringResource(android.R.string.ok),
                    onSecondary = { finishEditing() },
                    onPrimary = ::savePath
                )
            }
        }
    }
    if (anchored && editing) {
        DsConfirmDialog(
            title = stringResource(R.string.agent_working_directory),
            confirmLabel = stringResource(android.R.string.ok),
            dismissLabel = stringResource(android.R.string.cancel),
            onConfirm = ::savePath,
            onDismiss = ::finishEditing,
        ) {
            pathField()
        }
    }
}
