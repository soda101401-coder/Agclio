package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.DsRoundedIcons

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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ai.antigem.data.context.GlobalContext
import ai.antigem.data.memory.NativeGlobalContextPublisher
import ai.antigem.data.memory.NativeGlobalContextTarget
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.launch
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
            icon = DsRoundedIcons.Context,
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
    var nativePage by remember { mutableStateOf(false) }
    if (nativePage) {
        NativeGlobalContextPage(onBack = { nativePage = false })
        return
    }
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
                        icon = DsRoundedIcons.File,
                        showChevron = true,
                        onClick = { showBuiltIn = !showBuiltIn }
                    )
                    DsExpandableContent(expanded = showBuiltIn) {
                        Column(Modifier.padding(AntiGemDesign.spacing.md),
                            verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                            Text(stringResource(R.string.agclio_chat_builtin_scope), style = AntiGemDesign.typography.rowSubtitle, color = muted)
                            SelectionContainer {
                                Text(builtIn, style = AntiGemDesign.typography.codeBlock,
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
                kind = DsButtonKind.TEXT, leadingIcon = DsRoundedIcons.Add)
        }
        if (entries.isEmpty()) {
            DsEmptyState(icon = DsRoundedIcons.Context, title = stringResource(R.string.agclio_chat_no_context))
        } else {
            DsSettingsGroup(entries.size) { index ->
                val e = entries[index]
                DsSettingsRow(
                    title = e.title.ifBlank { stringResource(R.string.agclio_chat_untitled) },
                    subtitle = if (e.nativeOnly) "原生文件 · 不拼接消息" else if (e.everyMessage) stringResource(R.string.agclio_chat_every_message) else stringResource(R.string.agclio_chat_first_message),
                    trailing = { DsSwitch(e.enabled, { GlobalContext.upsert(e.copy(enabled = it)) }) },
                    showChevron = true,
                    onClick = { editing = e }
                )
            }
        }
        DsSettingsGroup(1) {
            DsSettingsRow(title = "原生全局指令同步",
                subtitle = "预览、发布及撤销各 CLI 用户级指令",
                icon = DsRoundedIcons.Context, showChevron = true,
                onClick = { nativePage = true })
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
    var nativeOnly by remember { mutableStateOf(entry.nativeOnly) }
    var confirmDelete by remember { mutableStateOf(false) }
    SettingsEditor(
        title = stringResource(if (isNew) R.string.global_context_screen_new_context else R.string.global_context_screen_edit_context),
        onBack = onDismiss,
        canSave = text.isNotBlank(),
        onSave = { onSave(entry.copy(title = title.trim(), text = text.trim(), everyMessage = everyMessage && !nativeOnly, nativeOnly = nativeOnly)) }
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
        Column(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
            Text(stringResource(R.string.global_context_screen_when_to_send), style = MaterialTheme.typography.titleSmall)
            if (isNew || !entry.nativeOnly) {
                val options = listOf("first" to stringResource(R.string.agclio_context_first),
                    "every" to stringResource(R.string.agclio_context_every)) +
                    if (isNew) listOf("native" to "原生文件") else emptyList()
                SettingsSegments(options, if (nativeOnly) "native" else if (everyMessage) "every" else "first",
                    { nativeOnly = it == "native"; everyMessage = it == "every" })
            }
            Text(if (nativeOnly) "只通过用户确认后发布到原生文件，不拼接到聊天消息。修改、停用或删除后需重新同步所有已发布的目标。"
                else stringResource(if (everyMessage) R.string.agclio_context_every_desc else R.string.agclio_context_first_desc),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
            message = if (entry.nativeOnly) "删除应用条目不会自动修改已发布的原生文件；请重新同步或撤销对应 CLI 的管理区块。" else stringResource(R.string.global_context_screen_new_messages_will_no_longer_carry_it),
            confirmLabel = stringResource(R.string.browser_screen_delete),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = { confirmDelete = false; onDelete() },
            onDismiss = { confirmDelete = false },
            destructive = true
        )
    }
}


@Composable
private fun NativeGlobalContextPage(onBack: () -> Unit) {
    val context = LocalContext.current
    val publisher = remember(context) { NativeGlobalContextPublisher(context) }
    val scope = rememberCoroutineScope()
    val entries by GlobalContext.entries.collectAsState()
    val runtime by remember(context) { ai.antigem.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsState(initial = ai.antigem.data.local.RuntimeEnvironments.current(context))
    var target by remember(runtime.id) { mutableStateOf(NativeGlobalContextTarget.CODEX) }
    var preview by remember(runtime.id, target) { mutableStateOf<NativeGlobalContextPublisher.Preview?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember(runtime.id, target) { mutableStateOf<String?>(null) }
    var confirm by remember(runtime.id, target) { mutableStateOf(false) }
    fun inspect(remove: Boolean) {
        busy = true
        preview = null
        message = null
        scope.launch {
            try { preview = publisher.preview(target, remove) }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) { message = failure.message ?: "读取失败。" }
            finally { busy = false }
        }
    }
    Column(Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).padding(AntiGemDesign.spacing.screenHorizontal),
        verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.lg)) {
        DsSettingsGroup(1) {
            DsSettingsRow(title = "返回全局上下文", enabled = !busy, onClick = onBack)
        }
        ai.antigem.ui.designsystem.DsHintBanner(text = "仅同步标记为原生文件的启用指令，当前 ${entries.count { it.nativeOnly && it.enabled && it.text.isNotBlank() }} 条。不包含应用内置提示、每轮指令或历史。原生文件可被同一运行环境的其他 CLI 使用，不能视为账户隔离。")
        ai.antigem.ui.designsystem.DsHintBanner(text = "此处管理默认用户级路径；自定义配置、CLI 启动参数及真实加载状态以原生客户端为准。每个目标独立发布；停用、修改、删除指令后请重新同步已发布目标。")
        SettingsSegments(NativeGlobalContextTarget.entries.map { it to it.label }, target,
            { if (!busy) target = it })
        DsButton(text = "预览同步", enabled = !busy, onClick = { inspect(false) })
        DsButton(text = "预览撤销此目标", kind = DsButtonKind.TEXT, enabled = !busy, onClick = { inspect(true) })
        preview?.let { p ->
            Text(p.snapshot.path, style = AntiGemDesign.typography.codeBlock)
            Text("当前管理区块", style = AntiGemDesign.typography.rowTitle)
            SelectionContainer { Text(p.before ?: "无", style = AntiGemDesign.typography.codeBlock) }
            Text("同步后管理区块", style = AntiGemDesign.typography.rowTitle)
            SelectionContainer { Text(p.after ?: "无", style = AntiGemDesign.typography.codeBlock) }
            DsButton(text = "确认写入", enabled = !busy && p.changed, onClick = { confirm = true })
            if (!p.changed) Text("受管内容已一致，无需写入。")
        }
        if (busy) ai.antigem.ui.designsystem.DsLoadingRow("正在核对原生指令…")
        message?.let { ai.antigem.ui.designsystem.DsHintBanner(text = it) }
    }
    if (confirm) DsConfirmDialog(title = "同步原生全局指令",
        message = "仅替换目标文件中的 Agclio 管理区块，保留其他用户指令。原生 CLI 可能需要重新启动或新建会话才能生效。",
        confirmLabel = "写入", dismissLabel = "取消", onDismiss = { confirm = false },
        onConfirm = {
            confirm = false
            val p = preview
            if (p != null) {
                busy = true
                scope.launch {
                    try {
                        val result = publisher.publish(p)
                        preview = null
                        message = "已保存并核对 ${result.path}；实际加载由 CLI 确认。"
                    } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (failure: Exception) {
                        preview = null
                        message = failure.message ?: "同步失败，请重新预览。"
                    } finally { busy = false }
                }
            }
        })
}
