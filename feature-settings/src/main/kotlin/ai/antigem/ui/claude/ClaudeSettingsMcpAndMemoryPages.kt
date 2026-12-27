package ai.antigem.ui.claude

import ai.antigem.ui.settings.Hint
import ai.antigem.core.resources.R
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsOptionRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSectionFooter
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.DsTopBar
import ai.antigem.ui.designsystem.DsTopBarIconButton
import ai.antigem.ui.settings.AgentCliPath
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsSection
import ai.antigem.ui.settings.SettingsSheet
import ai.antigem.ui.settings.NativeMemorySourceDialog
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonPrimitive

private fun activeProjectPath(): String? =
    ai.antigem.data.daemon.IdeDaemonManager.activeProject.value?.path?.removePrefix("file://")?.takeIf { it.isNotBlank() }

// ======================================================================== Memory

@Composable
internal fun MemoryPage(deps: ClaudeSettingsDeps) {
    val memory by deps.config.memory.collectAsStateWithLifecycle()
    val memoryError by deps.config.memoryError.collectAsStateWithLifecycle()
    val auto by deps.config.autoMemory.collectAsStateWithLifecycle()
    val settings by deps.config.settings.collectAsStateWithLifecycle()
    val settingsError by deps.config.settingsError.collectAsStateWithLifecycle()
    // the project Claude chats run in: the open project, otherwise the bridge's default workspace
    val cwd = activeProjectPath()
    val projectName = cwd?.trimEnd('/')?.substringAfterLast('/')?.ifBlank { null } ?: stringResource(R.string.claude_memory_settings_default_workspace)
    var scope by remember { mutableStateOf("user") }
    var text by remember { mutableStateOf("") }
    var openNote by remember(cwd) { mutableStateOf<String?>(null) }
    var noteToDelete by remember(cwd) { mutableStateOf<String?>(null) }
    var noteToShare by remember(cwd) { mutableStateOf<Triple<String, ai.antigem.data.agent.claude.ClaudeAutoMemoryFile, String>?>(null) }
    val storageScope = remember(cwd, auto) { ai.antigem.data.memory.MemoryBridgeClient.storageScope() }
    LaunchedEffect(cwd) { deps.config.loadMemory(scope, if (scope == "project") cwd else null) }
    LaunchedEffect(memory) { memory?.let { text = it.content } }
    LaunchedEffect(cwd) { deps.config.loadAutoMemory(cwd); deps.config.loadSettings() }

    val native = settings
    val customDirHint = (native?.get("autoMemoryDirectory") as? JsonPrimitive)
        ?.takeIf { it.isString }
        ?.let { stringResource(R.string.claude_memory_settings_custom_dir, it.content) }
    SettingsSection(
        title = stringResource(R.string.claude_memory_settings_auto_config),
        footer = customDirHint,
    ) {
        SettingsContentCard {
            val raw = native?.get("autoMemoryEnabled")
            val selected = when (raw) {
                null -> "inherit"
                JsonPrimitive(true) -> "true"
                JsonPrimitive(false) -> "false"
                else -> null
            }
            when {
                native == null -> if (settingsError != null) DsHintBanner(text = settingsError.orEmpty(), tone = DsStatusTone.DANGER)
                    else DsLoadingRow(stringResource(R.string.claude_memory_settings_reading_config))
                selected == null -> Hint(stringResource(R.string.claude_memory_settings_unknown_field_format))
                else -> DsOptionRow(
                    title = stringResource(R.string.claude_memory_settings_auto),
                    options = listOf(
                        DsSegmentOption("inherit", stringResource(R.string.claude_memory_settings_inherit_default)),
                        DsSegmentOption("true", stringResource(R.string.claude_memory_settings_enable)),
                        DsSegmentOption("false", stringResource(R.string.claude_memory_settings_disable))
                    ),
                    selected = selected,
                    onSelect = { next ->
                        deps.config.setValue(
                            "autoMemoryEnabled",
                            if (next == "inherit") null else JsonPrimitive(next == "true")
                        )
                    }
                )
            }
        }
    }

    // ---- auto memory
    SettingsSection(
        title = stringResource(R.string.claude_settings_screen_claude_s_memory, projectName),
    ) {
        val a = auto
        when {
            a == null -> SettingsContentCard { DsLoadingRow(stringResource(R.string.bridge_ui_checking)) }
            a.error != null -> DsHintBanner(text = a.error.orEmpty(), tone = DsStatusTone.DANGER)
            a.files.isEmpty() -> SettingsContentCard { Hint(stringResource(R.string.claude_settings_screen_no_notes_yet_ask_claude_to_remember)) }
            else -> {
                DsSettingsGroup(a.files.size) { idx ->
                    val f = a.files[idx]
                    val modifiedLabel = remember(f.modified) {
                        java.text.SimpleDateFormat("d MMM yyyy, HH:mm", java.util.Locale.getDefault()).format(java.util.Date(f.modified))
                    }
                    DsSettingsRow(
                        title = f.name,
                        subtitle = modifiedLabel,
                        showChevron = true,
                        onClick = { openNote = f.name },
                    )
                }
                AgentCliPath(a.dir, title = stringResource(R.string.claude_memory_settings_directory))
            }
        }
    }

    // ---- CLAUDE.md
    SettingsSection(
        title = stringResource(R.string.claude_settings_screen_instructions_claude_md),
    ) {
        SettingsContentCard {
            DsOptionRow(
                title = stringResource(R.string.claude_memory_settings_scope),
                options = listOf(
                    DsSegmentOption("user", stringResource(R.string.claude_settings_screen_all_projects)),
                    DsSegmentOption("project", projectName)
                ),
                selected = scope,
                onSelect = { next ->
                    if (next != scope) {
                        text = ""
                        deps.config.loadMemory(next, if (next == "project") cwd else null)
                        scope = next
                    }
                }
            )
            Spacer(Modifier.height(8.dp))
            val m = memory
            val memoryEditorState = Triple(scope, m == null, memoryError != null)
            DsMorphingContent(
                targetState = memoryEditorState,
                modifier = Modifier.fillMaxWidth(),
                direction = { from, to ->
                    val fromIdx = if (from.first == "user") 0 else 1
                    val toIdx = if (to.first == "user") 0 else 1
                    toIdx.compareTo(fromIdx)
                },
                label = "claude_memory_editor"
            ) { (currentScope, isNull, hasError) ->
                Column(Modifier.fillMaxWidth()) {
                    if (isNull || m == null) {
                        if (hasError) {
                            DsHintBanner(text = memoryError.orEmpty(), tone = DsStatusTone.DANGER)
                        } else {
                            DsLoadingRow(stringResource(R.string.bridge_ui_checking))
                        }
                    } else {
                        val pathLabel = if (currentScope == "user") {
                            stringResource(R.string.claude_memory_settings_user_path, m.path)
                        } else {
                            stringResource(R.string.claude_memory_settings_project_path, projectName, m.path)
                        }
                        Hint(pathLabel + if (!m.exists) stringResource(R.string.claude_memory_settings_created_on_save) else "")
                        Spacer(Modifier.height(6.dp))
                        DsTextField(
                            value = text,
                            onValueChange = { text = it },
                            placeholder = stringResource(R.string.claude_settings_screen_instructions_claude_follows_in_every_chat_prefer),
                            singleLine = false,
                            minLines = 8,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 220.dp)
                        )
                        Spacer(Modifier.height(8.dp))
                        DsButton(
                            text = stringResource(R.string.claude_providers_page_save),
                            onClick = { deps.config.saveMemory(currentScope, if (currentScope == "project") cwd else null, text) },
                            kind = DsButtonKind.PRIMARY,
                            enabled = text != m.content
                        )
                    }
                }
            }
        }
    }

    val a = auto
    if (a != null && a.error == null && noteToShare == null) {
        a.files.firstOrNull { it.name == openNote }?.let { f ->
            val canShare = cwd != null && cwd.startsWith("/") && cwd != "/" && f.content.isNotBlank() &&
                !ai.antigem.data.preferences.AuthPreferences.currentRemoteMode
            NativeMemorySourceDialog(
                title = f.name,
                sourceText = f.content,
                onDismiss = { openNote = null },
                actions = {
                    if (canShare) {
                        DsTopBarIconButton(
                            icon = DsRoundedIcons.Copy,
                            contentDescription = stringResource(R.string.claude_memory_settings_copy_public),
                            onClick = { noteToShare = Triple(a.dir, f, storageScope) },
                        )
                    }
                    DsTopBarIconButton(
                        icon = DsRoundedIcons.Delete,
                        contentDescription = stringResource(R.string.browser_screen_delete),
                        onClick = { noteToDelete = f.name },
                    )
                },
            )
        }
    }

    noteToShare?.let { (sourceDir, note, capturedScope) ->
        val origin = remember(sourceDir, note) {
            ai.antigem.data.memory.NativeMemoryOrigin.capture(
                "claude", "auto-memory", sourceDir + "/" + note.name, note.content, note.content)
        }
        val review = ai.antigem.ui.settings.rememberNativeMemoryReview(origin, cwd, note.content, capturedScope)
        SettingsSheet(
            title = stringResource(R.string.claude_memory_settings_share_native),
            onDismiss = { noteToShare = null },
            leading = {
                DsTopBarIconButton(
                    icon = DsRoundedIcons.Close,
                    contentDescription = stringResource(R.string.accounts_ui_cancel),
                    onClick = { noteToShare = null },
                )
            },
            headerActions = {
                DsTopBarIconButton(
                    icon = DsRoundedIcons.Copy,
                    contentDescription = stringResource(R.string.copy_text),
                    enabled = review.ready && cwd != null,
                    onClick = {
                        val project = cwd
                        if (project != null) deps.config.shareAutoMemory(project, sourceDir, note, capturedScope)
                        noteToShare = null
                    },
                )
            },
        ) {
            DsSectionFooter(text = stringResource(R.string.claude_memory_settings_share_native_message, note.name))
            ai.antigem.ui.settings.NativeMemoryReviewContent(review)
        }
    }

    noteToDelete?.let { name ->
        DsConfirmDialog(
            title = stringResource(R.string.claude_settings_screen_delete, name.toString()),
            message = stringResource(R.string.claude_settings_screen_claude_forgets_what_this_note_says),
            confirmLabel = stringResource(R.string.browser_screen_delete),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = {
                deps.config.deleteAutoMemory(cwd, name)
                if (openNote == name) openNote = null
                noteToDelete = null
            },
            onDismiss = { noteToDelete = null }
        )
    }
}
