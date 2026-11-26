package ai.antigem.ui.notes

import ai.antigem.theme.AppColors

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import ai.antigem.ui.components.bouncyVerticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import ai.antigem.data.notes.Note
import ai.antigem.data.notes.NoteKind
import ai.antigem.data.notes.NotesRepository
import ai.antigem.data.notes.TodoItem
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsPresetChip
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsHighContrastFill
import ai.antigem.ui.designsystem.dsOnHighContrastFill
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import kotlinx.coroutines.launch

private enum class NotesFilter(val label: String) { ALL("全部"), NOTES("笔记"), TODOS("待办") }

/**
 * Notes and to-do lists. Edits go straight to NotesRepository, so changes made by agents through notes_mcp show up here at once
 * (and the other way round). The open note stays open while the user is on another screen.
 */
@Composable
fun NotesScreen(
    isVisible: Boolean,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    LaunchedEffect(Unit) { NotesRepository.init(context) }
    val notes by NotesRepository.notes.collectAsState()
    var openId by rememberSaveable { mutableStateOf<String?>(null) }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current

    LaunchedEffect(isVisible) { if (!isVisible) focusManager.clearFocus() }

    fun deleteWithUndo(note: Note) {
        NotesRepository.delete(note.id) ?: return
        if (note.isEmpty) return
        scope.launch {
            snackbar.currentSnackbarData?.dismiss()
            val label = context.getString(if (note.kind == NoteKind.TODO) R.string.notes_screen_todo_deleted else R.string.notes_screen_note_deleted)
            if (snackbar.showSnackbar(label, actionLabel = context.getString(R.string.notes_screen_undo), duration = SnackbarDuration.Short) == SnackbarResult.ActionPerformed) {
                NotesRepository.restore(note)
            }
        }
    }

    // A new note left untouched is dropped, and blank to-do rows are tidied away
    fun closeEditor() {
        focusManager.clearFocus()
        openId?.let { id ->
            val n = NotesRepository.get(id)
            when {
                n == null -> Unit
                n.isEmpty -> NotesRepository.delete(id)
                n.items.any { it.text.isBlank() } -> NotesRepository.update(id) { it.copy(items = it.items.filter { i -> i.text.isNotBlank() }) }
            }
        }
        openId = null
    }

    fun openNew(kind: NoteKind) {
        val note = NotesRepository.create(kind)
        if (kind == NoteKind.TODO) NotesRepository.update(note.id) { it.copy(items = listOf(TodoItem())) }
        openId = note.id
    }

    // The collected list can be a frame behind a note that was just created
    val openNote = openId?.let { id -> notes.firstOrNull { it.id == id } ?: NotesRepository.get(id) }
    LaunchedEffect(openId, openNote == null) {
        if (openId != null && openNote == null) openId = null // deleted elsewhere, e.g. notes_delete
    }

    BackHandler(enabled = isVisible && openId != null) { closeEditor() }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = dsGroupedCanvasColor(),
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = { SnackbarHost(snackbar, Modifier.navigationBarsPadding().imePadding()) }
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            if (openNote != null) {
                NoteEditor(
                    note = openNote,
                    onBack = { closeEditor() },
                    onDelete = { openId = null; deleteWithUndo(openNote) }
                )
            } else {
                NotesList(
                    notes = notes,
                    onClose = onClose,
                    onOpen = { openId = it.id },
                    onNew = { openNew(it) }
                )
            }
        }
    }
}

