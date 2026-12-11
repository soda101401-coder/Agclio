package ai.antigem.ui.settings

import ai.antigem.data.agent.acp.AcpPreferences
import ai.antigem.data.agent.agy.AgyNativeConfigKind
import ai.antigem.data.agent.agy.AgyNativeConfigManager
import ai.antigem.data.agent.agy.AgyNativeConfigSnapshot
import ai.antigem.data.agent.agy.AgyNativeConfigTarget
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException

@Composable
internal fun usesNativeAgySettings(): Boolean {
    val context = LocalContext.current
    return !AuthPreferences.currentRemoteMode && AcpPreferences.get(context).selection(AgentKind.AGY) == "acp"
}

@Composable
internal fun AgyNativeConfigScreen(
    kind: AgyNativeConfigKind,
    target: AgyNativeConfigTarget = AgyNativeConfigTarget(kind),
    showAcpControls: Boolean = true,
    targetRuntimeId: String? = null
) {
    val context = LocalContext.current
    val uri = LocalUriHandler.current
    val manager = remember(context) { AgyNativeConfigManager(context) }
    val runtime by remember(context) { RuntimeEnvironments.observeCurrent(context) }
        .collectAsState(initial = RuntimeEnvironments.current(context))
    val historical = targetRuntimeId != null && targetRuntimeId != runtime.id
    key(targetRuntimeId ?: runtime.id, target) {
        val scope = rememberCoroutineScope()
        var snapshot by remember { mutableStateOf<AgyNativeConfigSnapshot?>(null) }
        var draft by remember { mutableStateOf("") }
        val pageOperation = rememberSettingsOperation()
        val busy by pageOperation.busy
        var error by remember { mutableStateOf<String?>(null) }
        var saved by remember { mutableStateOf(false) }
        var confirmSave by remember { mutableStateOf(false) }
        var confirmReload by remember { mutableStateOf(false) }
        val importer = remember(context) { ai.antigem.data.memory.AgyLearningImporter(context) }
        var importSnapshot by remember { mutableStateOf<AgyNativeConfigSnapshot?>(null) }
        var importExcerpt by remember { mutableStateOf("") }
        var importScope by remember { mutableStateOf("") }
        var importNotice by remember { mutableStateOf<String?>(null) }
        var showEditor by remember { mutableStateOf(kind.markdown) }
        var selectedField by remember(snapshot) { mutableStateOf<ai.antigem.data.agent.agy.AgyNativeField?>(null) }
        var selectedServer by remember(snapshot) { mutableStateOf<String?>(null) }
        var addMcpDraft by remember(snapshot) { mutableStateOf<McpDraft?>(null) }

        fun perform(save: Boolean) {
            val before = snapshot
            val text = draft
            pageOperation.launch(scope, onStart = { error = null; saved = false }) {
                try {
                    val result = if (save) manager.save(checkNotNull(before), text, targetRuntimeId)
                        else if (targetRuntimeId != null) manager.inspectForRuntime(target, targetRuntimeId)
                        else manager.inspect(target)
                    snapshot = result
                    draft = result.text
                    saved = save
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    error = failure.message ?: "无法处理原生配置。"
                }
            }
        }
        LaunchedEffect(Unit) { perform(false) }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(SettingsDesign.PageGutter),
            verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)) {
            if (kind == AgyNativeConfigKind.SETTINGS && showAcpControls && !historical) {
                val backend = remember(context) {
                    ai.antigem.data.agent.acp.AcpChatBackend.get(context.applicationContext as android.app.Application)
                }
                var reloadNotice by remember { mutableStateOf<String?>(null) }
                DsGroupedCard {
                    Column(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp)) {
                            ai.antigem.ui.agents.AgyAcpPermissionControl()
                        }
                        ai.antigem.ui.designsystem.DsHairlineDivider()
                        DsSettingsRow(
                            title = "重新连接 ACP 以应用设置",
                            subtitle = "保存配置后，在空闲时重连当前环境的 AGY 会话",
                            icon = DsRoundedIcons.Refresh,
                            enabled = !busy && snapshot != null,
                            onClick = {
                                val runtimeId = snapshot?.runtimeId ?: return@DsSettingsRow
                                reloadNotice = if (backend.reloadAgyPermissions(runtimeId = runtimeId))
                                    "已请求重新连接此环境；最终权限由 CLI 确认。"
                                else "此环境的 AGY 仍有任务或权限请求，请完成或停止任务后重试。"
                            }
                        )
                    }
                }
                reloadNotice?.let { DsHintBanner(text = it) }
            }
            snapshot?.let { state ->
                if (kind == AgyNativeConfigKind.MCP && !historical) {
                    DsSettingsGroup(1) {
                        DsSettingsRow(
                            title = "添加自定义 MCP 服务器",
                            subtitle = if (target.workspace == null) "写入全局 mcp_config.json" else "写入当前工作区 .agents/mcp_config.json",
                            icon = DsRoundedIcons.Add,
                            enabled = !busy && draft == state.text,
                            showChevron = true,
                            onClick = { addMcpDraft = McpDraft() }
                        )
                    }
                }
                if (kind == AgyNativeConfigKind.MCP && target.workspace == null && !historical) {
                    AgyNativeMcpCliPanel(state, enabled = !busy && draft == state.text, onChanged = { perform(false) })
                }
                val entries = remember(state) {
                    if (kind.markdown) emptyList()
                    else ai.antigem.data.agent.agy.nativeAgyConfigEntries(kind, state.text)
                }
                if (entries == null) {
                    DsHintBanner(text = "现有配置无法解析，请展开下方高级配置手动修正。", tone = DsStatusTone.DANGER)
                } else if (entries.isNotEmpty() && kind != AgyNativeConfigKind.SETTINGS) {
                    DsSectionHeader(when (kind) {
                        AgyNativeConfigKind.MCP -> "已配置服务器"
                        AgyNativeConfigKind.HOOKS -> "已配置 Hooks"
                        else -> "当前配置"
                    })
                    DsSettingsGroup(entries.size) { index ->
                        val entry = entries[index]
                        if (kind == AgyNativeConfigKind.MCP) {
                            DsSettingsRow(title = entry.name, subtitle = entry.detail, onClick = {
                                selectedServer = entry.name
                            })
                        } else DsSettingsRow(title = entry.name, subtitle = entry.detail)
                    }
                } else if (kind == AgyNativeConfigKind.MCP) {
                    DsEmptyState(icon = DsRoundedIcons.Mcp, title = "当前作用域没有 MCP 服务器",
                        kind = DsEmptyStateKind.INLINE)
                }
                if (kind == AgyNativeConfigKind.MCP) AgyNativeMcpUsePanel(state, null,
                    configuredServers = entries.orEmpty().map { it.name }.toSet())
                if (kind == AgyNativeConfigKind.SETTINGS && entries != null) {
                    val acpFullAccess by remember(context) { AcpPreferences.get(context).agyFullAccessState }.collectAsState()
                    val fields = remember(state) { runCatching {
                        ai.antigem.data.agent.agy.nativeAgyPermissionFields(state.text)
                    }.getOrDefault(emptyList()) }
                    if (fields.isEmpty()) Text("无法读取结构化权限字段，请在下方高级配置中查看。", style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    else AgyNativePermissionsPanel(
                        fields = fields,
                        enabled = !busy && draft == state.text,
                        acpFullAccess = showAcpControls && !historical && acpFullAccess,
                        onPatch = { path, value ->
                            val before = snapshot
                            if (!busy && before != null && draft == before.text) {
                                pageOperation.launch(scope, onStart = { saved = false; error = null }) {
                                    try {
                                        val after = manager.patch(before, path, value, targetRuntimeId)
                                        snapshot = after; draft = after.text; saved = true
                                    } catch (cancelled: CancellationException) { throw cancelled }
                                    catch (failure: Exception) { error = failure.message ?: "无法修改原生字段。" }
                                }
                            }
                        }
                    )
                }
                DsGroupedCard {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("${state.runtimeId} · ${state.path}", style = MaterialTheme.typography.bodySmall)
                        Text(if (state.exists) "原生配置已读取" else "尚无文件 · 保存时创建",
                            style = MaterialTheme.typography.bodySmall)
                        DsSettingsRow(title = "高级配置（${state.path.substringAfterLast('/').ifBlank { "settings.json" }}）", expanded = showEditor,
                            onClick = { showEditor = !showEditor })
                        DsExpandableContent(expanded = showEditor) {
                            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (kind.skill && !state.exists) Text("按官方格式添加 YAML frontmatter（description 必填）及 Markdown 指令。",
                                    style = MaterialTheme.typography.bodySmall)
                                else if (kind.agentDefinition && !state.exists) Text("按 AGY 原生 Agent 定义格式填写 YAML frontmatter 和提示词。",
                                    style = MaterialTheme.typography.bodySmall)
                                else if (kind.named && kind.markdown && !state.exists) Text("按官方规则格式添加 YAML frontmatter 和 trigger。",
                                    style = MaterialTheme.typography.bodySmall)
                                else if (!kind.markdown) Text("注：配置可能包含密钥，请勿共享。", style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                DsTextField(value = draft, onValueChange = { draft = it; saved = false },
                                    enabled = !busy, singleLine = false, minLines = 8, maxLines = 22,
                                    placeholder = if (kind.markdown) "Markdown" else "{}")
                                DsActionPair(secondaryLabel = "重新读取", primaryLabel = "保存",
                                    onSecondary = { if (draft != state.text) confirmReload = true else perform(false) },
                                    onPrimary = { confirmSave = true },
                                    primaryEnabled = !busy && draft != state.text, secondaryEnabled = !busy)
                            }
                        }
                    }
                }
            }
            snapshot?.let { state ->
                if (ai.antigem.data.memory.AgyLearningExcerpt.eligible(state) &&
                    !historical && !AuthPreferences.currentRemoteMode && !AuthPreferences.isRemoteEndpoint() && draft == state.text) {
                    DsSettingsGroup(1) {
                        DsSettingsRow(title = if (state.target.workspace == null) "提取公共全局记忆" else "提取公共项目记忆",
                            subtitle = "复制已保存的规则或 Skill 中的知识，保留原文件",
                            icon = DsRoundedIcons.Memory, enabled = !busy, onClick = {
                                importScope = ai.antigem.data.memory.MemoryBridgeClient.storageScope()
                                importSnapshot = state
                                importExcerpt = ""
                                importNotice = null
                            })
                    }
                }
            }
            importNotice?.let { DsHintBanner(text = it) }
            if (busy) DsLoadingRow(label = "正在处理原生配置…")
            error?.let {
                DsHintBanner(text = it, tone = DsStatusTone.DANGER)
            }
            if (saved) DsHintBanner(text = if (kind.markdown)
                "文件已保存并核对。Skills 列表可通过官方 /skills reload 刷新；加载结果由 CLI 确认。"
                else "文件已保存并核对。CLI 是否重新加载，请在原生终端或下次连接时确认。", tone = DsStatusTone.SUCCESS)
            DsSettingsGroup(1) {
                DsSettingsRow(title = "官方配置定义", icon = DsRoundedIcons.External,
                    onClick = { uri.openUri(when {
                        kind == AgyNativeConfigKind.MCP -> "https://antigravity.google/docs/mcp?tab=cli"
                        kind == AgyNativeConfigKind.SETTINGS -> "https://antigravity.google/docs/settings?tab=cli"
                        kind == AgyNativeConfigKind.HOOKS -> "https://antigravity.google/docs/hooks?tab=cli"
                        kind.skill -> "https://antigravity.google/docs/skills"
                        kind.markdown -> "https://antigravity.google/docs/rules/"
                        else -> "https://antigravity.google/docs/customization-discovery?tab=cli"
                    }) })
            }
        }
        val activeServer = selectedServer
        val currentSnap = snapshot
        if (kind == AgyNativeConfigKind.MCP && activeServer != null && currentSnap != null) {
            SettingsSubPage(title = activeServer, onBack = { selectedServer = null }) {
                AgyNativeMcpFieldRows(currentSnap, activeServer, !busy && draft == currentSnap.text) { selectedField = it }
                if (!historical) AgyNativeMcpCachePanel(currentSnap, activeServer, !busy)
            }
        }
        selectedField?.let { field ->
            AgyNativeFieldDialog(field, onDismiss = { selectedField = null }, onSave = { value ->
                val before = snapshot
                selectedField = null
                if (!busy && before != null && draft == before.text) {
                    pageOperation.launch(scope, onStart = { saved = false; error = null }) {
                        try {
                            val after = manager.patch(before, field.path, value, targetRuntimeId)
                            snapshot = after; draft = after.text; saved = true
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (failure: Exception) { error = failure.message ?: "无法修改原生字段。" }
                    }
                }
            })
        }
        importSnapshot?.let { original ->
            val reviewOrigin = remember(original) { ai.antigem.data.memory.AgyLearningExcerpt.origin(original, "") }
            val review = rememberNativeMemoryReview(reviewOrigin, original.target.workspace, original.text, importScope)
            val valid = remember(original, importExcerpt) {
                runCatching { ai.antigem.data.memory.AgyLearningExcerpt.validate(original.text, importExcerpt) }.isSuccess
            }
            DsConfirmDialog(
                title = "提取 AGY 原生知识",
                message = "将已保存文件中的原文片段复制为${if (original.target.workspace == null) "全局" else "项目"}被动记忆，不自动分发或执行规则。\n${original.path}",
                confirmLabel = "保存知识", dismissLabel = "取消", confirmEnabled = valid && review.ready && !busy,
                onDismiss = { importSnapshot = null },
                onConfirm = {
                    val excerpt = importExcerpt
                    val capturedScope = importScope
                    importSnapshot = null
                    pageOperation.launch(scope, onStart = { error = null }) {
                        try {
                            val created = importer.importExcerpt(original, excerpt, capturedScope)
                            importNotice = if (created) "已复制到公共${if (original.target.workspace == null) "全局" else "项目"}记忆" else "已有相同内容或已编辑的原生副本，保留现有记忆"
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (failure: Exception) { error = failure.message ?: "原生知识导入失败。" }
                    }
                },
                content = {
                    Column(Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        NativeMemoryReviewContent(review)
                        DsTextField(value = importExcerpt, onValueChange = { importExcerpt = it },
                            singleLine = false, minLines = 4, maxLines = 12, label = "粘贴要保留的原文片段",
                            isError = importExcerpt.isNotBlank() && !valid,
                            supportingText = if (importExcerpt.isNotBlank() && !valid)
                                "请选择实际保存的原文，不包含 Agclio 管理索引。" else null,
                                    placeholder = "粘贴要保留的原生配置或规则片段…",
                                    colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor()))
                    }
                }
            )
        }
        if (confirmSave) DsConfirmDialog(title = "保存配置？",
            message = "直接修改当前运行环境的官方配置文件。请确认工具来源、权限和额度设置符合预期。",
            confirmLabel = "保存", dismissLabel = "取消", confirmEnabled = !busy, onDismiss = { confirmSave = false },
            onConfirm = { confirmSave = false; perform(true) })
        addMcpDraft?.let { initialDraft ->
            val currentSnap = snapshot
            AgentMcpServerEditor(
                initial = initialDraft,
                serverHint = if (target.workspace == null) "写入 AGY 全局 ~/.gemini/config/mcp_config.json"
                    else "写入工作区 .agents/mcp_config.json",
                onDismiss = { addMcpDraft = null }
            ) { savedDraft, done ->
                if (currentSnap == null) {
                    done()
                    addMcpDraft = null
                    return@AgentMcpServerEditor
                }
                pageOperation.launch(scope, onStart = { error = null; saved = false }) {
                    try {
                        val updatedJson = mergeNativeAgyMcpServer(currentSnap.text, savedDraft)
                        val result = manager.save(currentSnap, updatedJson, targetRuntimeId)
                        snapshot = result
                        draft = result.text
                        saved = true
                        addMcpDraft = null
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        error = failure.message ?: "无法保存自定义 MCP 服务器。"
                    } finally {
                        done()
                    }
                }
            }
        }
        if (confirmReload) DsConfirmDialog(title = "放弃未保存修改？",
            message = "重新读取 CLI 原始配置，不保存当前编辑。", confirmLabel = "重新读取", dismissLabel = "取消", confirmEnabled = !busy,
            onDismiss = { confirmReload = false }, onConfirm = { confirmReload = false; perform(false) })
    }
}


