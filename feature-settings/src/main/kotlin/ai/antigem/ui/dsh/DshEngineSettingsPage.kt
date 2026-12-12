package ai.antigem.ui.dsh

import ai.antigem.core.resources.R
import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.protocol.dsh.DshSettingsNamespace
import ai.antigem.protocol.dsh.DshSettingsOp
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.settings.SettingsPageBody
import ai.antigem.ui.settings.SettingsSection
import ai.antigem.ui.settings.SettingsSubPage
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive

private const val NS_WEB = "web"
private const val NS_WEB_DEEPSEEK_API = "web-deepseek-api"
private const val NS_WEB_SEARCH_DEEPSEEK = "web-search-deepseek"
private const val NS_SUBAGENT = "subagent"
private const val NS_SUBAGENT_MODEL_SELECTION = "subagent-model-selection-settings"
private const val NS_BASH_SANDBOX = "bash-sandbox"
private const val NS_PWSH_SANDBOX = "pwsh-sandbox"
private const val NS_AGENT_LOOP = "agent-loop"
private const val NS_SESSION_LOG_DEEPSEEK = "session-log-deepseek"

/**
 * Settings → DeepSeek DSH → 引擎与运行参数.
 *
 * Covers the official DSH engine settings groups:
 * 1. Web search & fetch (`web`, `web-deepseek-api`, `web-search-deepseek`)
 * 2. Subagent limits & model selection (`subagent`, `subagent-model-selection-settings`)
 * 3. Shell executor timeout & output cap (`bash-sandbox` / `pwsh-sandbox`)
 * 4. Agent loop parallel tool call limit (`agent-loop`)
 * 5. Data & privacy (`session-log-deepseek`)
 */
