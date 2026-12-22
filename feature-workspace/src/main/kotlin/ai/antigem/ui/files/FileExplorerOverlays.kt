package ai.antigem.ui.files

import ai.antigem.core.resources.R
import ai.antigem.data.daemon.IdeApiClient
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.data.files.*
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.ui.components.MarkdownDocViewerModal
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsRoundedIcons
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

@Composable
internal fun FileExplorerOverlays(
    state: FileExplorerState,
    folderName: String
) {
    val context = state.context
    val existingNames by remember(state) {
        derivedStateOf { state.entries.map { it.name }.toSet() }
    }

    state.gitWorkbenchTarget?.let { target ->
        fun isCurrent(): Boolean =
            state.gitWorkbenchTarget === target && state.currentGitTarget()?.let(target::matches) == true

        fun close() {
            if (state.gitWorkbenchTarget === target) state.gitWorkbenchTarget = null
        }

        val auth = remember(context) { AuthPreferences.getInstance(context) }
        LaunchedEffect(state, target, state.path, state.side) {
            merge(
                RuntimeEnvironments.observeCurrent(context).map { Unit },
                auth.observeRemoteMode().map { Unit },
                auth.agyBridgeHttpUrl.map { Unit },
                auth.agyHubUrl.map { Unit },
            ).collect { if (!isCurrent()) close() }
        }

        key(target) {
            ai.antigem.ui.git.GitWorkbenchSheet(
                workspacePath = target.path,
                isTargetCurrent = ::isCurrent,
                boundRuntime = target.runtime,
                onSelectWorkspace = { path, _ ->
                    if (!isCurrent()) false else {
                        close()
                        state.go(path)
                        true
                    }
                },
                onDismiss = ::close,
            )
        }
    }

    if (state.placesOpen) {
        val places = rememberExplorerPlaces(state)
        PlacesSheet(
            roots = if (state.inDialog && !state.allowHomeDestination) places.roots.filter { it.kind !in setOf("guest-home", "termux-home") } else places.roots,
            loading = places.loading,
            failed = places.failed,
            onRetry = places.retry,
            projects = state.projects,
            recent = ExplorerPrefs.recentFolders().filterNot {
                state.inDialog && !state.allowHomeDestination &&
                    (it.startsWith("/@agclio-guest/") || ai.antigem.data.local.RustPublicServices.isReadOnlyTermuxPath(it))
            },
            currentPath = state.path,
            onPick = { state.placesOpen = false; state.go(it) },
            onDismiss = { state.placesOpen = false }
        )
    }

    if (state.createOpen) {
        CreateSheet(
            allowProject = state.onProjectCreated != null && state.side == ExplorerSide.BRIDGE,
            onFolder = { state.createOpen = false; state.newIsDir = true },
            onFile = { state.createOpen = false; state.newIsDir = false },
            onProject = { state.newProjectOpen = true },
            onDismiss = { state.createOpen = false }
        )
    }

    state.newIsDir?.let { isDir ->
        NameDialog(
            title = if (isDir) stringResource(R.string.workspace_file_new_folder) else stringResource(R.string.workspace_file_new_file),
            icon = if (isDir) DsRoundedIcons.FolderAdd else DsRoundedIcons.Add,
            initial = "",
            confirmLabel = stringResource(R.string.workspace_file_create),
            selectStem = false,
            existingNames = existingNames,
            helper = if (isDir) {
                val scopeHint = localStorageHint(context, state.side)
                if (scopeHint != null) stringResource(R.string.workspace_file_created_in_folder_scoped, folderName, scopeHint)
                else stringResource(R.string.workspace_file_created_in_folder, folderName)
            } else stringResource(R.string.workspace_file_needs_extension),
            onConfirm = { name ->
                val r = if (state.checkListing()) state.src().create(state.path, name, isDir) else FsResult(false, error = "目录已切换")
                if (r.ok) {
                    state.newIsDir = null
                    state.reload()
                    if (isDir) {
                        state.snack(context.getString(R.string.workspace_file_folder_created, name))
                    } else if (state.ideAvailable && state.onSave == null && state.onPickFile == null) {
                        state.scope.launch {
                            val res = state.snackbar.showSnackbar(context.getString(R.string.workspace_file_created, name), actionLabel = context.getString(R.string.workspace_file_snackbar_edit), withDismissAction = true)
                            if (res == SnackbarResult.ActionPerformed) state.openInIde(ExplorerEntry(name, r.path ?: "${state.path}/$name", false))
                        }
                    } else state.snack(context.getString(R.string.workspace_file_created, name))
                    null
                } else r.error
            },
            onDismiss = { state.newIsDir = null }
        )
    }

    val onProjectCreated = state.onProjectCreated
    if (state.newProjectOpen && !state.isProjectsPage && onProjectCreated != null) {
        NewProjectDialog(
            locationHint = localStorageHint(context, state.side),
            onCreate = { name, template ->
                val created = IdeApiClient.createProject(name = name, template = template, path = state.path)
                if (created != null) {
                    state.newProjectOpen = false
                    state.createOpen = false
                    onProjectCreated(created)
                    null
                } else context.getString(R.string.workspace_file_create_project_failed)
            },
            onDismiss = { state.newProjectOpen = false }
        )
    }

    state.actionsFor?.let { e ->
        val close = { state.actionsFor = null }
        EntryActionsSheet(
            entry = e,
            caps = ActionCaps(ide = state.ideAvailable, openFolderInIde = state.onOpenFolderInIde != null && state.side == ExplorerSide.BRIDGE, pickFolder = state.onConfirmFolder != null),
            onDismiss = close,
            onOpen = { close(); state.openEntry(e) },
            onOpenWith = { state.openWithFor = e },
            onOpenInIde = { close(); state.openInIde(e) },
            onOpenFolderInIde = { close(); state.onOpenFolderInIde?.invoke(e.path) },
            onShare = { close(); state.shareEntries(listOf(e)) },
            onCopy = { close(); ExplorerClipboard.set(listOf(e), move = false, state.side); state.snack(if (state.phoneTab) context.getString(R.string.workspace_file_copied_tabs) else context.getString(R.string.workspace_file_copied)) },
            onCut = { close(); ExplorerClipboard.set(listOf(e), move = true, state.side); state.snack(if (state.phoneTab) context.getString(R.string.workspace_file_cut_tabs) else context.getString(R.string.workspace_file_cut)) },
            onCopyTo = { close(); state.destRequest = DestRequest(DestOp.COPY, listOf(e), state.side) },
            onMoveTo = { close(); state.destRequest = DestRequest(DestOp.MOVE, listOf(e), state.side) },
            onRename = { close(); state.renameTarget = e },
            onDuplicate = { close(); state.transfer(listOf(e), parentOf(e.path), move = false, policy = ConflictPolicy.RENAME) },
            onCompress = { close(); state.compressTargets = listOf(e) },
            onExtractHere = { close(); state.extract(e, null) },
            onExtractTo = { close(); state.destRequest = DestRequest(DestOp.EXTRACT, listOf(e), state.side) },
            onViewArchive = { state.archiveFor = e },
            onCopyPath = { close(); copyText(context, e.path); state.snack(context.getString(R.string.workspace_file_path_copied)) },
            onDetails = { state.detailsFor = e },
            onDelete = { close(); state.deleteTargets = listOf(e) }
        )
    }

    state.imageView?.let { (uri, name) ->
        ai.antigem.ui.components.FullScreenImageDialog(imageUrl = uri, title = name, onDismiss = { state.imageView = null })
    }

    state.nativePreview?.let { NativeArtifactPreviewDialog(it, onDismiss = { state.nativePreview = null }) }

    state.openWithFor?.let { e ->
        OpenWithSheet(
            entry = e,
            ideAvailable = state.ideAvailable,
            nativeDocumentPreview = true,
            onChoose = { choice, rememberIt ->
                state.openWithFor = null
                state.actionsFor = null
                if (rememberIt) {
                    ExplorerPrefs.rememberChoice(FileKinds.extOf(e.name), choice)
                    state.snack(".${FileKinds.extOf(e.name)} 文件现在用「${choice.label}」打开。可在「排序与视图」里修改。")
                }
                state.perform(e, choice)
            },
            onDismiss = { state.openWithFor = null }
        )
    }

    state.deleteTargets?.let { targets ->
        DeleteConfirmDialog(
            entries = targets,
            onDismiss = { state.deleteTargets = null },
            onConfirm = {
                state.deleteTargets = null
                val noun = if (targets.size == 1) "「${targets.first().name}」" else context.getString(R.string.workspace_file_items, targets.size)
                state.runOp(context.getString(R.string.workspace_file_delete_progress, noun), { state.src().delete(targets.map { it.path }) }) { r ->
                    // Do not discard tabs or clipboard entries for a failed deletion.
                    val deleted = if (r.ok) targets else targets.filter { it.path in r.completedPaths }
                    val gone = IdeDaemonManager.openTabs.value.map { it.path }
                        .filter { tab -> deleted.any { t -> tab == t.path || (t.isDir && tab.startsWith(t.path.trimEnd('/') + "/")) } }
                    gone.forEach { IdeDaemonManager.closeTab(it) }
                    ExplorerClipboard.entries.removeAll { c -> deleted.any { c.path == it.path || c.path.startsWith(it.path + "/") } }
                    if (r.ok) state.snack(context.getString(R.string.workspace_file_deleted, noun))
                    else if (r.count > 0) state.snack(context.getString(R.string.workspace_file_delete_partial, r.count, r.failed, r.error))
                }
            }
        )
    }

    state.renameTarget?.let { e ->
        NameDialog(
            title = stringResource(R.string.workspace_file_rename),
            icon = DsRoundedIcons.Edit,
            initial = e.name,
            confirmLabel = stringResource(R.string.workspace_file_rename),
            selectStem = !e.isDir,
            existingNames = existingNames,
            onConfirm = { name ->
                if (name == e.name) { state.renameTarget = null; null } else {
                    val r = if (state.checkListing()) state.src().rename(e.path, name) else FsResult(false, error = "目录已切换")
                    if (r.ok) {
                        state.renameTarget = null
                        val newPath = r.path ?: "${parentOf(e.path)}/$name"
                        IdeDaemonManager.renameTab(e.path, newPath, name)
                        state.reload()
                        state.snack(context.getString(R.string.workspace_file_renamed, name))
                        null
                    } else r.error
                }
            },
            onDismiss = { state.renameTarget = null }
        )
    }

    state.compressTargets?.let { targets ->
        val suggested = if (targets.size == 1) targets.first().name.substringBeforeLast('.').ifBlank { targets.first().name } + ".zip" else "$folderName.zip"
        NameDialog(
            title = if (targets.size == 1) stringResource(R.string.workspace_file_compress_one, targets.first().name) else stringResource(R.string.workspace_file_compress_multiple, targets.size),
            icon = DsRoundedIcons.FolderArchive,
            initial = suggested,
            confirmLabel = stringResource(R.string.workspace_file_compress),
            selectStem = true,
            existingNames = emptySet(),
            helper = stringResource(R.string.workspace_file_archive_saved_location, folderName),
            onConfirm = { name ->
                state.compressTargets = null
                val source = state.src()
                val destination = "${state.path}/$name"
                val streaming = state.rustFileProgress(state.side)
                state.runOp(context.getString(R.string.workspace_file_compressing), {
                    if (streaming) FileExplorerApi.compress(targets.map { it.path }, destination, state.fileProgress())
                    else source.compress(targets.map { it.path }, destination)
                }, cancelable = streaming) { r ->
                    if (r.ok) state.snack(context.getString(R.string.workspace_file_archive_created, r.path?.substringAfterLast('/') ?: name, r.count))
                }
                null
            },
            onDismiss = { state.compressTargets = null }
        )
    }

    state.detailsFor?.let { e ->
        DetailsSheet(entry = e, onCopyPath = { copyText(context, it); state.snack(context.getString(R.string.workspace_file_path_copied)) }, onDismiss = { state.detailsFor = null }, side = state.side)
    }

    state.archiveFor?.let { e ->
        ArchiveSheet(
            entry = e,
            onExtractHere = { state.archiveFor = null; state.actionsFor = null; state.extract(e, null) },
            onExtractTo = { state.archiveFor = null; state.actionsFor = null; state.destRequest = DestRequest(DestOp.EXTRACT, listOf(e), state.side) },
            onDismiss = { state.archiveFor = null },
            side = state.side
        )
    }

    state.conflict?.let { c ->
        ConflictDialog(names = c.names, move = c.move, onChoose = c.run, onDismiss = { state.conflict = null })
    }

    state.notText?.let { (e, mime) ->
        NotTextDialog(
            name = e.name, mime = mime,
            onOpenAnyway = { state.notText = null; state.openInIde(e, force = true) },
            onOpenElsewhere = { state.notText = null; state.openExternal(e) },
            onDismiss = { state.notText = null }
        )
    }

    state.markdownDoc?.let { (docPath, content) ->
        MarkdownDocViewerModal(
            filePath = docPath,
            content = content,
            onDismiss = { state.markdownDoc = null },
            onOpenInIde = { p ->
                state.markdownDoc = null
                if (state.ideAvailable) state.openInIde(ExplorerEntry(p.substringAfterLast('/'), p, false, size = content.length.toLong()))
            }
        )
    }

    state.confirmOverwrite?.let { name ->
        DsConfirmDialog(
            title = stringResource(R.string.file_explorer_replace, name.toString()),
            message = stringResource(R.string.file_explorer_a_file_with_this_name_already_exists, folderName.toString()),
            confirmLabel = stringResource(R.string.file_explorer_replace_2),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = { state.confirmOverwrite = null; if (state.checkListing()) state.onSave?.invoke(state.path, name) },
            onDismiss = { state.confirmOverwrite = null }
        )
    }

    state.destRequest?.let { req ->
        val n = req.entries.size
        val noun = if (n == 1) "\"${req.entries.first().name}\"" else context.getString(R.string.workspace_file_items, n)
        FileExplorerDialog(
            stateKey = "destination",
            initialPath = state.path,
            allowHomeDestination = req.side == ExplorerSide.BRIDGE && (
                req.op != DestOp.EXTRACT || req.entries.all {
                    it.path.startsWith("/@agclio-guest/") || ai.antigem.data.local.RustPublicServices.isReadOnlyTermuxPath(it.path)
                }
            ),
            // copy / move: the other tab is a destination too
            allowPhoneTab = state.phoneTab,
            initialSide = req.side,
            title = when (req.op) {
                DestOp.COPY -> stringResource(R.string.workspace_file_destination_copy, noun)
                DestOp.MOVE -> stringResource(R.string.workspace_file_destination_move, noun)
                DestOp.EXTRACT -> stringResource(R.string.workspace_file_destination_extract, noun)
            },
            confirmLabel = when (req.op) {
                DestOp.COPY -> stringResource(R.string.workspace_file_copy_here)
                DestOp.MOVE -> stringResource(R.string.workspace_file_move_here)
                DestOp.EXTRACT -> stringResource(R.string.workspace_file_extract_here)
            },
            showClipboard = false,
            onConfirmFolder = {},
            onConfirmFolderAt = { dest, destSide ->
                state.destRequest = null
                if (!state.checkListing() || (req.side == ExplorerSide.BRIDGE &&
                    (req.connection != ai.antigem.data.local.RustPublicServices.editorConnectionScope() ||
                    req.marker != ai.antigem.data.local.RustPublicServices.homeMutationMarker(req.entries.map { it.path })))) {
                    state.snack("源文件所属环境已切换，请重新选择。")
                } else if (req.op == DestOp.EXTRACT && destSide != req.side) {
                    state.snack("解压目标必须与压缩包位于同一设备。")
                } else when (req.op) {
                    DestOp.COPY -> state.transfer(req.entries, dest, move = false, policy = null, from = req.side, to = destSide)
                    DestOp.MOVE -> state.transfer(req.entries, dest, move = true, policy = null, from = req.side, to = destSide)
                    DestOp.EXTRACT -> state.extract(req.entries.first(), dest)
                }
            },
            onDismiss = { state.destRequest = null }
        )
    }
}