private fun mergeNativeAgyMcpServer(existingText: String, draft: McpDraft): String {
    val root = if (existingText.isBlank()) org.json.JSONObject() else org.json.JSONObject(existingText)
    val servers = root.optJSONObject("mcpServers") ?: org.json.JSONObject().also { root.put("mcpServers", it) }
    val name = draft.name.trim()
    val entry = org.json.JSONObject()
    if (draft.remote) {
        entry.put("serverUrl", draft.url.trim())
        val headers = draft.headers.lineSequence().filter { it.isNotBlank() }.map { line ->
            val idx = line.indexOf(':')
            require(idx > 0) { "请求头格式无效，请使用 Name: value" }
            line.substring(0, idx).trim() to line.substring(idx + 1).trim()
        }.toMap()
        if (headers.isNotEmpty()) {
            val hObj = org.json.JSONObject()
            headers.forEach { (k, v) -> hObj.put(k, v) }
            entry.put("headers", hObj)
        }
    } else {
        val parts = splitMcpCommand(draft.command)
        require(parts.isNotEmpty()) { "请输入有效的启动命令。" }
        entry.put("command", parts.first())
        val args = org.json.JSONArray()
        parts.drop(1).forEach { args.put(it) }
        entry.put("args", args)
        val env = draft.env.lineSequence().filter { it.isNotBlank() }.map { line ->
            val idx = line.indexOf('=')
            require(idx > 0) { "环境变量格式无效，请使用 KEY=value" }
            line.substring(0, idx).trim() to line.substring(idx + 1).trim()
        }.toMap()
        if (env.isNotEmpty()) {
            val envObj = org.json.JSONObject()
            env.forEach { (k, v) -> envObj.put(k, v) }
            entry.put("env", envObj)
        }
    }
    servers.put(name, entry)
    return root.toString(2)
}
