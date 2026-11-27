package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsEmptyState
import androidx.compose.material.icons.outlined.Description

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.context.GlobalContext
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsChoiceRow
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsPrimaryPillButton
import ai.antigem.ui.designsystem.DsRadioButton
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.dsSoftSelectedFill

/** The row on Settings → Agents that opens [GlobalContextScreen]. */
@Composable
fun GlobalContextEntryRow(onClick: () -> Unit, modifier: Modifier = Modifier) {
    val builtInOn by GlobalContext.builtInEnabled.collectAsState()
    val entries by GlobalContext.entries.collectAsState()
    val own = entries.count { it.enabled }
    DsGroupedCard(modifier = modifier) {
        DsSettingsRow(
            title = stringResource(R.string.global_context_screen_global_context),
            subtitle = stringResource(
                R.string.global_context_screen_built_in_of_yours_on,
                (if (builtInOn) "on" else "off").toString(),
                own.toString()
            ),
            icon = Icons.Outlined.Psychology,
            showChevron = true,
            onClick = onClick
        )
    }
}

/**
 * Settings → Agents → Global context: the app's built-in context (read-only, can be turned off) and the user's own
 * entries, each sent in the first message of a chat or with every message.
 */
@Composable
fun GlobalContextScreen() {
    val builtInOn by GlobalContext.builtInEnabled.collectAsState()
    val entries by GlobalContext.entries.collectAsState()
    var showBuiltIn by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<GlobalContext.Entry?>(null) }
    val builtIn = remember { GlobalContext.builtInText() }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant

    Column(
        Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).padding(AntiGemDesign.spacing.screenHorizontal),
        verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.lg)
    ) {
        Text(stringResource(R.string.agclio_chat_global_scope),
            style = AntiGemDesign.typography.rowSubtitle, color = muted)

        DsSettingsGroup(2) { index ->
            when (index) {
                0 -> DsSettingsRow(
                    title = stringResource(R.string.global_context_screen_built_in_context),
                    subtitle = GlobalContext.runtimeDisplayName.takeIf { it.isNotBlank() },
                    trailing = { DsSwitch(builtInOn, { GlobalContext.setBuiltInEnabled(it) }) }
                )
                1 -> Column {
                    DsSettingsRow(
                        title = stringResource(R.string.agclio_chat_view_prompt),
                        icon = Icons.Outlined.Description,
                        showChevron = true,
                        onClick = { showBuiltIn = !showBuiltIn }
                    )
                    DsExpandableContent(expanded = showBuiltIn) {
                        Column(Modifier.padding(AntiGemDesign.spacing.md),
                            verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                            Text(stringResource(R.string.agclio_chat_builtin_scope), style = AntiGemDesign.typography.rowSubtitle, color = muted)
                            SelectionContainer {
                                Text(builtIn, fontFamily = FontFamily.Monospace,
                                    fontSize = 11.5.sp, lineHeight = 16.sp,
                                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(AntiGemDesign.radii.md))
                                        .background(dsSoftSelectedFill()).padding(AntiGemDesign.spacing.md))
                            }
                        }
                    }
                }
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            DsSectionHeader(stringResource(R.string.agclio_chat_custom_context), modifier = Modifier.weight(1f))
            DsButton(text = stringResource(R.string.browser_screen_add),
                onClick = { editing = GlobalContext.Entry(title = "", text = "") },
                kind = DsButtonKind.TEXT, leadingIcon = Icons.Outlined.Add)
        }
        if (entries.isEmpty()) {
            DsEmptyState(icon = Icons.Outlined.Description, title = stringResource(R.string.agclio_chat_no_context))
        } else {
            DsSettingsGroup(entries.size) { index ->
                val e = entries[index]
                DsSettingsRow(
                    title = e.title.ifBlank { stringResource(R.string.agclio_chat_untitled) },
                    subtitle = if (e.everyMessage) stringResource(R.string.agclio_chat_every_message) else stringResource(R.string.agclio_chat_first_message),
                    trailing = { DsSwitch(e.enabled, { GlobalContext.upsert(e.copy(enabled = it)) }) },
                    showChevron = true,
                    onClick = { editing = e }
                )
            }
        }
    }

    editing?.let { e ->
        EntryEditor(
            entry = e,
            isNew = entries.none { it.id == e.id },
            onSave = { GlobalContext.upsert(it); editing = null },
            onDelete = { GlobalContext.delete(e.id); editing = null },
            onDismiss = { editing = null }
        )
    }
}

@Composable
private fun EntryEditor(
    entry: GlobalContext.Entry,
    isNew: Boolean,
    onSave: (GlobalContext.Entry) -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit
) {
    var title by remember { mutableStateOf(entry.title) }
    var text by remember { mutableStateOf(entry.text) }
    var everyMessage by remember { mutableStateOf(entry.everyMessage) }
    var confirmDelete by remember { mutableStateOf(false) }
    SettingsEditor(
        title = stringResource(if (isNew) R.string.global_context_screen_new_context else R.string.global_context_screen_edit_context),
        onBack = onDismiss,
        canSave = text.isNotBlank(),
        onSave = { onSave(entry.copy(title = title.trim(), text = text.trim(), everyMessage = everyMessage)) }
    ) {
        DsTextField(
            value = title,
            onValueChange = { title = it },
            singleLine = true,
            label = stringResource(R.string.global_context_screen_title),
            placeholder = stringResource(R.string.global_context_screen_e_g_language),
            modifier = Modifier.fillMaxWidth()
        )
        DsTextField(
            value = text,
            onValueChange = { text = it },
            label = stringResource(R.string.global_context_screen_what_the_agent_should_know_or_do),
            singleLine = false,
            minLines = 5,
            maxLines = 12,
            modifier = Modifier.fillMaxWidth()
        )
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                stringResource(R.string.global_context_screen_when_to_send),
                style = MaterialTheme.typography.titleSmall
            )
            DsSettingsGroup(2) { index ->
                if (index == 0) {
                    WhenOption("每个聊天的首条消息", "大多数情况足够用。你修改后会自动再发一次。", !everyMessage) { everyMessage = false }
                } else {
                    WhenOption("每条消息", "适合那些智能体绝不能忘的规则，长聊天里也一样。每次会多花几个 token。", everyMessage) { everyMessage = true }
                }
            }
        }
        if (!isNew) {
            DsButton(
                text = stringResource(R.string.browser_screen_delete),
                onClick = { confirmDelete = true },
                kind = DsButtonKind.TEXT,
                contentColor = MaterialTheme.colorScheme.error
            )
        }
    }

    if (confirmDelete) {
        DsConfirmDialog(
            title = stringResource(R.string.run_screen_delete, (entry.title.ifBlank { "无标题" }).toString()),
            message = stringResource(R.string.global_context_screen_new_messages_will_no_longer_carry_it),
            confirmLabel = stringResource(R.string.browser_screen_delete),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = { confirmDelete = false; onDelete() },
            onDismiss = { confirmDelete = false },
            destructive = true
        )
    }
}

@Composable
private fun WhenOption(title: String, subtitle: String, selected: Boolean, onSelect: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .heightIn(min = 56.dp)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        DsRadioButton(selected = selected, onClick = null)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 14.sp)
            Text(subtitle, fontSize = 11.5.sp, lineHeight = 15.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