// ---------------- list ----------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NotesList(
    notes: List<Note>,
    onClose: () -> Unit,
    onOpen: (Note) -> Unit,
    onNew: (NoteKind) -> Unit
) {
    var filter by rememberSaveable { mutableStateOf(NotesFilter.ALL) }
    val chipsBounce = ai.antigem.ui.components.rememberBouncyOverscrollEffect()
    var searching by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var showNewMenu by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val searchFocus = remember { FocusRequester() }

    val q = query.trim().lowercase()
    val shown = notes.asSequence()
        .filter {
            when (filter) {
                NotesFilter.ALL -> true
                NotesFilter.NOTES -> it.kind == NoteKind.NOTE
                NotesFilter.TODOS -> it.kind == NoteKind.TODO
            }
        }
        .filter { q.isEmpty() || it.title.lowercase().contains(q) || it.text.lowercase().contains(q) || it.items.any { i -> i.text.lowercase().contains(q) } }
        .sortedByDescending { it.updatedAt }
        .toList()
    val pinned = shown.filter { it.pinned }
    val others = shown.filterNot { it.pinned }

    Column(Modifier.fillMaxSize()) {
        Surface(color = dsGroupedCanvasColor()) {
            Column(Modifier.fillMaxWidth().statusBarsPadding()) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    DsCircleIconButton(
                        icon = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(R.string.agent_approval_panel_back),
                        onClick = { if (searching) { searching = false; query = "" } else onClose() }
                    )
                    Spacer(Modifier.width(10.dp))
                    if (searching) {
                        LaunchedEffect(Unit) { searchFocus.requestFocus() }
                        Surface(
                            shape = RoundedCornerShape(AntiGemDesign.radii.md),
                            color = dsGroupedCardColor(),
                            border = BorderStroke(AntiGemDesign.borders.hairline, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
                            modifier = Modifier.weight(1f)
                        ) {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                PlainField(
                                    value = query,
                                    onValueChange = { query = it },
                                    placeholder = stringResource(R.string.notes_screen_search_notes),
                                    textStyle = TextStyle(fontSize = 15.sp),
                                    singleLine = true,
                                    modifier = Modifier.weight(1f).focusRequester(searchFocus)
                                )
                                if (query.isNotEmpty()) {
                                    Icon(
                                        Icons.Outlined.Close,
                                        contentDescription = stringResource(R.string.notes_screen_clear_search),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp).clickable { query = "" }
                                    )
                                }
                            }
                        }
                    } else {
                        Text(
                            stringResource(R.string.notes_screen_notes),
                            style = AntiGemDesign.typography.pageTitle,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f)
                        )
                        DsCircleIconButton(
                            icon = Icons.Outlined.Search,
                            contentDescription = stringResource(R.string.browser_screen_search),
                            onClick = { searching = true }
                        )
                    }
                }
                Row(
                    Modifier.fillMaxWidth()
                        .horizontalScroll(rememberScrollState(), overscrollEffect = chipsBounce)
                        .padding(start = AntiGemDesign.spacing.screenHorizontal, end = AntiGemDesign.spacing.screenHorizontal, bottom = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    NotesFilter.entries.forEach { f ->
                        val count = when (f) {
                            NotesFilter.ALL -> notes.size
                            NotesFilter.NOTES -> notes.count { it.kind == NoteKind.NOTE }
                            NotesFilter.TODOS -> notes.count { it.kind == NoteKind.TODO }
                        }
                        DsPresetChip(
                            label = if (count > 0) "${f.label} $count" else f.label,
                            selected = filter == f,
                            onClick = { filter = f }
                        )
                    }
                }
            }
        }
        DsHairlineDivider()

        Box(Modifier.fillMaxSize()) {
            if (shown.isEmpty()) {
                EmptyState(
                    if (q.isNotEmpty()) "没有匹配「$query」的内容"
                    else when (filter) {
                        NotesFilter.TODOS -> "还没有待办清单"
                        NotesFilter.NOTES -> "还没有笔记"
                        NotesFilter.ALL -> "还没有笔记或待办清单"
                    }
                )
            } else {
                val listBounce = ai.antigem.ui.components.rememberBouncyLazyScroll(listState)
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize().then(listBounce.modifier),
                    userScrollEnabled = listBounce.userScrollEnabled,
                    overscrollEffect = listBounce.overscrollEffect,
                    contentPadding = PaddingValues(start = AntiGemDesign.spacing.screenHorizontal, end = AntiGemDesign.spacing.screenHorizontal, top = 12.dp, bottom = 96.dp),
                    verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.listItemGap)
                ) {
                    if (pinned.isNotEmpty()) {
                        item(key = "h_pinned") { SectionHeader("已置顶") }
                        items(pinned, key = { it.id }) { NoteCard(it, onClick = { onOpen(it) }) }
                        if (others.isNotEmpty()) item(key = "h_others") { SectionHeader("其他") }
                    }
                    items(others, key = { it.id }) { NoteCard(it, onClick = { onOpen(it) }) }
                }
            }

            Box(Modifier.align(Alignment.BottomEnd).navigationBarsPadding().padding(20.dp)) {
                FloatingActionButton(
                    onClick = { showNewMenu = true },
                    shape = CircleShape,
                    containerColor = dsHighContrastFill(),
                    contentColor = dsOnHighContrastFill()
                ) {
                    Icon(Icons.Outlined.Add, contentDescription = stringResource(R.string.notes_screen_new))
                }
                DropdownMenu(
                    expanded = showNewMenu,
                    onDismissRequest = { showNewMenu = false },
                    shape = RoundedCornerShape(AntiGemDesign.radii.md)
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.notes_screen_note)) },
                        leadingIcon = { Icon(Icons.Outlined.EditNote, null) },
                        onClick = { showNewMenu = false; onNew(NoteKind.NOTE) }
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.notes_screen_to_do_list)) },
                        leadingIcon = { Icon(Icons.Outlined.Checklist, null) },
                        onClick = { showNewMenu = false; onNew(NoteKind.TODO) }
                    )
                }
            }
        }
    }
}

