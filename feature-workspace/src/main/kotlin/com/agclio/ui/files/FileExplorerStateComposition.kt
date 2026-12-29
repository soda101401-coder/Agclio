package com.agclio.ui.files

import com.agclio.data.daemon.IdeDaemonManager
import com.agclio.data.daemon.ProjectItem
import com.agclio.data.files.*
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun rememberFileExplorerState(
    stateKey: String,
    initialPath: String?,
    inDialog: Boolean,
    allowPhoneTab: Boolean,
    initialSide: ExplorerSide,
    allowHomeDestination: Boolean,
    showClipboard: Boolean,
    saveFileName: String?,
    onClose: () -> Unit,
    onConfirmFolder: ((String) -> Unit)?,
    onPickFile: ((ExplorerEntry) -> Unit)?,
    onPickFiles: ((List<ExplorerEntry>) -> Unit)?,
    onSave: ((folder: String, name: String, overwrite: Boolean) -> Unit)?,
    onOpenedInIde: (() -> Unit)?,
    onOpenFolderInIde: ((String) -> Unit)?,
    onProjectCreated: ((ProjectItem) -> Unit)?,
    onConfirmFolderAt: ((String, ExplorerSide) -> Unit)?
): FileExplorerState {
    val context = LocalContext.current
    remember { ExplorerPrefs.init(context); PhoneSource.init(context) }
    val scope = rememberCoroutineScope()
    val snackbar = com.agclio.ui.components.LocalSnackbarHostState.current ?: remember { SnackbarHostState() }
    val settingsState = ExplorerPrefs.settings.collectAsStateWithLifecycle()
    val projectsState = IdeDaemonManager.projects.collectAsStateWithLifecycle()

    val state = remember {
        FileExplorerState(
            stateKey = stateKey,
            context = context,
            scope = scope,
            snackbar = snackbar,
            settingsState = settingsState,
            projectsState = projectsState,
            initialPath = initialPath,
            inDialog = inDialog,
            allowPhoneTab = allowPhoneTab,
            initialSide = initialSide,
            allowHomeDestination = allowHomeDestination,
            showClipboard = showClipboard,
            saveFileName = saveFileName,
            onClose = onClose,
            onConfirmFolder = onConfirmFolder,
            onPickFile = onPickFile,
            onPickFiles = onPickFiles,
            onSave = onSave,
            onOpenedInIde = onOpenedInIde,
            onOpenFolderInIde = onOpenFolderInIde,
            onProjectCreated = onProjectCreated,
            onConfirmFolderAt = onConfirmFolderAt
        )
    }

    remember(saveFileName) {
        state.saveName = saveFileName ?: ""
        true
    }

    state.inDialog = inDialog
    state.allowPhoneTab = allowPhoneTab
    state.allowHomeDestination = allowHomeDestination
    state.showClipboard = showClipboard
    state.onClose = onClose
    state.onConfirmFolder = onConfirmFolder
    state.onPickFile = onPickFile
    state.onPickFiles = onPickFiles
    state.onSave = onSave
    state.onOpenedInIde = onOpenedInIde
    state.onOpenFolderInIde = onOpenFolderInIde
    state.onProjectCreated = onProjectCreated
    state.onConfirmFolderAt = onConfirmFolderAt

    return state
}
