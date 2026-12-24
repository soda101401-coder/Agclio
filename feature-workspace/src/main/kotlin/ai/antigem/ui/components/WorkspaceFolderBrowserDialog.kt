package ai.antigem.ui.components

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.core.resources.R
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ai.antigem.data.daemon.IdeApiClient
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.data.files.FileExplorerApi
import ai.antigem.data.files.PhoneSource
import ai.antigem.data.local.LocalEnvironmentManager
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsTopBarExpandButton
import ai.antigem.ui.designsystem.DsTopBarExpandCard
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsCompactRow
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsFullScreenDialog
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIcon
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.DsTopBar
import androidx.compose.material.icons.outlined.FolderOpen
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import ai.antigem.ui.designsystem.DsSpacedColumn
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.files.copyText

private class FolderListingRequest(
    val path: String?,
    val external: Boolean,
    val editorScope: String = RustPublicServices.editorConnectionScope(),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkspaceFolderBrowserDialog(
    initialPath: String? = null,
    onSelectFolder: (ProjectItem) -> Unit,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val isLocalMode = !AuthPreferences.currentRemoteMode
    remember { PhoneSource.init(context) }
    val defaultInternalPath = remember { LocalEnvironmentManager.localProjectsBrowsePath(context) ?: "~" }
    val startPath = initialPath?.takeIf { it.isNotBlank() } ?: defaultInternalPath
    val startsExternal = isLocalMode && (startPath.startsWith("/storage/") || startPath == "/sdcard" || startPath.startsWith("/sdcard/"))
    var useExternalStorage by remember { mutableStateOf(startsExternal) }
    var currentPath by remember { mutableStateOf(startPath) }
    var parentPath by remember { mutableStateOf("") }
    var directories by remember { mutableStateOf<List<ProjectItem>>(emptyList()) }
    var isLoading by remember { mutableStateOf(true) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var listingRequest by remember { mutableStateOf(FolderListingRequest(startPath, startsExternal)) }
    var showNewFolderDialog by remember { mutableStateOf(false) }
    var newFolderName by remember { mutableStateOf("") }
    var isCreatingFolder by remember { mutableStateOf(false) }
    var createAgentsMd by remember(showNewFolderDialog) { mutableStateOf(false) }
    var initialInstructions by remember(showNewFolderDialog) { mutableStateOf("") }
    var unconfirmedSeedFolder by remember(showNewFolderDialog) { mutableStateOf<Pair<String, Boolean>?>(null) }
    var unconfirmedCreateParent by remember(showNewFolderDialog) { mutableStateOf<Pair<String, Boolean>?>(null) }

    fun loadDir(targetPath: String?, external: Boolean = useExternalStorage) {
        isLoading = true
        errorMessage = null
        listingRequest = FolderListingRequest(targetPath, external)
    }

    fun retryListing() {
        if (!isLoading) loadDir(listingRequest.path, listingRequest.external)
    }

    val request = listingRequest
    LaunchedEffect(request) {
        val fallbackError = context.getString(R.string.workspace_picker_folder_read_error)
        try {
            if (request.external) {
                val result = PhoneSource.list(request.path ?: "~")
                ensureActive()
                if (listingRequest !== request) return@LaunchedEffect
                result.onSuccess { listing ->
                    currentPath = listing.path
                    parentPath = if (listing.path == listing.home) "" else listing.parent
                    directories = listing.entries
                        .filter { it.isDir }
                        .sortedBy { it.name.lowercase() }
                        .map { ProjectItem(name = it.name, path = it.path) }
                }.onFailure {
                    errorMessage = it.message ?: fallbackError
                }
            } else {
                val result = FileExplorerApi.listWorkspaceFolders(request.path, request.editorScope)
                ensureActive()
                if (listingRequest !== request) return@LaunchedEffect
                if (request.editorScope != RustPublicServices.editorConnectionScope()) {
                    errorMessage = fallbackError
                    return@LaunchedEffect
                }
                result.onSuccess { listing ->
                    currentPath = listing.path
                    parentPath = listing.parent
                    directories = listing.entries.map { ProjectItem(name = it.name, path = it.path) }
                }.onFailure { errorMessage = fallbackError }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            ensureActive()
            if (listingRequest === request) errorMessage = fallbackError
        } finally {
            if (listingRequest === request) isLoading = false
        }
    }

    DsFullScreenDialog(
        onDismissRequest = onDismiss,
        systemBarSurfaceColor = MaterialTheme.colorScheme.background
    ) {
        DsPageFrame(
            containerColor = MaterialTheme.colorScheme.background,
            header = {
                DsTopBar(
                    title = stringResource(R.string.workspace_folder_browser_dialog_browse_folders),
                    navigationIcon = DsIconKind.Close.vector,
                    navigationDescription = stringResource(R.string.accounts_ui_cancel),
                    onNavigateBack = onDismiss,
                    containerColor = MaterialTheme.colorScheme.background,
                    actions = {
                        DsIconButton(
                            icon = DsIconKind.Back.vector,
                            label = stringResource(R.string.file_details_dialog_parent_directory),
                            onClick = {
                                if (!isLoading && errorMessage == null && parentPath.isNotBlank()) {
                                    loadDir(parentPath)
                                }
                            },
                            enabled = parentPath.isNotBlank() && !isLoading && errorMessage == null,
                            tint = MaterialTheme.colorScheme.onSurface,
                            iconSize = DsRoundedIcons.toolbarSize
                        )
                        DsTopBarExpandButton(
                            expanded = showNewFolderDialog,
                            onToggle = {
                                if (showNewFolderDialog) {
                                    if (!isCreatingFolder) {
                                        showNewFolderDialog = false
                                        unconfirmedCreateParent?.let { (parent, external) -> loadDir(parent, external) }
                                    }
                                } else if (!isLoading && errorMessage == null) {
                                    newFolderName = ""
                                    showNewFolderDialog = true
                                }
                            },
                            contentDescription = stringResource(R.string.workspace_folder_browser_dialog_new_folder),
                            enabled = (!isLoading && errorMessage == null) || (showNewFolderDialog && !isCreatingFolder)
                        )
                    }
                )
            },
            footer = {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md)
                ) {
                    DsActionPair(
                        secondaryLabel = stringResource(R.string.accounts_ui_cancel),
                        primaryLabel = stringResource(R.string.workspace_folder_browser_dialog_choose_this_folder),
                        onSecondary = onDismiss,
                        onPrimary = {
                            if (!isLoading && errorMessage == null && currentPath.isNotBlank() && currentPath != "~") {
                                val folderName = File(currentPath).name.ifBlank { "Workspace" }
                                onSelectFolder(ProjectItem(name = folderName, path = currentPath))
                            }
                        },
                        primaryEnabled = !isLoading && errorMessage == null && currentPath.isNotBlank() && currentPath != "~"
                    )
                }
            }
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = AgclioDesign.spacing.lg)
            ) {
                Text(
                    text = currentPath,
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                if (isLocalMode) {
                    Spacer(modifier = Modifier.height(AgclioDesign.spacing.sm))
                    DsAdaptiveSlidingSelector(
                        options = listOf(
                            DsSegmentOption(value = false, label = stringResource(R.string.workspace_storage_internal)),
                            DsSegmentOption(value = true, label = stringResource(R.string.workspace_storage_external))
                        ),
                        selected = useExternalStorage,
                        onSelect = { external ->
                            if (external != useExternalStorage) {
                                useExternalStorage = external
                                loadDir(if (external) PhoneSource.home else defaultInternalPath, external = external)
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = stringResource(
                            if (useExternalStorage) R.string.workspace_storage_external_hint
                            else R.string.workspace_storage_internal_hint
                        ),
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                val haptic = LocalHapticFeedback.current
                val scopeHint = if (isLocalMode) {
                    stringResource(
                        if (useExternalStorage) R.string.workspace_storage_external_hint
                        else R.string.workspace_storage_internal_hint
                    )
                } else null
                val unconfirmed = unconfirmedCreateParent != null
                val created = unconfirmedSeedFolder
                val dismissNewFolder = {
                    if (!isCreatingFolder) {
                        showNewFolderDialog = false
                        unconfirmedCreateParent?.let { (parent, external) -> loadDir(parent, external) }
                    }
                }
                val confirmNewFolder = {
                    if (created != null) {
                        showNewFolderDialog = false
                        loadDir(created.first, created.second)
                    } else if (!isCreatingFolder && !unconfirmed && newFolderName.isNotBlank()) {
                        val trimmed = newFolderName.trim()
                        val parent = currentPath
                        val external = useExternalStorage
                        val target = File(parent, trimmed).absolutePath
                        val shouldSeed = createAgentsMd
                        val seedText = initialInstructions.trim().ifBlank { "# $trimmed\n\n" }
                        isCreatingFolder = true
                        scope.launch {
                            try {
                                val ok = if (external) PhoneSource.create(parent, trimmed, isDir = true).ok
                                else FileExplorerApi.createWorkspaceFolder(target, request.editorScope)
                                ensureActive()
                                if (!ok) {
                                    unconfirmedCreateParent = parent to external
                                    return@launch
                                }
                                val seedSaved = !shouldSeed || run {
                                    val agentsPath = File(target, "AGENTS.md").absolutePath
                                    if (external) withContext(Dispatchers.IO) {
                                        runCatching { File(agentsPath).writeText(seedText) }.isSuccess
                                    } else runCatching {
                                        IdeApiClient.saveFile(agentsPath, seedText, force = true)
                                    }.getOrDefault(false)
                                }
                                ensureActive()
                                if (seedSaved) {
                                    showNewFolderDialog = false
                                    loadDir(target, external)
                                } else {
                                    if (initialInstructions.isBlank()) initialInstructions = seedText
                                    unconfirmedSeedFolder = target to external
                                }
                            } finally {
                                isCreatingFolder = false
                            }
                        }
                    }
                }
                DsTopBarExpandCard(
                    expanded = showNewFolderDialog,
                    title = stringResource(R.string.workspace_folder_browser_dialog_new_folder),
                    subtitle = if (created == null) stringResource(R.string.workspace_folder_browser_dialog_create_folder_inside, currentPath) else null,
                    modifier = Modifier.padding(top = if (showNewFolderDialog) AgclioDesign.spacing.sm else 0.dp),
                    label = "workspace_folder_new_card"
                ) {
                    DsSpacedColumn(
                        verticalSpacing = AgclioDesign.spacing.sm,
                        modifier = Modifier
                            .heightIn(max = 280.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        DsTextField(
                            value = newFolderName,
                            onValueChange = { newFolderName = it },
                            placeholder = stringResource(R.string.workspace_picker_folder_name),
                            supportingText = scopeHint,
                            readOnly = isCreatingFolder || created != null,
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        if (unconfirmed) {
                            DsHintBanner(
                                text = stringResource(R.string.workspace_folder_creation_unconfirmed),
                                tone = DsStatusTone.WARNING
                            )
                        }
                        if (created != null) {
                            DsHintBanner(
                                text = stringResource(R.string.workspace_folder_instructions_save_unconfirmed),
                                tone = DsStatusTone.WARNING,
                                actionLabel = stringResource(R.string.copy_text),
                                onAction = { copyText(context, initialInstructions) }
                            )
                        }
                        if (created == null) Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                                .toggleable(
                                    value = createAgentsMd,
                                    enabled = !isCreatingFolder,
                                    role = Role.Checkbox,
                                    onValueChange = { checked ->
                                        if (!isCreatingFolder) {
                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            createAgentsMd = checked
                                        }
                                    }
                                )
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            DsCheckbox(
                                checked = createAgentsMd,
                                onCheckedChange = null,
                                modifier = Modifier.size(AgclioDesign.sizes.touchTarget)
                            )
                            Text(
                                text = stringResource(R.string.workspace_folder_create_agents_md),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        DsExpandableContent(expanded = createAgentsMd) {
                            DsTextField(
                                value = initialInstructions,
                                onValueChange = { initialInstructions = it },
                                placeholder = stringResource(R.string.workspace_folder_agents_md_placeholder),
                                readOnly = isCreatingFolder,
                                singleLine = false,
                                minLines = 3,
                                maxLines = 6,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                    DsActionPair(
                        secondaryLabel = stringResource(R.string.accounts_ui_cancel),
                        primaryLabel = stringResource(
                            if (created == null) R.string.workspace_folder_browser_dialog_create
                            else R.string.workspace_picker_open_folder
                        ),
                        onSecondary = dismissNewFolder,
                        onPrimary = confirmNewFolder,
                        secondaryEnabled = !isCreatingFolder,
                        primaryEnabled = !isCreatingFolder && !unconfirmed && (created != null || newFolderName.isNotBlank()),
                        primaryLoading = isCreatingFolder
                    )
                }

                DsHairlineDivider(modifier = Modifier.padding(vertical = AgclioDesign.spacing.sm))

                // Body: Directory listing
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                ) {
                    val browserState = when {
                        isLoading -> 0
                        errorMessage != null -> 1
                        directories.isEmpty() -> 2
                        else -> 3
                    }
                    DsMorphingContent(
                        targetState = browserState,
                        modifier = Modifier.fillMaxSize(),
                        label = "workspace_folder_browser_body"
                    ) { state ->
                        when (state) {
                            0 -> {
                                Box(
                                    modifier = Modifier.fillMaxSize(),
                                    contentAlignment = Alignment.Center
                                ) {
                                    DsLoadingRow(label = stringResource(R.string.explorer_dialogs_reading))
                                }
                            }
                            1 -> {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .padding(AgclioDesign.spacing.lg),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Text(
                                            text = errorMessage.orEmpty(),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            style = AgclioDesign.typography.rowSubtitle
                                        )
                                        Spacer(Modifier.height(AgclioDesign.spacing.sm))
                                        DsButton(
                                            text = stringResource(R.string.chat_screen_retry),
                                            onClick = ::retryListing
                                        )
                                    }
                                }
                            }
                            2 -> {
                                Box(
                                    modifier = Modifier.fillMaxSize(),
                                    contentAlignment = Alignment.Center
                                ) {
                                    DsEmptyState(
                                        icon = DsRoundedIcons.FolderOpen,
                                        title = stringResource(R.string.workspace_folder_browser_dialog_no_subfolders_found_you_can_select_this)
                                    )
                                }
                            }
                            else -> {
                                LazyColumn(
                                    modifier = Modifier.fillMaxSize(),
                                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs)
                                ) {
                                    items(directories, key = { it.path }) { dir ->
                                        DsCompactRow(
                                            title = dir.name,
                                            onClick = { if (!isLoading && errorMessage == null) loadDir(dir.path) },
                                            leading = {
                                                DsIcon(
                                                    kind = DsIconKind.Folder,
                                                    tint = DsRoundedIcons.foreground(),
                                                    size = AgclioDesign.iconSizes.lg
                                                )
                                            },
                                            modifier = Modifier.clip(RoundedCornerShape(AgclioDesign.radii.sm))
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

}