@Composable
private fun SectionHeader(label: String) {
    DsSectionHeader(title = label, modifier = Modifier.padding(top = 4.dp))
}

@Composable
private fun EmptyState(message: String) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            Modifier
                .size(80.dp)
                .clip(RoundedCornerShape(AntiGemDesign.radii.popover))
                .background(dsSoftSelectedFill()),
            contentAlignment = Alignment.Center
        ) {
            Icon(Icons.Outlined.EditNote, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(38.dp))
        }
        Spacer(Modifier.height(14.dp))
        Text(message, style = AntiGemDesign.typography.rowTitle, color = MaterialTheme.colorScheme.onSurface)
        Spacer(Modifier.height(4.dp))
        Text(
            stringResource(R.string.notes_screen_tap_to_add_one_or_ask_an),
            style = AntiGemDesign.typography.rowSubtitle,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun NoteCard(note: Note, onClick: () -> Unit) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val isDark = isAppInDarkTheme()
    Surface(
        shape = RoundedCornerShape(AntiGemDesign.radii.cardGroup),
        color = dsGroupedCardColor(),
        border = if (isDark) BorderStroke(AntiGemDesign.borders.hairline, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)) else null,
        shadowElevation = if (isDark) 0.dp else 0.5.dp,
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(AntiGemDesign.radii.cardGroup)).clickable(onClick = onClick)
    ) {
        Column(Modifier.padding(AntiGemDesign.spacing.cardPadding), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (note.kind == NoteKind.TODO) {
                    Icon(Icons.Outlined.Checklist, null, tint = muted, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                }
                Text(
                    note.title.ifBlank { "无标题" },
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (note.title.isBlank()) muted else MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (note.pinned) Icon(Icons.Outlined.PushPin, stringResource(R.string.notes_screen_pinned), tint = AppColors.primary, modifier = Modifier.size(16.dp))
            }
            if (note.kind == NoteKind.TODO) {
                note.items.filter { it.text.isNotBlank() }.take(4).forEach { item ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            if (item.done) Icons.Outlined.CheckBox else Icons.Outlined.CheckBoxOutlineBlank,
                            null,
                            tint = if (item.done) AppColors.primary else muted,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            item.text,
                            fontSize = 13.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = if (item.done) muted else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f),
                            textDecoration = if (item.done) TextDecoration.LineThrough else null
                        )
                    }
                }
                val hidden = note.items.count { it.text.isNotBlank() } - 4
                if (hidden > 0) Text(stringResource(R.string.choice_questionnaire_card_more, hidden.toString()), fontSize = 12.sp, color = muted)
            } else if (note.text.isNotBlank()) {
                Text(note.text.trim(), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f), maxLines = 4, overflow = TextOverflow.Ellipsis)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(relativeTime(note.updatedAt), fontSize = 11.sp, color = muted.copy(alpha = 0.5f), modifier = Modifier.weight(1f))
                if (note.kind == NoteKind.TODO && note.items.isNotEmpty()) {
                    Text(
                        stringResource(R.string.notes_screen_done, note.doneCount.toString(), note.items.size.toString()),
                        fontSize = 11.sp,
                        color = if (note.doneCount == note.items.size) AppColors.primary else muted.copy(alpha = 0.5f)
                    )
                }
            }
        }
    }
}