@Composable
fun DshEngineSettingsPage(
    backend: DshChatBackend,
    onBack: () -> Unit = {}
) {
    val connected by backend.connected.collectAsState()
    val modelCatalog by backend.modelCatalog.collectAsState()
    val defaultPermissionPreset by backend.defaultPermissionPreset.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var namespaces by remember { mutableStateOf<Map<String, DshSettingsNamespace>>(emptyMap()) }
    var loading by remember { mutableStateOf(false) }
    var savingSection by remember { mutableStateOf<String?>(null) }
    var feedback by remember { mutableStateOf<Pair<String, Boolean>?>(null) }

    fun reload() {
        if (!backend.connected.value) return
        scope.launch {
            loading = true
            backend.describeSettings()
                .onSuccess { list ->
                    namespaces = list.associateBy { it.ns }
                }
                .onFailure { err ->
                    feedback = (err.message ?: "读取引擎运行参数失败") to false
                }
            loading = false
        }
    }

    LaunchedEffect(connected) {
        if (connected) reload()
    }

    suspend fun applyMutation(
        ns: String,
        ops: List<DshSettingsOp>,
        expectedRevision: Int?
    ): Result<DshSettingsNamespace> {
        val result = backend.mutateSettings(ns = ns, ops = ops, expectedRevision = expectedRevision)
        result.onSuccess { updated ->
            namespaces = namespaces + (updated.ns to updated)
        }
        return result
    }

    SettingsPageBody {
        // 0. Permanent default permission preset (saved locally + synced to DSH host & live session)
        DefaultPermissionPresetCard(
            selectedPreset = defaultPermissionPreset,
            saving = savingSection != null,
            onSelect = { preset, label ->
                scope.launch {
                    savingSection = "permission_default"
                    feedback = null
                    backend.setDefaultPermissionPreset(preset)
                        .onSuccess {
                            val message = if (preset.isBlank()) {
                                context.getString(R.string.dsh_preset_override_cleared)
                            } else {
                                context.getString(R.string.dsh_preset_saved, label)
                            }
                            feedback = message to true
                        }
                        .onFailure { err ->
                            feedback = context.getString(
                                R.string.dsh_preset_sync_failed,
                                err.localizedMessage ?: context.getString(R.string.dsh_preset_unknown_error)
                            ) to false
                        }
                    savingSection = null
                }
            }
        )

        if (!connected) {
            feedback?.let { (msg, ok) ->
                DsHintBanner(
                    text = msg,
                    icon = if (ok) DsRoundedIcons.Success else DsRoundedIcons.Warning,
                    tone = if (ok) DsStatusTone.SUCCESS else DsStatusTone.DANGER,
                    actionLabel = stringResource(R.string.dsh_preset_dismiss),
                    onAction = { feedback = null }
                )
            }
            DshNotConnectedCard(
                backend = backend,
                subtitle = stringResource(R.string.dsh_preset_other_settings_offline)
            )
            return@SettingsPageBody
        }

        // Top refresh & status strip
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            DsStatusPill(
                label = when {
                    loading -> "同步中…"
                    namespaces.isEmpty() -> "未加载配置"
                    else -> "已加载 ${namespaces.size} 个命名空间"
                },
                tone = when {
                    loading -> DsStatusTone.WARNING
                    namespaces.isNotEmpty() -> DsStatusTone.SUCCESS
                    else -> DsStatusTone.NEUTRAL
                }
            )
            Spacer(Modifier.weight(1f))
        }

        feedback?.let { (msg, ok) ->
            DsHintBanner(
                text = msg,
                icon = if (ok) DsRoundedIcons.Success else DsRoundedIcons.Warning,
                tone = if (ok) DsStatusTone.SUCCESS else DsStatusTone.DANGER,
                actionLabel = stringResource(R.string.dsh_preset_dismiss),
                onAction = { feedback = null }
            )
        }

        if (loading && namespaces.isEmpty()) {
            DsLoadingRow("正在读取 DSH 引擎运行参数…")
            return@SettingsPageBody
        }

        var activeSection by remember { mutableStateOf<String?>(null) }

        val webNs = namespaces[NS_WEB]
        val webSearchSummary = webNs?.value.stringField("searchProvider")?.takeIf { it.isNotBlank() } ?: "自动跟随"
        val limitsNs = namespaces[NS_SUBAGENT]
        val subagentSummary = listOfNotNull(
            limitsNs?.value.intField("maxDepth")?.let { "深度 $it" },
            limitsNs?.value.intField("maxActiveSubagents")?.let { "并发 $it" }
        ).joinToString(" · ").ifBlank { "默认并发与模型策略" }
        val shellNs = namespaces[NS_BASH_SANDBOX] ?: namespaces[NS_PWSH_SANDBOX]
        val shellSummary = listOfNotNull(
            shellNs?.value.longField("timeoutMs")?.let { "${it / 1000}s 超时" },
            shellNs?.value.longField("maxOutputBytes")?.let { "${it / 1024} KB 上限" }
        ).joinToString(" · ").ifBlank { "默认超时与输出上限" }
        val loopNs = namespaces[NS_AGENT_LOOP]
        val loopSummary = loopNs?.value.intField("maxParallelToolCalls")?.let { "单步最多并行 $it 个工具" } ?: "默认并行上限"

        SettingsSection(title = "运行参数") {
            DsSettingsGroup(4) { idx ->
                when (idx) {
                    0 -> DsSettingsRow(
                        title = "联网搜索与网页抓取",
                        subtitle = webSearchSummary,
                        icon = DsRoundedIcons.Search,
                        showChevron = true,
                        onClick = { activeSection = "web" }
                    )
                    1 -> DsSettingsRow(
                        title = "子 Agent 模型与并发",
                        subtitle = subagentSummary,
                        icon = DsRoundedIcons.Agent,
                        showChevron = true,
                        onClick = { activeSection = "subagent" }
                    )
                    2 -> DsSettingsRow(
                        title = "终端执行器",
                        subtitle = shellSummary,
                        icon = DsRoundedIcons.Terminal,
                        showChevron = true,
                        onClick = { activeSection = "shell" }
                    )
                    else -> DsSettingsRow(
                        title = "Agent 循环并行上限",
                        subtitle = loopSummary,
                        icon = DsRoundedIcons.Runtime,
                        showChevron = true,
                        onClick = { activeSection = "agent-loop" }
                    )
                }
            }
        }

        // Data & privacy (single toggle directly on hub)
        namespaces[NS_SESSION_LOG_DEEPSEEK]?.let { sessionLogNs ->
            val logEnabled = sessionLogNs.value.booleanField("enabled") == true
            val logDisabled = !sessionLogNs.writable || savingSection != null
            fun toggleSessionLog(next: Boolean) {
                scope.launch {
                    savingSection = NS_SESSION_LOG_DEEPSEEK
                    feedback = null
                    applyMutation(
                        ns = NS_SESSION_LOG_DEEPSEEK,
                        ops = listOf(DshSettingsOp.Set(listOf("enabled"), JsonPrimitive(next))),
                        expectedRevision = sessionLogNs.revision
                    )
                        .onSuccess {
                            feedback = (if (next) "已开启使用官方模型 API 时上传会话日志" else "已关闭使用官方模型 API 时上传会话日志") to true
                        }
                        .onFailure { err ->
                            feedback = (err.message ?: "保存会话日志上传设置失败") to false
                        }
                    savingSection = null
                }
            }
            SettingsSection(title = "数据与隐私") {
                DsSettingsGroup(1) {
                    DsSettingsRow(
                        title = "使用官方模型 API 时上传会话日志",
                        subtitle = if (!sessionLogNs.writable) "只读 · 帮助改进 DeepSeek 模型与产品" else "帮助改进 DeepSeek 模型与产品",
                        icon = DsRoundedIcons.Security,
                        enabled = !logDisabled,
                        onClick = { if (!logDisabled) toggleSessionLog(!logEnabled) },
                        trailing = {
                            DsSwitch(
                                checked = logEnabled,
                                enabled = !logDisabled,
                                onCheckedChange = { next -> toggleSessionLog(next) }
                            )
                        }
                    )
                }
            }
        }

        activeSection?.let { sectionKey ->
            val subTitle = when (sectionKey) {
                "web" -> "联网搜索与网页抓取"
                "subagent" -> "子 Agent 模型与并发"
                "shell" -> "终端执行器"
                else -> "Agent 循环并行上限"
            }
            SettingsSubPage(title = subTitle, onBack = { activeSection = null }) {
                feedback?.let { (msg, ok) ->
                    DsHintBanner(
                        text = msg,
                        icon = if (ok) DsRoundedIcons.Success else DsRoundedIcons.Warning,
                        tone = if (ok) DsStatusTone.SUCCESS else DsStatusTone.DANGER,
                        actionLabel = stringResource(R.string.dsh_preset_dismiss),
                        onAction = { feedback = null }
                    )
                }
                when (sectionKey) {
                    "web" -> WebSearchSettingsCard(
                        webNs = namespaces[NS_WEB],
                        apiNs = namespaces[NS_WEB_DEEPSEEK_API],
                        legacyNs = namespaces[NS_WEB_SEARCH_DEEPSEEK],
                        saving = savingSection == "web",
                        anySaving = savingSection != null,
                        onSave = { apiOps, legacyOps, webOps ->
                            scope.launch {
                                savingSection = "web"
                                feedback = null
                                var failedMsg: String? = null
                                // Official save order: provider-specific namespaces first, then selection (`web`).
                                if (apiOps.isNotEmpty()) {
                                    val ns = namespaces[NS_WEB_DEEPSEEK_API]
                                    applyMutation(NS_WEB_DEEPSEEK_API, apiOps, ns?.revision)
                                        .onFailure { failedMsg = it.message ?: "保存 DeepSeek Search/Fetch API 设置失败" }
                                }
                                if (failedMsg == null && legacyOps.isNotEmpty()) {
                                    val ns = namespaces[NS_WEB_SEARCH_DEEPSEEK]
                                    applyMutation(NS_WEB_SEARCH_DEEPSEEK, legacyOps, ns?.revision)
                                        .onFailure { failedMsg = it.message ?: "保存 DeepSeek 服务端搜索设置失败" }
                                }
                                if (failedMsg == null && webOps.isNotEmpty()) {
                                    val ns = namespaces[NS_WEB]
                                    applyMutation(NS_WEB, webOps, ns?.revision)
                                        .onFailure { failedMsg = it.message ?: "保存网页搜索与获取提供方失败" }
                                }
                                feedback = if (failedMsg == null) "已保存联网搜索与网页抓取设置" to true else failedMsg!! to false
                                savingSection = null
                            }
                        }
                    )
                    "subagent" -> SubagentSettingsCard(
                        limitsNs = namespaces[NS_SUBAGENT],
                        modelNs = namespaces[NS_SUBAGENT_MODEL_SELECTION],
                        modelCatalog = modelCatalog,
                        saving = savingSection == "subagent",
                        anySaving = savingSection != null,
                        onSave = { limitOps, modelOps ->
                            scope.launch {
                                savingSection = "subagent"
                                feedback = null
                                var failedMsg: String? = null
                                if (limitOps.isNotEmpty()) {
                                    val ns = namespaces[NS_SUBAGENT]
                                    applyMutation(NS_SUBAGENT, limitOps, ns?.revision)
                                        .onFailure { failedMsg = it.message ?: "保存子智能体运行限制失败" }
                                }
                                if (failedMsg == null && modelOps.isNotEmpty()) {
                                    val ns = namespaces[NS_SUBAGENT_MODEL_SELECTION]
                                    applyMutation(NS_SUBAGENT_MODEL_SELECTION, modelOps, ns?.revision)
                                        .onFailure { failedMsg = it.message ?: "保存子智能体模型选择失败" }
                                }
                                feedback = if (failedMsg == null) "已保存子 Agent 模型与并发设置" to true else failedMsg!! to false
                                savingSection = null
                            }
                        }
                    )
                    "shell" -> ShellSettingsCard(
                        shellNs = shellNs,
                        saving = savingSection == "shell",
                        anySaving = savingSection != null,
                        onSave = { targetNs, ops ->
                            scope.launch {
                                savingSection = "shell"
                                feedback = null
                                applyMutation(targetNs.ns, ops, targetNs.revision)
                                    .onSuccess { feedback = "已保存终端执行器设置" to true }
                                    .onFailure { feedback = (it.message ?: "保存终端执行器设置失败") to false }
                                savingSection = null
                            }
                        }
                    )
                    else -> AgentLoopSettingsCard(
                        loopNs = loopNs,
                        saving = savingSection == "agent-loop",
                        anySaving = savingSection != null,
                        onSave = { targetNs, ops ->
                            scope.launch {
                                savingSection = "agent-loop"
                                feedback = null
                                applyMutation(targetNs.ns, ops, targetNs.revision)
                                    .onSuccess { feedback = "已保存 Agent 循环并发设置" to true }
                                    .onFailure { feedback = (it.message ?: "保存 Agent 循环设置失败") to false }
                                savingSection = null
                            }
                        }
                    )
                }
            }
        }
    }
}
