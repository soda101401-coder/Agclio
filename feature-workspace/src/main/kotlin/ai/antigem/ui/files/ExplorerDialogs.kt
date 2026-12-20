package ai.antigem.ui.files

import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsInsetBlock
import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.data.files.*
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsPresetChip
import ai.antigem.ui.designsystem.DsProgress
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSheetHeader
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsSheetHeightCap
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import ai.antigem.ui.designsystem.dsTextFieldColors
import kotlinx.coroutines.launch
import ai.antigem.ui.designsystem.DsSpacedColumn

// ---------------- places ----------------

internal fun rootIcon(kind: String): ImageVector = when (kind) {
    "home" -> DsRoundedIcons.Home
    "projects" -> DsRoundedIcons.Folder
    "storage" -> DsRoundedIcons.Device
    "downloads" -> DsRoundedIcons.Download
    "documents" -> DsRoundedIcons.File
    "camera" -> DsRoundedIcons.Camera
    "pictures" -> DsRoundedIcons.Image
    "movies" -> DsRoundedIcons.Play
    "music" -> DsRoundedIcons.AudioWave
    "sdcard" -> DsRoundedIcons.SdCard
    "root" -> DsRoundedIcons.Storage
    else -> DsRoundedIcons.Folder
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlacesSheet(
    roots: List<ExplorerRoot>,
    loading: Boolean,
    failed: Boolean,
    onRetry: () -> Unit,
    projects: List<ProjectItem>,
    recent: List<String>,
    currentPath: String,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit
) {
    DsBottomSheet(
        onDismiss = onDismiss,
        skipPartiallyExpanded = true
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
            Text(stringResource(R.string.explorer_components_places), fontSize = 20.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 10.dp, bottom = 8.dp))
            DsMorphingContent(
                targetState = loading && roots.isEmpty() && projects.isEmpty() && recent.isEmpty(),
                modifier = Modifier.fillMaxWidth(),
                label = "places_sheet_content"
            ) { loadingPlaces ->
                if (loadingPlaces) {
                    DsLoadingRow(
                        label = stringResource(R.string.explorer_dialogs_loading_places),
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)
                    )
                } else {
                    LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(bottom = 16.dp)) {
                        val rec = recent.filter { r -> roots.none { it.path == r } && projects.none { it.path == r } }
                        if (failed) {
                            item(key = "places_error") {
                                DsHintBanner(
                                    text = stringResource(R.string.explorer_places_load_failed),
                                    tone = DsStatusTone.DANGER,
                                    actionLabel = stringResource(R.string.shared_tools_retry),
                                    onAction = onRetry
                                )
                            }
                        } else if (!loading && roots.isEmpty() && projects.isEmpty() && rec.isEmpty()) {
                            item(key = "places_empty") {
                                DsEmptyState(
                                    icon = DsRoundedIcons.Folder,
                                    title = stringResource(R.string.explorer_places_empty)
                                )
                            }
                        }
                        items(roots, key = { "r" + it.path }) { r ->
                            PlaceRow(rootIcon(r.kind), r.name, r.path, currentPath == r.path, r.total, r.free) { onPick(r.path) }
                        }
                        if (projects.isNotEmpty()) {
                            item { SectionLabel(stringResource(R.string.agy_cloud_ui_projects)) }
                            items(projects.take(10), key = { "p" + it.path }) { p ->
                                PlaceRow(DsRoundedIcons.Folder, p.name, p.path, currentPath == p.path) { onPick(p.path) }
                            }
                        }
                        if (rec.isNotEmpty()) {
                            item { SectionLabel(stringResource(R.string.explorer_places_recent)) }
                            items(rec, key = { "h$it" }) { p ->
                                PlaceRow(DsRoundedIcons.History, p.trimEnd('/').substringAfterLast('/').ifBlank { p }, p, currentPath == p) { onPick(p) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun PlaceRow(icon: ImageVector, name: String, path: String, active: Boolean, total: Long = 0, free: Long = 0, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(AgclioDesign.radii.md))
            .background(if (active) dsSoftSelectedFill() else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, null, tint = DsRoundedIcons.foreground(), modifier = Modifier.size(DsRoundedIcons.settingsSize))
        Spacer(Modifier.width(AgclioDesign.spacing.md))
        Column(Modifier.weight(1f)) {
            Text(name, fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (total > 0) {
                val used = (total - free).coerceAtLeast(0)
                Spacer(Modifier.height(5.dp))
                DsProgress(
                    progress = (used.toFloat() / total).coerceIn(0f, 1f),
                    tone = if (free < total / 10) DsStatusTone.DANGER else DsStatusTone.NEUTRAL
                )
                Spacer(Modifier.height(4.dp))
                Text(stringResource(R.string.explorer_dialogs_free_of, (FileKinds.formatSize(free)).toString(), (FileKinds.formatSize(total)).toString()), fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                Text(path, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
            }
        }
    }
}

// ---------------- item actions ----------------

internal data class ActionCaps(
    val ide: Boolean,
    val openFolderInIde: Boolean,
    val pickFolder: Boolean
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EntryActionsSheet(
    entry: ExplorerEntry,
    caps: ActionCaps,
    onDismiss: () -> Unit,
    onOpen: () -> Unit,
    onOpenWith: () -> Unit,
    onOpenInIde: () -> Unit,
    onOpenFolderInIde: () -> Unit,
    onShare: () -> Unit,
    onCopy: () -> Unit,
    onCut: () -> Unit,
    onCopyTo: () -> Unit,
    onMoveTo: () -> Unit,
    onRename: () -> Unit,
    onDuplicate: () -> Unit,
    onCompress: () -> Unit,
    onExtractHere: () -> Unit,
    onExtractTo: () -> Unit,
    onViewArchive: () -> Unit,
    onCopyPath: () -> Unit,
    onDetails: () -> Unit,
    onDelete: () -> Unit
) {
    DsBottomSheet(
        onDismiss = onDismiss,
        skipPartiallyExpanded = true
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 12.dp)
                .padding(bottom = 24.dp)
        ) {
            Row(Modifier.padding(horizontal = 10.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                EntryIcon(entry, 48.dp, thumbnails = true, corner = 14.dp)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(entry.name, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(
                        (if (entry.isDir) "" else entry.kind.label + "  ·  ") + entrySubtitle(entry),
                        fontSize = 12.5.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                QuickAction(if (entry.isDir) DsRoundedIcons.FolderOpen else DsRoundedIcons.External, stringResource(R.string.agclio_file_ui_open), onClick = onOpen)
                if (!entry.isDir) QuickAction(DsRoundedIcons.Share, stringResource(R.string.workspace_file_share), onClick = onShare)
                QuickAction(DsRoundedIcons.Copy, stringResource(R.string.agclio_file_ui_copy), onClick = onCopy)
                QuickAction(DsRoundedIcons.Cut, stringResource(R.string.agclio_file_ui_cut), onClick = onCut)
                QuickAction(DsRoundedIcons.Edit, stringResource(R.string.agclio_file_ui_rename), onClick = onRename)
                QuickAction(DsRoundedIcons.Delete, stringResource(R.string.agclio_file_ui_delete), tint = MaterialTheme.colorScheme.error, onClick = onDelete)
            }
            DsHairlineDivider(Modifier.padding(vertical = 8.dp))
            if (entry.isDir) {
                if (caps.openFolderInIde) SheetRow(DsRoundedIcons.Code, stringResource(R.string.explorer_dialogs_open_folder_in_ide), stringResource(R.string.agclio_file_ui_make_project), tint = MaterialTheme.colorScheme.primary, onClick = onOpenFolderInIde)
            } else {
                SheetRow(DsRoundedIcons.External, stringResource(R.string.file_link_handler_open_with), stringResource(R.string.agclio_file_ui_choose_app), onClick = onOpenWith)
                if (caps.ide) SheetRow(DsRoundedIcons.Code, stringResource(R.string.explorer_dialogs_open_in_code_editor), if (entry.kind.isTextual || entry.kind == FileKind.IMAGE) null else stringResource(R.string.agclio_file_ui_not_text), onClick = onOpenInIde)
            }
            if (!entry.isDir && FileKinds.isBrowsableArchive(entry.name)) SheetRow(DsRoundedIcons.Package, stringResource(R.string.explorer_dialogs_view_contents), onClick = onViewArchive)
            if (!entry.isDir && FileKinds.isExtractable(entry.name)) {
                SheetRow(DsRoundedIcons.Unarchive, stringResource(R.string.explorer_dialogs_extract_here), stringResource(R.string.agclio_file_ui_extract_here), onClick = onExtractHere)
                SheetRow(DsRoundedIcons.FolderOpen, stringResource(R.string.explorer_dialogs_extract_to), onClick = onExtractTo)
            }
            SheetRow(DsRoundedIcons.FolderArchive, stringResource(R.string.explorer_dialogs_compress_to_zip), onClick = onCompress)
            SheetRow(DsRoundedIcons.Copy, stringResource(R.string.explorer_dialogs_copy_to), onClick = onCopyTo)
            SheetRow(DsRoundedIcons.FolderMove, stringResource(R.string.explorer_dialogs_move_to), onClick = onMoveTo)
            SheetRow(DsRoundedIcons.Copy, stringResource(R.string.explorer_dialogs_duplicate), onClick = onDuplicate)
            SheetRow(DsRoundedIcons.Link, stringResource(R.string.explorer_dialogs_copy_path), entry.path, onClick = onCopyPath)
            SheetRow(DsRoundedIcons.About, stringResource(R.string.explorer_dialogs_details), onClick = onDetails)
        }
    }
}

// ---------------- delete ----------------

@Composable
internal fun DeleteConfirmDialog(entries: List<ExplorerEntry>, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val folders = entries.filter { it.isDir }
    val nested = folders.sumOf { it.childCount }
    val needsAck = folders.any { it.childCount > 0 } || entries.size > 5
    var ack by remember { mutableStateOf(false) }
    val title = if (entries.size == 1) stringResource(R.string.workspace_file_delete_confirm_named, entries.first().name) else stringResource(R.string.workspace_file_delete_confirm_many, entries.size)
    DsConfirmDialog(
        title = title,
        confirmLabel = stringResource(R.string.browser_screen_delete),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
        destructive = true,
        confirmEnabled = !needsAck || ack
    ) {
        if (entries.size > 1) {
            DsInsetBlock(radius = AgclioDesign.radii.md, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    entries.take(4).forEach { e ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            EntryIcon(e, 24.dp, thumbnails = false, corner = 7.dp)
                            Spacer(Modifier.width(8.dp))
                            Text(e.name, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                        }
                    }
                    if (entries.size > 4) Text(stringResource(R.string.explorer_dialogs_and_more, (entries.size - 4).toString()), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        if (folders.isNotEmpty()) {
            Text(
                if (nested > 0) stringResource(R.string.explorer_dialogs_folders_are_deleted_with_everything_inside_them, (if (nested > 1000) "1000+" else nested).toString())
                else stringResource(R.string.explorer_dialogs_empty_folders_will_be_removed),
                fontSize = 13.5.sp
            )
        }
        Text(stringResource(R.string.explorer_dialogs_this_is_permanent_deleted_files_cannot_be), fontSize = 13.5.sp, color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Medium)
        if (needsAck) {
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { ack = !ack },
                verticalAlignment = Alignment.CenterVertically
            ) {
                DsCheckbox(checked = ack, onCheckedChange = { ack = it })
                Text(stringResource(R.string.explorer_dialogs_i_understand_delete_permanently), fontSize = 13.5.sp)
            }
        }
    }
}

// ---------------- name input (new / rename / compress) ----------------

@Composable
internal fun NameDialog(
    title: String,
    icon: ImageVector,
    initial: String,
    confirmLabel: String,
    selectStem: Boolean,
    existingNames: Set<String>,
    helper: String? = null,
    onConfirm: suspend (String) -> String?,
    onDismiss: () -> Unit
) {
    val stemEnd = if (selectStem) initial.lastIndexOf('.').takeIf { it > 0 } ?: initial.length else initial.length
    var value by remember { mutableStateOf(TextFieldValue(initial, TextRange(0, stemEnd))) }
    var serverError by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val name = value.text.trim()
    val localError = when {
        name.isEmpty() -> null
        name.contains('/') -> stringResource(R.string.workspace_file_invalid_slash)
        name == "." || name == ".." -> stringResource(R.string.workspace_file_invalid_name)
        name != initial && name in existingNames -> stringResource(R.string.workspace_file_item_exists, name)
        else -> null
    }
    val error = localError ?: serverError
    fun submit() {
        if (name.isEmpty() || localError != null || busy) return
        busy = true
        scope.launch {
            serverError = onConfirm(name)
            busy = false
        }
    }
    DsConfirmDialog(
        title = title,
        confirmLabel = confirmLabel,
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        onConfirm = { submit() },
        onDismiss = onDismiss,
        confirmEnabled = name.isNotEmpty() && localError == null && !busy && (name != initial || !selectStem)
    ) {
        DsTextField(
            value = value,
            onValueChange = { value = it; serverError = null },
            isError = error != null,
            supportingText = error ?: helper,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { submit() }),
            modifier = Modifier.fillMaxWidth().focusRequester(focus)
        )
    }
}

// ---------------- create menu + new project ----------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CreateSheet(allowProject: Boolean, onFolder: () -> Unit, onFile: () -> Unit, onProject: () -> Unit, onDismiss: () -> Unit) {
    DsBottomSheet(onDismiss = onDismiss, skipPartiallyExpanded = true) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 12.dp).padding(bottom = 16.dp)) {
            Text(stringResource(R.string.workspace_folder_browser_dialog_create), fontSize = 20.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 10.dp, bottom = 8.dp))
            SheetRow(DsRoundedIcons.FolderAdd, stringResource(R.string.explorer_dialogs_folder), tint = MaterialTheme.colorScheme.primary, onClick = onFolder)
            SheetRow(DsRoundedIcons.File, stringResource(R.string.explorer_dialogs_file), stringResource(R.string.agclio_file_ui_empty_file), tint = MaterialTheme.colorScheme.primary, onClick = onFile)
            if (allowProject) SheetRow(DsRoundedIcons.Rocket, stringResource(R.string.explorer_dialogs_project_from_template), "Python、Node.js、Web、Kotlin、C++…", tint = MaterialTheme.colorScheme.primary, onClick = onProject)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NewProjectDialog(
    locationHint: String? = null,
    onCreate: suspend (name: String, template: String) -> String?,
    onDismiss: () -> Unit
) {
    var name by remember { mutableStateOf("") }
    var template by remember { mutableStateOf("python") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val templates = listOf("python" to "Python", "node" to "Node.js", "web" to "Web", "kotlin" to "Kotlin", "cpp" to "C++", "blank" to stringResource(R.string.agclio_file_ui_blank_project))
    DsBottomSheet(onDismiss = { if (!busy) onDismiss() }, skipPartiallyExpanded = true, imePadding = true, dismissible = !busy) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = AgclioDesign.spacing.xl).padding(bottom = AgclioDesign.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
        ) {
            DsSheetHeader(title = stringResource(R.string.explorer_dialogs_new_project))
            Column(modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
                DsTextField(
                    value = name,
                    onValueChange = { name = it; error = null },
                    label = stringResource(R.string.agy_cloud_ui_project_name),
                    singleLine = true,
                    isError = error != null,
                    supportingText = error ?: locationHint,
                    modifier = Modifier.fillMaxWidth()
                )
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    templates.forEach { (k, label) ->
                        DsPresetChip(label = label, selected = template == k, onClick = { template = k })
                    }
                }
            }
            DsActionPair(
                secondaryLabel = stringResource(R.string.accounts_ui_cancel),
                primaryLabel = if (busy) stringResource(R.string.explorer_dialogs_creating) else stringResource(R.string.explorer_dialogs_create_open),
                onSecondary = { if (!busy) onDismiss() },
                onPrimary = { busy = true; scope.launch { error = onCreate(name.trim(), template); busy = false } },
                secondaryEnabled = !busy, primaryEnabled = name.isNotBlank() && !busy && !name.contains('/'), primaryLoading = busy
            )
        }
    }
}

// ---------------- details ----------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DetailsSheet(entry: ExplorerEntry, onCopyPath: (String) -> Unit, onDismiss: () -> Unit, side: ExplorerSide = ExplorerSide.BRIDGE) {
    var stat by remember { mutableStateOf<ExplorerStat?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var executableError by remember(entry.path, side) { mutableStateOf<String?>(null) }
    val executableFailure = stringResource(R.string.explorer_dialogs_executable_update_failed)
    val scope = rememberCoroutineScope()
    LaunchedEffect(entry.path, reload) {
        ExplorerSource.of(side).stat(entry.path).onSuccess { stat = it }.onFailure { error = it.message }
    }
    DsBottomSheet(
        onDismiss = onDismiss,
        skipPartiallyExpanded = true
    ) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                EntryIcon(entry, 56.dp, thumbnails = true, corner = 16.dp)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(entry.name, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                    Text(entry.kind.label, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Spacer(Modifier.height(16.dp))
            val s = stat
            DetailRow(stringResource(R.string.file_details_dialog_location), entry.path.substringBeforeLast('/').ifBlank { "/" }, mono = true) { onCopyPath(entry.path) }
            val sizeState = when {
                s == null && error == null -> 0
                s == null -> 1
                s.isDir -> 2
                else -> 3
            }
            DsMorphingContent(
                targetState = sizeState,
                modifier = Modifier.fillMaxWidth(),
                label = "details_sheet_size"
            ) { state ->
                when (state) {
                    0 -> DetailRow(stringResource(R.string.file_details_dialog_size), stringResource(R.string.explorer_dialogs_calculating))
                    1 -> DetailRow(stringResource(R.string.file_details_dialog_size), error ?: "")
                    2 -> {
                        val dirStat = s ?: return@DsMorphingContent
                        Column(Modifier.fillMaxWidth()) {
                            DetailRow(stringResource(R.string.file_details_dialog_size), FileKinds.formatSize(dirStat.size) + if (dirStat.partial) stringResource(R.string.agclio_file_ui_partial_size) else "")
                            DetailRow(stringResource(R.string.explorer_dialogs_contains), stringResource(R.string.explorer_dialogs_files_folders, dirStat.files.toString(), dirStat.dirs.toString()))
                        }
                    }
                    else -> {
                        val fileStat = s ?: return@DsMorphingContent
                        DetailRow(stringResource(R.string.file_details_dialog_size), stringResource(R.string.explorer_dialogs_bytes, (FileKinds.formatSize(fileStat.size)).toString(), ("%,d".format(fileStat.size)).toString()))
                    }
                }
            }
            DetailRow(stringResource(R.string.file_link_handler_modified), formatModified(entry.modTime))
            DsExpandableContent(expanded = s != null) {
                s?.let { statInfo ->
                    if (statInfo.mime.isNotBlank()) DetailRow(stringResource(R.string.file_details_dialog_type), statInfo.mime)
                    DetailRow(stringResource(R.string.app_permissions_dialog_permissions), "${statInfo.mode}  (${statInfo.modeOctal})", mono = true)
                    DetailRow(stringResource(R.string.explorer_dialogs_access), listOfNotNull(if (statInfo.readable) stringResource(R.string.agclio_file_ui_readable) else null, if (statInfo.writable) stringResource(R.string.agclio_file_ui_writable) else null).joinToString(" · ").ifBlank { stringResource(R.string.agclio_file_ui_no_access) })
                    if (statInfo.symlinkTarget.isNotBlank()) DetailRow(stringResource(R.string.explorer_dialogs_links_to), statInfo.symlinkTarget, mono = true)
                    // the bridge's machine only (Android storage has no Unix permissions to change)
                    if (!statInfo.isDir && side == ExplorerSide.BRIDGE) {
                        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(stringResource(R.string.explorer_dialogs_executable), fontSize = 14.sp, fontWeight = FontWeight.Medium)
                                Text(stringResource(R.string.explorer_dialogs_lets_scripts_and_programs_run_chmod_x), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            DsSwitch(checked = statInfo.executable, onCheckedChange = { on ->
                                scope.launch {
                                    val result = FileExplorerApi.chmod(entry.path, if (on) "755" else "644")
                                    executableError = if (result.ok) null
                                        else result.error?.takeIf { it.isNotBlank() } ?: executableFailure
                                    if (result.ok) reload++
                                }
                            })
                        }
                        executableError?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
                    }
                }
            }
        }
    }
}

@Composable
private fun DetailRow(label: String, value: String, mono: Boolean = false, onCopy: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(vertical = 7.dp), verticalAlignment = Alignment.Top) {
        Text(label, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(104.dp))
        Text(value, fontSize = 13.5.sp, fontFamily = if (mono) FontFamily.Monospace else null, modifier = Modifier.weight(1f))
        if (onCopy != null) {
            DsIconButton(
                icon = DsRoundedIcons.Copy,
                label = stringResource(R.string.explorer_dialogs_copy_path),
                tint = MaterialTheme.colorScheme.primary,
                iconSize = 18.dp,
                onClick = onCopy
            )
        }
    }
}

// ---------------- paste conflicts ----------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ConflictDialog(names: List<String>, move: Boolean, onChoose: (ConflictPolicy) -> Unit, onDismiss: () -> Unit) {
    DsBottomSheet(onDismiss = onDismiss, skipPartiallyExpanded = true) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                if (names.size == 1) stringResource(R.string.explorer_dialogs_already_exists, (names.first()).toString()) else stringResource(R.string.explorer_dialogs_items_already_exist_here, names.size.toString()),
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            if (names.size > 1) Text(names.take(5).joinToString("\n") + if (names.size > 5) "\n…" else "", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(stringResource(if (move) R.string.workspace_file_conflict_move else R.string.workspace_file_conflict_copy), fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            DsGroupedCard {
                ChoiceButton(DsRoundedIcons.Copy, stringResource(R.string.workspace_file_keep_both), stringResource(R.string.workspace_file_rename_conflict)) { onChoose(ConflictPolicy.RENAME) }
                DsInsetDivider()
                ChoiceButton(DsRoundedIcons.Skip, stringResource(R.string.workspace_file_skip), stringResource(R.string.workspace_file_skip_conflict)) { onChoose(ConflictPolicy.SKIP) }
                DsInsetDivider()
                ChoiceButton(DsRoundedIcons.Replace, stringResource(R.string.workspace_file_replace), stringResource(R.string.workspace_file_replace_conflict), danger = true) { onChoose(ConflictPolicy.OVERWRITE) }
            }
        }
    }
}

@Composable
private fun ChoiceButton(icon: ImageVector, title: String, subtitle: String, danger: Boolean = false, onClick: () -> Unit) {
    ai.antigem.ui.designsystem.DsSettingsRow(
        title = title, subtitle = subtitle, icon = icon,
        destructive = danger, onClick = onClick
    )
}

// ---------------- archive contents ----------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ArchiveSheet(entry: ExplorerEntry, onExtractHere: () -> Unit, onExtractTo: () -> Unit, onDismiss: () -> Unit, side: ExplorerSide = ExplorerSide.BRIDGE) {
    var entries by remember(entry.path, side) { mutableStateOf<List<ArchiveEntry>?>(null) }
    var truncated by remember(entry.path, side) { mutableStateOf(false) }
    var error by remember(entry.path, side) { mutableStateOf<String?>(null) }
    val unreadable = stringResource(R.string.workspace_file_cannot_read, entry.name)
    LaunchedEffect(entry.path, side) {
        ExplorerSource.of(side).archiveEntries(entry.path).onSuccess { entries = it.first; truncated = it.second }.onFailure { error = it.message?.takeIf(String::isNotBlank) ?: unreadable }
    }
    DsBottomSheet(
        onDismiss = onDismiss,
        skipPartiallyExpanded = true
    ) {
        Column(Modifier.fillMaxWidth().dsSheetHeightCap(0.85f).padding(horizontal = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                EntryIcon(entry, 44.dp, thumbnails = false)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(entry.name, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                    entries?.let { list ->
                        Text(
                            stringResource(R.string.explorer_dialogs_files_unpacked, (list.count { !it.isDir }).toString(), (if (truncated) "+" else "").toString(), FileKinds.formatSize(list.sumOf { it.size })),
                            fontSize = 12.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            if (FileKinds.isExtractable(entry.name) &&
                (side != ExplorerSide.PHONE || entry.name.endsWith(".zip", ignoreCase = true))) {
                DsActionPair(
                    secondaryLabel = stringResource(R.string.explorer_dialogs_extract_to),
                    primaryLabel = stringResource(R.string.explorer_dialogs_extract_here),
                    onSecondary = onExtractTo,
                    onPrimary = onExtractHere
                )
            }
            Spacer(Modifier.height(8.dp))
            val archiveState = when {
                error != null -> 1
                entries == null -> 0
                else -> 2
            }
            DsMorphingContent(
                targetState = archiveState,
                modifier = Modifier.weight(1f, fill = false).fillMaxWidth(),
                label = "archive_sheet_content"
            ) { state ->
                when (state) {
                    0 -> Box(Modifier.fillMaxWidth().padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
                        DsLoadingRow(label = stringResource(R.string.explorer_dialogs_reading))
                    }
                    1 -> Box(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
                        Text(error.orEmpty(), fontSize = 13.sp, color = MaterialTheme.colorScheme.error)
                    }
                    else -> LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(bottom = 24.dp)) {
                        items(entries.orEmpty()) { a ->
                            Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                val depth = a.name.trimEnd('/').count { it == '/' }
                                Spacer(Modifier.width((depth * 12).coerceAtMost(72).dp))
                                Icon(
                                    if (a.isDir) DsRoundedIcons.Folder else fileKindIcon(FileKinds.of(a.name), a.name),
                                    null,
                                    tint = if (a.isDir) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(Modifier.width(10.dp))
                                Text(a.name.trimEnd('/').substringAfterLast('/'), fontSize = 13.5.sp, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (!a.isDir) Text(FileKinds.formatSize(a.size), fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}

// ---------------- sort & view ----------------

@Composable
internal fun ViewOptionsContent(
    settings: ExplorerSettings,
    pickingFolder: Boolean,
    onChange: ((ExplorerSettings) -> ExplorerSettings) -> Unit,
    onForgetChoices: () -> Unit,
    rememberedCount: Int,
    showTitle: Boolean = true
) {
    DsSpacedColumn(Modifier.widthIn(min = 220.dp), verticalSpacing = AgclioDesign.spacing.xs) {
        if (showTitle) {
            Text(stringResource(R.string.explorer_dialogs_sort_view),
                style = AgclioDesign.typography.rowTitle,
                modifier = Modifier.padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.sm))
        }
        Text(stringResource(R.string.explorer_dialogs_sort_by),
            style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = AgclioDesign.spacing.md))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.md),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
        ) {
            DsAdaptiveSlidingSelector(
                options = SortBy.entries.map { sort ->
                    DsSegmentOption(
                        sort,
                        stringResource(when (sort) {
                            SortBy.NAME -> R.string.browser_screen_name
                            SortBy.DATE -> R.string.workspace_file_sort_date
                            SortBy.SIZE -> R.string.agclio_explorer_size_count
                            SortBy.TYPE -> R.string.file_details_dialog_type
                        })
                    )
                },
                selected = settings.sortBy,
                onSelect = { sort -> onChange { it.copy(sortBy = sort) } },
                modifier = Modifier.fillMaxWidth(),
                style = DsSlidingSelectorStyle.HighContrast
            )
        }
        DsHairlineDivider()
        Column(Modifier.fillMaxWidth().padding(horizontal = AgclioDesign.spacing.md),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            Text(stringResource(R.string.agclio_explorer_sort_direction),
                style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
            DsAdaptiveSlidingSelector(
                options = listOf(
                    DsSegmentOption(false, stringResource(R.string.explorer_dialogs_ascending)),
                    DsSegmentOption(true, stringResource(R.string.explorer_dialogs_descending))
                ), selected = settings.descending, onSelect = { desc -> onChange { it.copy(descending = desc) } },
                modifier = Modifier.fillMaxWidth(), style = DsSlidingSelectorStyle.HighContrast
            )
            Text(stringResource(R.string.explorer_dialogs_layout),
                style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
            DsAdaptiveSlidingSelector(
                options = listOf(
                    DsSegmentOption(false, stringResource(R.string.explorer_dialogs_list)),
                    DsSegmentOption(true, stringResource(R.string.explorer_dialogs_grid))
                ), selected = settings.grid, onSelect = { grid -> onChange { it.copy(grid = grid) } },
                modifier = Modifier.fillMaxWidth(), style = DsSlidingSelectorStyle.HighContrast
            )
        }
        DsHairlineDivider()
        DsActionItem(
            text = { Text(stringResource(R.string.workspace_file_folders_first)) },
            leadingIcon = { ExplorerFolderIcon(20.dp) },
            trailingIcon = { DsCheckbox(checked = pickingFolder || settings.foldersFirst, onCheckedChange = null) },
            enabled = !pickingFolder,
            onClick = { onChange { it.copy(foldersFirst = !it.foldersFirst) } }
        )
        DsActionItem(
            text = { Text(stringResource(R.string.workspace_file_show_hidden)) },
            leadingIcon = { Icon(DsRoundedIcons.Eye, contentDescription = null) },
            trailingIcon = { DsCheckbox(checked = settings.showHidden, onCheckedChange = null) },
            onClick = { onChange { it.copy(showHidden = !it.showHidden) } }
        )
        DsActionItem(
            text = { Text(stringResource(R.string.workspace_file_thumbnails)) },
            leadingIcon = { Icon(DsRoundedIcons.Image, contentDescription = null) },
            trailingIcon = { DsCheckbox(checked = settings.thumbnails, onCheckedChange = null) },
            onClick = { onChange { it.copy(thumbnails = !it.thumbnails) } }
        )
        DsExpandableContent(expanded = rememberedCount > 0) {
            DsHairlineDivider()
            DsActionItem(text = { Text(stringResource(R.string.explorer_dialogs_forget_always_open_with_choices, rememberedCount.toString())) },
                onClick = onForgetChoices)
        }
    }
}

// ---------------- binary warning ----------------

@Composable
internal fun NotTextDialog(name: String, mime: String, onOpenAnyway: () -> Unit, onOpenElsewhere: () -> Unit, onDismiss: () -> Unit) {
    DsConfirmDialog(
        title = stringResource(R.string.explorer_dialogs_not_a_text_file),
        message = stringResource(R.string.explorer_dialogs_looks_like_the_code_editor_may_show, name.toString(), (mime.ifBlank { "binary data" }).toString()),
        confirmLabel = stringResource(R.string.explorer_dialogs_other_app),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        onConfirm = onOpenElsewhere,
        onDismiss = onDismiss
    ) {
        DsButton(
            text = stringResource(R.string.explorer_dialogs_open_anyway),
            onClick = onOpenAnyway,
            kind = DsButtonKind.TEXT,
            contentColor = MaterialTheme.colorScheme.error,
            modifier = Modifier.fillMaxWidth()
        )
    }
}