// ---------------- editor ----------------

@Composable
private fun NoteEditor(note: Note, onBack: () -> Unit, onDelete: () -> Unit) {
    val id = note.id
    var showMenu by remember { mutableStateOf(false) }
    var pendingFocusItemId by remember(id) { mutableStateOf<String?>(null) }
    val muted = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)

    fun insertItem(at: Int) {
        val item = TodoItem()
        NotesRepository.update(id) { n -> n.copy(items = n.items.toMutableList().apply { add(at.coerceIn(0, size), item) }) }
        pendingFocusItemId = item.id
    }

    Column(Modifier.fillMaxSize().background(dsGroupedCardColor())) {
        Surface(color = dsGroupedCardColor()) {
            Row(
                Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                DsCircleIconButton(
                    icon = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = stringResource(R.string.agent_approval_panel_back),
                    onClick = onBack
                )
                Spacer(Modifier.weight(1f))
                DsCircleIconButton(
                    icon = Icons.Outlined.PushPin,
                    contentDescription = if (note.pinned) stringResource(R.string.notes_screen_unpin) else stringResource(R.string.notes_screen_pin),
                    contentColor = if (note.pinned) AppColors.primary else MaterialTheme.colorScheme.onSurface,
                    containerColor = if (note.pinned) AppColors.primary.copy(alpha = 0.14f) else dsSoftSelectedFill(),
                    onClick = { NotesRepository.update(id) { it.copy(pinned = !it.pinned) } }
                )
                Box {
                    DsCircleIconButton(
                        icon = Icons.Outlined.MoreVert,
                        contentDescription = stringResource(R.string.text_selection_more),
                        onClick = { showMenu = true }
                    )
                    DropdownMenu(
                        expanded = showMenu,
                        onDismissRequest = { showMenu = false },
                        shape = RoundedCornerShape(AntiGemDesign.radii.md)
                    ) {
                        if (note.kind == NoteKind.TODO) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.notes_screen_check_all)) },
                                leadingIcon = { Icon(Icons.Outlined.DoneAll, null) },
                                onClick = { showMenu = false; NotesRepository.update(id) { n -> n.copy(items = n.items.map { it.copy(done = true) }) } }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.notes_screen_uncheck_all)) },
                                leadingIcon = { Icon(Icons.Outlined.CheckBoxOutlineBlank, null) },
                                onClick = { showMenu = false; NotesRepository.update(id) { n -> n.copy(items = n.items.map { it.copy(done = false) }) } }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.notes_screen_clear_completed)) },
                                leadingIcon = { Icon(Icons.Outlined.ClearAll, null) },
                                enabled = note.doneCount > 0,
                                onClick = { showMenu = false; NotesRepository.update(id) { n -> n.copy(items = n.items.filterNot { it.done }) } }
                            )
                            HorizontalDivider()
                        }
                        DropdownMenuItem(
                            text = { Text(if (note.kind == NoteKind.TODO) stringResource(R.string.notes_screen_turn_into_note) else stringResource(R.string.notes_screen_turn_into_to_do_list)) },
                            leadingIcon = { Icon(if (note.kind == NoteKind.TODO) Icons.Outlined.EditNote else Icons.Outlined.Checklist, null) },
                            onClick = {
                                showMenu = false
                                NotesRepository.update(id) { n ->
                                    if (n.kind == NoteKind.TODO) {
                                        // Items become lines of text so nothing is lost
                                        val lines = n.items.filter { it.text.isNotBlank() }.joinToString("\n") { (if (it.done) "[x] " else "[ ] ") + it.text }
                                        n.copy(kind = NoteKind.NOTE, items = emptyList(), text = listOf(n.text.trimEnd(), lines).filter { it.isNotBlank() }.joinToString("\n"))
                                    } else {
                                        val lines = n.text.lines().map { it.trim() }.filter { it.isNotEmpty() }
                                        n.copy(kind = NoteKind.TODO, text = "", items = n.items + lines.map { l ->
                                            val done = l.startsWith("[x]", ignoreCase = true)
                                            TodoItem(text = l.removePrefix("[x]").removePrefix("[X]").removePrefix("[ ]").removePrefix("- ").trim(), done = done)
                                        }.ifEmpty { listOf(TodoItem()) })
                                    }
                                }
                            }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.browser_screen_delete), color = MaterialTheme.colorScheme.error) },
                            leadingIcon = { Icon(Icons.Outlined.Delete, null, tint = MaterialTheme.colorScheme.error) },
                            onClick = { showMenu = false; onDelete() }
                        )
                    }
                }
            }
        }

        Column(
            Modifier
                .fillMaxSize()
                .bouncyVerticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp)
        ) {
            SyncedField(
                key = id,
                remoteValue = note.title,
                currentRemote = { NotesRepository.get(id)?.title },
                onValueChange = { v -> NotesRepository.update(id) { it.copy(title = v) } },
                placeholder = stringResource(R.string.notes_screen_title_placeholder),
                textStyle = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.SemiBold),
                singleLine = true,
                imeAction = ImeAction.Next,
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)
            )

            if (note.kind == NoteKind.NOTE || note.text.isNotEmpty()) {
                SyncedField(
                    key = id,
                    remoteValue = note.text,
                    currentRemote = { NotesRepository.get(id)?.text },
                    onValueChange = { v -> NotesRepository.update(id) { it.copy(text = v) } },
                    placeholder = if (note.kind == NoteKind.TODO) stringResource(R.string.notes_screen_details_placeholder) else stringResource(R.string.notes_screen_note_placeholder),
                    textStyle = TextStyle(fontSize = 16.sp, lineHeight = 24.sp),
                    modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)
                )
            }

            if (note.kind == NoteKind.TODO) {
                Spacer(Modifier.height(4.dp))
                note.items.forEachIndexed { index, item ->
                    key(item.id) {
                        TodoRow(
                            noteId = id,
                            item = item,
                            requestFocus = pendingFocusItemId == item.id,
                            onFocused = { pendingFocusItemId = null },
                            onNext = { insertItem(index + 1) },
                            onRemove = { NotesRepository.update(id) { n -> n.copy(items = n.items.filterNot { it.id == item.id }) } }
                        )
                    }
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { insertItem(note.items.size) }
                        .padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Outlined.Add, null, tint = muted, modifier = Modifier.padding(horizontal = 12.dp).size(20.dp))
                    Text(stringResource(R.string.notes_screen_add_item), fontSize = 15.sp, color = muted)
                }
                if (note.items.isNotEmpty()) {
                    Text(stringResource(R.string.notes_screen_of_done, note.doneCount.toString(), note.items.size.toString()), fontSize = 12.sp, color = muted.copy(alpha = 0.6f), modifier = Modifier.padding(top = 4.dp))
                }
            }

            Spacer(Modifier.height(16.dp))
            Text(stringResource(R.string.notes_screen_edited, (relativeTime(note.updatedAt)).toString()), fontSize = 11.sp, color = muted.copy(alpha = 0.5f))
        }
    }
}

@Composable
private fun TodoRow(
    noteId: String,
    item: TodoItem,
    requestFocus: Boolean,
    onFocused: () -> Unit,
    onNext: () -> Unit,
    onRemove: () -> Unit
) {
    val focusRequester = remember { FocusRequester() }
    val muted = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
    LaunchedEffect(requestFocus) {
        if (requestFocus) {
            runCatching { focusRequester.requestFocus() }
            onFocused()
        }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(
            checked = item.done,
            onCheckedChange = { checked ->
                NotesRepository.update(noteId) { n -> n.copy(items = n.items.map { if (it.id == item.id) it.copy(done = checked) else it }) }
            },
            colors = CheckboxDefaults.colors(checkedColor = AppColors.primary)
        )
        SyncedField(
            key = item.id,
            remoteValue = item.text,
            currentRemote = { NotesRepository.get(noteId)?.items?.firstOrNull { it.id == item.id }?.text },
            onValueChange = { v ->
                NotesRepository.update(noteId) { n -> n.copy(items = n.items.map { if (it.id == item.id) it.copy(text = v) else it }) }
            },
            placeholder = stringResource(R.string.notes_screen_list_item_placeholder),
            textStyle = TextStyle(
                fontSize = 16.sp,
                textDecoration = if (item.done) TextDecoration.LineThrough else null
            ),
            textAlpha = if (item.done) 0.5f else 1f,
            singleLine = true,
            imeAction = ImeAction.Next,
            onImeAction = onNext,
            modifier = Modifier.weight(1f).focusRequester(focusRequester)
        )
        IconButton(onClick = onRemove, modifier = Modifier.size(36.dp)) {
            Icon(Icons.Outlined.Close, contentDescription = stringResource(R.string.notes_screen_remove_item), tint = muted, modifier = Modifier.size(18.dp))
        }
    }
}

/**
 * Text field that writes every change to the repository but keeps its own text, so typing is never reset by the collected
 * StateFlow lagging a frame behind. It only takes [remoteValue] when the repository really holds something else (an agent edit).
 */
@Composable
private fun SyncedField(
    key: String,
    remoteValue: String,
    currentRemote: () -> String?,
    onValueChange: (String) -> Unit,
    placeholder: String,
    textStyle: TextStyle,
    modifier: Modifier = Modifier,
    textAlpha: Float = 1f,
    singleLine: Boolean = false,
    imeAction: ImeAction = ImeAction.Default,
    onImeAction: (() -> Unit)? = null
) {
    var text by remember(key) { mutableStateOf(remoteValue) }
    LaunchedEffect(key, remoteValue) {
        val latest = currentRemote()
        if (latest != null && latest != text) text = latest
    }
    PlainField(
        value = text,
        onValueChange = { text = it; onValueChange(it) },
        placeholder = placeholder,
        textStyle = textStyle,
        textAlpha = textAlpha,
        singleLine = singleLine,
        imeAction = imeAction,
        onImeAction = onImeAction,
        modifier = modifier
    )
}

@Composable
private fun PlainField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    textStyle: TextStyle,
    modifier: Modifier = Modifier,
    textAlpha: Float = 1f,
    singleLine: Boolean = false,
    imeAction: ImeAction = ImeAction.Default,
    onImeAction: (() -> Unit)? = null
) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        textStyle = textStyle.copy(color = onSurface.copy(alpha = textAlpha)),
        cursorBrush = SolidColor(AppColors.primary),
        singleLine = singleLine,
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = imeAction),
        keyboardActions = KeyboardActions(onNext = { onImeAction?.invoke() ?: defaultKeyboardAction(ImeAction.Next) }),
        modifier = modifier,
        decorationBox = { inner ->
            Box {
                if (value.isEmpty()) Text(placeholder, style = textStyle.copy(color = onSurface.copy(alpha = 0.35f), textDecoration = null))
                inner()
            }
        }
    )
}

private fun relativeTime(millis: Long): String {
    val now = System.currentTimeMillis()
    if (now - millis < DateUtils.MINUTE_IN_MILLIS) return "刚刚"
    return DateUtils.getRelativeTimeSpanString(millis, now, DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE).toString()
}
