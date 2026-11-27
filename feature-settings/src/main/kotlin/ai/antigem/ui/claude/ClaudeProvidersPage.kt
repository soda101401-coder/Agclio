package ai.antigem.ui.claude

import ai.antigem.ui.settings.SettingsDesign
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle

import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.NetworkCheck
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsPasswordField
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import ai.antigem.data.agent.claude.ClaudeChatBackend
import ai.antigem.data.agent.claude.ClaudeFetchRaw
import ai.antigem.data.agent.claude.ClaudeModelsMapping
import ai.antigem.data.agent.claude.ClaudeRawKey
import ai.antigem.data.agent.claude.ClaudeProvider
import ai.antigem.data.agent.claude.ClaudeProviderModel
import ai.antigem.data.agent.claude.ClaudeProviderTestResult
import ai.antigem.data.agent.claude.contextLabel
import ai.antigem.data.agent.claude.limitsOf
import ai.antigem.data.agent.claude.thinkingLabel
import ai.antigem.data.agent.claude.tokenLabel
import ai.antigem.theme.QuotaAmber
import ai.antigem.theme.QuotaGreen
import ai.antigem.theme.QuotaRed

private const val OPENROUTER_BASE_URL = "https://openrouter.ai/api"

/** A starting point for a popular Anthropic-compatible provider; everything stays editable (and testable) in the editor. */
private class Preset(val label: String, val note: String, val provider: ClaudeProvider)

private val PRESETS = listOf(
    Preset(
        "OpenRouter", "自动获取模型列表（默认只取支持工具调用的免费模型）。",
        ClaudeProvider(name = "OpenRouter", base_url = OPENROUTER_BASE_URL)
    ),
    Preset(
        "Kimi", "Moonshot AI 的 Anthropic 兼容端点。",
        ClaudeProvider(
            name = "Kimi", base_url = "https://api.moonshot.ai/anthropic", models_url = "https://api.moonshot.ai/v1/models",
            models = listOf(ClaudeProviderModel("kimi-k2-0905-preview", "Kimi K2", context_length = 262_144))
        )
    ),
    Preset(
        "DeepSeek", "DeepSeek 的 Anthropic 兼容端点。",
        ClaudeProvider(
            name = "DeepSeek", base_url = "https://api.deepseek.com/anthropic", models_url = "https://api.deepseek.com/models",
            models = listOf(
                ClaudeProviderModel("deepseek-chat", "DeepSeek Chat", context_length = 128_000),
                ClaudeProviderModel("deepseek-reasoner", "DeepSeek Reasoner", context_length = 128_000)
            )
        )
    ),
    Preset(
        "Z.ai", "Z.ai（GLM）的 Anthropic 兼容端点。",
        ClaudeProvider(
            name = "Z.ai", base_url = "https://api.z.ai/api/anthropic", models_url = "https://api.z.ai/api/paas/v4/models",
            models = listOf(ClaudeProviderModel("glm-4.6", "GLM 4.6", context_length = 200_000))
        )
    ),
    Preset("Custom", "任何兼容 Anthropic Messages API 的端点。", ClaudeProvider())
)

/**
 * Custom providers: Anthropic-compatible APIs whose models show up in the Claude model picker next to Claude's own.
 * A chat on one runs with that provider's endpoint, key and limits; settings.json and other chats are not changed.
 * Changes reach a chat the next time its process starts (switch the model or reopen the chat).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ProvidersPage(deps: ClaudeSettingsDeps) {
    val backend = deps.backend
    val context = LocalContext.current
    val providers by backend.providers.collectAsState()
    val settingsEndpoint by backend.settingsEndpoint.collectAsState()
    val conflicts by backend.settingsConflicts.collectAsState()
    var editing by remember { mutableStateOf<ClaudeProvider?>(null) }
    var toDelete by remember { mutableStateOf<ClaudeProvider?>(null) }
    var importing by remember { mutableStateOf(false) }
    var savedProvider by remember { mutableStateOf<ClaudeProvider?>(null) }
    var restarting by remember { mutableStateOf(false) }
    val testing = remember { mutableStateMapOf<String, Boolean>() }
    val results = remember { mutableStateMapOf<String, ClaudeProviderTestResult>() }
    LaunchedEffect(Unit) { backend.refreshProviders() }
    val muted = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)

    Text(stringResource(R.string.claude_providers_page_other_anthropic_compatible_apis), style = AntiGemDesign.typography.rowTitle)
    Text(
        "OpenRouter、Kimi、DeepSeek、Z.ai…… 它们的模型会出现在聊天的模型选择器里，排在 Claude 自家模型之后。" +
            "用它们的聊天会用自己的密钥、请求头和额度限制；你的 Claude 登录和其他聊天都不受影响。",
        style = AntiGemDesign.typography.rowSubtitle, color = muted
    )
    // Claude Code speaks only Anthropic's API: other providers work better in OpenCode
    val oc = AppColors.primary
    Surface(shape = RoundedCornerShape(12.dp), color = oc.copy(alpha = 0.08f), border = BorderStroke(1.dp, oc.copy(alpha = 0.35f))) {
        Column(Modifier.padding(12.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.claude_providers_page_third_party_models_work_better_in_opencode), fontWeight = FontWeight.SemiBold, fontSize = 13.sp, color = oc)
            Text(
                "Claude Code 只支持 Anthropic 的 API，因此这里的提供商必须提供兼容 Anthropic 的端点，工具调用和" +
                    "思考过程可能在中途出错。OpenCode 则按各家自己的格式通信：200+ 内置提供商、任何 " +
                    "兼容 OpenAI 的 API（Ollama、LM Studio、NVIDIA NIM、Groq……）以及免费模型。可在“设置 → 智能体”中开启。" +
                    "Anthropic 及兼容 Anthropic 的 API 仍可继续在此页面配置。",
                style = AntiGemDesign.typography.rowSubtitle, color = muted
            )
        }
    }

    settingsEndpoint?.let { endpoint ->
        Surface(shape = RoundedCornerShape(12.dp), color = QuotaAmber.copy(alpha = 0.1f), border = BorderStroke(1.dp, QuotaAmber.copy(alpha = 0.4f))) {
            Column(Modifier.padding(12.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(R.string.claude_providers_page_settings_json_sends_every_chat_to, endpoint.toString()), fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                Text(
                    stringResource(R.string.claude_providers_page_then_even_chats_on_claude_s_models),
                    style = AntiGemDesign.typography.rowSubtitle, color = muted
                )
                DsButton(
                    text = if (importing) stringResource(R.string.claude_providers_page_moving) else stringResource(R.string.claude_providers_page_move_into_a_provider),
                    kind = DsButtonKind.TEXT,
                    enabled = !importing,
                    loading = importing,
                    contentColor = AppColors.primary,
                    onClick = {
                        importing = true
                        backend.importSettingsProvider { err ->
                            importing = false
                            Toast.makeText(context, err ?: "已移入提供商", Toast.LENGTH_SHORT).show()
                        }
                    }
                )
            }
        }
    }
    if (conflicts.isNotEmpty() && providers.isNotEmpty()) {
        Text(
            stringResource(R.string.claude_providers_page_settings_json_sets_provider_chats_override_these, (conflicts.joinToString(", ")).toString()),
            fontSize = 11.sp, color = muted
        )
    }

    // quick start
    Text(stringResource(R.string.claude_providers_page_add_a_provider), fontWeight = FontWeight.SemiBold, fontSize = 12.5.sp)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        PRESETS.filter { it.label != "OpenRouter" || providers.none { p -> p.openrouter } }.forEach { preset ->
            val providerMark = remember(preset.label) {
                ai.antigem.ui.components.BrandMarks.forProvider(preset.label, preset.label)
            }
            if (providerMark == null) {
                DsButton(
                    text = if (preset.label == "Custom") stringResource(R.string.claude_providers_page_custom) else "+ ${preset.label}",
                    onClick = { editing = preset.provider },
                    kind = DsButtonKind.OUTLINE
                )
            } else {
                Surface(
                    onClick = { editing = preset.provider },
                    shape = RoundedCornerShape(AntiGemDesign.radii.pill),
                    color = androidx.compose.ui.graphics.Color.Transparent,
                    border = BorderStroke(AntiGemDesign.borders.thin, MaterialTheme.colorScheme.outline)
                ) {
                    Row(
                        Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ai.antigem.ui.components.BrandLogo(
                            spec = providerMark,
                            size = 15.dp,
                            tone = ai.antigem.ui.components.BrandLogoTone.BrandColor
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "+ ${preset.label}",
                            style = MaterialTheme.typography.labelLarge.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }
        }
    }

    if (providers.isEmpty()) {
        ClaudeCard {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(stringResource(R.string.claude_providers_page_no_custom_providers_yet), style = AntiGemDesign.typography.rowTitle)
                Text(stringResource(R.string.claude_providers_page_pick_a_preset_or_add_your_own), style = AntiGemDesign.typography.rowSubtitle, color = muted)
            }
        }
    }

    providers.forEach { p ->
        ProviderCard(
            p = p,
            testing = testing[p.id] == true,
            result = results[p.id],
            onEdit = { editing = p },
            onDelete = { toDelete = p },
            onTest = {
                testing[p.id] = true
                results.remove(p.id)
                backend.testProvider(p, p.models.firstOrNull()?.id.orEmpty()) { res ->
                    testing[p.id] = false
                    results[p.id] = res
                }
            }
        )
    }

    editing?.let { p ->
        val preset = PRESETS.firstOrNull { it.provider === p }
        ProviderEditor(p, backend, note = preset?.note, onDismiss = { editing = null }) { saved, done ->
            backend.saveProvider(saved) { err ->
                done(err)
                if (err == null) {
                    editing = null
                    // chats already running keep the settings they started with
                    if (saved.id.isNotBlank()) savedProvider = saved
                }
            }
        }
    }

    savedProvider?.let { p ->
        DsConfirmDialog(
            title = stringResource(R.string.claude_providers_page_saved, p.name.toString()),
            message = "新聊天和你重新打开的聊天会立即使用这些设置。已经在 ${p.name} 上运行的聊天会保持" +
                "启动时的设置，直到重启（对话内容会保留）。你也可以在聊天菜单中使用“重启聊天”。",
            confirmLabel = if (restarting) stringResource(R.string.agents_setup_ui_restarting) else stringResource(R.string.claude_providers_page_restart_idle_chats_now),
            dismissLabel = stringResource(R.string.bridge_ui_later),
            confirmEnabled = !restarting,
            onDismiss = { savedProvider = null },
            onConfirm = {
                restarting = true
                backend.restartProviderChats(p.id) { restarted, busy, err ->
                    restarting = false
                    savedProvider = null
                    val msg = err?.let { "无法重启：$it" } ?: buildString {
                        append(if (restarted == 0) "没有正在运行的聊天需要重启" else "已重启 $restarted 个聊天")
                        if (busy > 0) append("；还有 $busy 个正在回复，等它们结束后再重启")
                    }
                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                }
            }
        )
    }

    toDelete?.let { p ->
        DsConfirmDialog(
            title = stringResource(R.string.claude_providers_page_remove, p.name.toString()),
            message = stringResource(R.string.claude_providers_page_its_key_headers_and_models_are_removed),
            confirmLabel = stringResource(R.string.browser_screen_remove),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = { backend.deleteProvider(p.id); toDelete = null },
            onDismiss = { toDelete = null }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProviderCard(
    p: ClaudeProvider,
    testing: Boolean,
    result: ClaudeProviderTestResult?,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onTest: () -> Unit
) {
    val muted = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
    var expanded by remember(p.id) { mutableStateOf(false) }
    ClaudeCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(p.name, style = AntiGemDesign.typography.rowTitle)
                Text(p.base_url, fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            DsIconButton(icon = Icons.Outlined.Edit, label = stringResource(R.string.chat_screen_edit), onClick = onEdit)
            DsIconButton(icon = Icons.Outlined.Delete, label = stringResource(R.string.browser_screen_remove), tint = QuotaRed.copy(alpha = 0.8f), onClick = onDelete)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            p.api_key_hint?.let { Badge(stringResource(R.string.claude_providers_page_key, it.toString())) }
            Badge(if (p.auth_mode == "x-api-key") "x-api-key" else stringResource(R.string.claude_providers_page_bearer_token))
            Badge(if (p.thinking_budget > 0) stringResource(R.string.claude_providers_page_thinking, (tokenLabel(p.thinking_budget.toLong())).toString()) else stringResource(R.string.claude_providers_page_no_thinking_budget))
            if (p.headers.isNotEmpty()) Badge(stringResource(R.string.claude_providers_page_header, p.headers.size.toString(), (if (p.headers.size == 1) "" else "s").toString()))
            if (p.extra_env.isNotEmpty()) Badge(stringResource(R.string.claude_providers_page_env, p.extra_env.size.toString()))
            if (p.timeout_sec > 0) Badge(stringResource(R.string.claude_providers_page_s_timeout, p.timeout_sec.toString()))
            if (p.disable_betas) Badge(stringResource(R.string.claude_providers_page_no_betas))
        }
        Spacer(Modifier.size(8.dp))
        Text(stringResource(R.string.claude_providers_page_models, p.models.size.toString()), fontWeight = FontWeight.SemiBold, fontSize = 12.5.sp)
        if (p.models.isEmpty()) {
            Text(stringResource(R.string.claude_providers_page_none_yet_open_edit_to_add_model), style = AntiGemDesign.typography.rowSubtitle, color = muted)
        }
        (if (expanded) p.models else p.models.take(5)).forEach { m ->
            Column(Modifier.padding(vertical = 3.dp)) {
                Text(m.name?.takeIf { it.isNotBlank() } ?: m.id, fontSize = 13.sp)
                Text(
                    listOfNotNull(m.id.takeIf { !m.name.isNullOrBlank() }, m.contextLabel(p) ?: "上下文未知", m.thinkingLabel(p)).joinToString(" · "),
                    fontSize = 10.5.sp, fontFamily = FontFamily.Monospace, color = muted
                )
            }
        }
        if (p.models.size > 5) {
            DsButton(
                text = if (expanded) stringResource(R.string.claude_providers_page_show_fewer) else stringResource(R.string.claude_providers_page_show_all, p.models.size.toString()),
                onClick = { expanded = !expanded },
                kind = DsButtonKind.TEXT,
                contentColor = AppColors.primary
            )
        }
        DsButton(
            text = stringResource(R.string.claude_providers_page_test_connection),
            onClick = onTest,
            kind = DsButtonKind.TEXT,
            enabled = !testing,
            loading = testing,
            leadingIcon = Icons.Outlined.NetworkCheck,
            contentColor = AppColors.primary
        )
        result?.let { TestResultView(it) }
    }
}

@Composable
private fun Badge(text: String) {
    Text(
        text, fontSize = 10.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
        modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f)).padding(horizontal = 7.dp, vertical = 3.dp)
    )
}

@Composable
private fun TestResultView(r: ClaudeProviderTestResult) {
    val color = if (r.ok) QuotaGreen else QuotaRed
    Surface(shape = RoundedCornerShape(10.dp), color = color.copy(alpha = 0.1f), border = BorderStroke(1.dp, color.copy(alpha = 0.35f)), modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.Top) {
            Icon(if (r.ok) Icons.Outlined.CheckCircle else Icons.Outlined.ErrorOutline, null, tint = color, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (r.ok) {
                    Text(stringResource(R.string.claude_providers_page_connected_ms, r.latency_ms.toString()), fontWeight = FontWeight.SemiBold, fontSize = 12.5.sp)
                    Text(stringResource(R.string.claude_providers_page_answered, r.model.toString(), (if (r.reply.isNotBlank()) ": \"${r.reply.take(60)}\"" else "").toString()), fontSize = 11.5.sp)
                } else {
                    Text(stringResource(R.string.claude_providers_page_connection_failed), fontWeight = FontWeight.SemiBold, fontSize = 12.5.sp)
                    Text(r.error, fontSize = 11.5.sp)
                    if (r.hint.isNotBlank()) Text(r.hint, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f))
                }
                if (r.url.isNotBlank()) Text(r.url, fontSize = 10.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f))
            }
        }
    }
}

// ---------------------------------------------------------------- editor

/** "128k" / "1.5m" / "200000" → tokens; blank → 0; null when it is not a number. */
private fun parseTokens(text: String): Long? {
    val t = text.trim().lowercase().replace(",", "").replace("_", "")
    if (t.isEmpty()) return 0
    val mult = when {
        t.endsWith("m") -> 1_000_000.0
        t.endsWith("k") -> 1000.0
        else -> 1.0
    }
    val n = t.trimEnd('k', 'm').toDoubleOrNull() ?: return null
    return (n * mult).toLong().takeIf { it >= 0 }
}

private fun headersText(h: Map<String, String>) = h.entries.joinToString("\n") { "${it.key}: ${it.value}" }
private fun envText(e: Map<String, String>) = e.entries.joinToString("\n") { "${it.key}=${it.value}" }

private fun parsePairs(text: String, separator: Char, what: String): Pair<Map<String, String>, String?> {
    val out = linkedMapOf<String, String>()
    text.lines().map { it.trim() }.filter { it.isNotEmpty() }.forEach { line ->
        val i = line.indexOf(separator)
        if (i <= 0) return emptyMap<String, String>() to "$what：\"$line\" 应写成 NAME$separator${if (separator == ':') " value" else "value"}"
        out[line.substring(0, i).trim()] = line.substring(i + 1).trim()
    }
    return out to null
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun ProviderEditor(
    initial: ClaudeProvider,
    backend: ClaudeChatBackend,
    note: String?,
    onDismiss: () -> Unit,
    onSave: (ClaudeProvider, (String?) -> Unit) -> Unit
) {
    val isNew = initial.id.isBlank()
    val context = LocalContext.current
    val muted = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
    var name by remember { mutableStateOf(initial.name) }
    var baseUrl by remember { mutableStateOf(initial.base_url) }
    var key by remember { mutableStateOf("") }
    var authMode by remember { mutableStateOf(initial.auth_mode.ifBlank { "bearer" }) }
    var modelsUrl by remember { mutableStateOf(initial.models_url) }
    var smallModel by remember { mutableStateOf(initial.small_model) }
    var models by remember { mutableStateOf(initial.models) }
    var sendThinking by remember { mutableStateOf(initial.thinking_budget > 0) }
    var budgetText by remember { mutableStateOf(if (initial.thinking_budget > 0) initial.thinking_budget.toString() else "16000") }
    var timeoutText by remember { mutableStateOf(if (initial.timeout_sec > 0) initial.timeout_sec.toString() else "") }
    var disableBetas by remember { mutableStateOf(initial.disable_betas) }
    // blank = the default (3), 0 = never retry, 1..10
    var retriesText by remember { mutableStateOf(if (initial.max_retries > 0) initial.max_retries.toString() else if (initial.max_retries < 0) "0" else "") }
    var defaultCtxText by remember { mutableStateOf(if (initial.default_context > 0) initial.default_context.toString() else "") }
    var defaultOutText by remember { mutableStateOf(if (initial.default_max_output > 0) initial.default_max_output.toString() else "") }
    var headers by remember { mutableStateOf(headersText(initial.headers)) }
    var env by remember { mutableStateOf(envText(initial.extra_env)) }
    var newModel by remember { mutableStateOf("") }
    var freeOnly by remember { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<ClaudeProviderTestResult?>(null) }
    var fetching by remember { mutableStateOf(false) }
    var fetched by remember { mutableStateOf<List<ClaudeProviderModel>?>(null) }
    var fetchRaw by remember { mutableStateOf<ClaudeFetchRaw?>(null) }
    var fetchError by remember { mutableStateOf<String?>(null) }
    var fetchNote by remember { mutableStateOf<String?>(null) }
    var showRaw by remember { mutableStateOf(false) }
    var mapping by remember { mutableStateOf(initial.models_map) }
    var showMapping by remember { mutableStateOf(false) }
    var editingModel by remember { mutableStateOf<ClaudeProviderModel?>(null) }
    val openRouter = baseUrl.contains("openrouter.ai")
    // the provider-level defaults as typed so far: model rows and the model editor resolve their labels against it
    val draft = initial.copy(
        default_context = parseTokens(defaultCtxText) ?: 0,
        default_max_output = parseTokens(defaultOutText) ?: 0,
        thinking_budget = if (sendThinking) budgetText.trim().toIntOrNull() ?: 0 else 0
    )

    /** The provider as the form shows it, or the first problem with it. */
    fun build(map: ClaudeModelsMapping? = mapping): Pair<ClaudeProvider?, String?> {
        val (h, hErr) = parsePairs(headers, ':', "请求头")
        if (hErr != null) return null to hErr
        val (e, eErr) = parsePairs(env, '=', "环境变量")
        if (eErr != null) return null to eErr
        val budget = if (sendThinking) budgetText.trim().toIntOrNull() else 0
        if (budget == null || (budget != 0 && budget < 1024)) return null to "思考预算必须是至少 1024 的数字"
        val timeout = if (timeoutText.isBlank()) 0 else timeoutText.trim().toIntOrNull() ?: return null to "超时必须是秒数"
        val retriesRaw = retriesText.trim().toIntOrNull()
        if (retriesText.isNotBlank() && (retriesRaw == null || retriesRaw !in 0..10)) return null to "重试次数必须是 0 到 10 的数字"
        // 0 (blank) = the default, -1 = never retry
        val retries: Int = when {
            retriesText.isBlank() -> 0
            retriesRaw == 0 -> -1
            else -> retriesRaw ?: 0
        }
        val defCtx = parseTokens(defaultCtxText) ?: return null to "默认上下文窗口必须是数字，例如 128k"
        val defOut = parseTokens(defaultOutText) ?: return null to "默认最大输出必须是数字，例如 8k"
        return initial.copy(
            name = name, base_url = baseUrl, api_key = key.ifBlank { null }, auth_mode = authMode,
            models_url = if (openRouter) "" else modelsUrl, small_model = smallModel, models = models,
            headers = h, extra_env = e, timeout_sec = timeout, thinking_budget = budget, disable_betas = disableBetas,
            default_context = defCtx, default_max_output = defOut, models_map = map, max_retries = retries
        ) to null
    }

    /** Fetches the provider's model list with the form's values; [map] overrides the saved field mapping (Apply & fetch). */
    fun runFetch(map: ClaudeModelsMapping? = mapping) {
        val (p, err) = build(map)
        if (p == null) {
            error = err
            return
        }
        error = null
        fetchError = null
        fetchNote = null
        fetching = true
        backend.fetchFormModels(p, freeOnly = openRouter && freeOnly) { out ->
            fetching = false
            fetchRaw = out.raw
            fetchError = out.error
            when {
                out.error != null -> Unit
                out.models.isNotEmpty() -> {
                    fetched = out.models
                    out.raw?.paging_error?.takeIf { it.isNotBlank() }?.let {
                        Toast.makeText(context, "只读取了列表的一部分（$it）", Toast.LENGTH_LONG).show()
                    }
                }
                else -> {
                    val raw = out.raw
                    fetchNote = if (raw != null && raw.entries > 0) {
                        "服务端列出了 ${raw.entries} 条记录，但一条都用不了（没有可用的 id" +
                            (if (openRouter && freeOnly) "，或被「只取免费模型」筛掉了" else "") +
                            "）。打开字段映射，选一下 id 字段。"
                    } else {
                        "服务端有响应${raw?.status?.takeIf { it > 0 }?.let { "（HTTP $it）" }.orEmpty()}，但读不到任何模型。" +
                            "如果原始响应里确实有模型，打开字段映射指过去；否则问题在提供商那边" +
                            "（账号为空、权限不足或请求头不对）。"
                    }
                }
            }
        }
    }

    fun runTest(model: String) {
        val (p, err) = build()
        if (p == null) {
            testResult = ClaudeProviderTestResult(error = err.orEmpty())
            return
        }
        testing = true
        testResult = null
        backend.testProvider(p, model) { res ->
            testing = false
            testResult = res
        }
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    DsIconButton(icon = Icons.Outlined.Close, label = stringResource(R.string.accounts_ui_close), onClick = onDismiss)
                    Text(if (isNew) stringResource(R.string.claude_providers_page_add_provider) else stringResource(R.string.claude_providers_page_edit, initial.name.toString()), fontWeight = FontWeight.Bold, fontSize = 17.sp, modifier = Modifier.weight(1f))
                    DsButton(
                        text = if (saving) stringResource(R.string.claude_providers_page_saving) else stringResource(R.string.claude_providers_page_save),
                        kind = DsButtonKind.TEXT,
                        enabled = !saving && name.isNotBlank() && baseUrl.isNotBlank() && (!isNew || key.isNotBlank()),
                        loading = saving,
                        contentColor = AppColors.primary,
                        onClick = {
                            val (p, err) = build()
                            if (p == null) {
                                error = err
                                return@DsButton
                            }
                            saving = true
                            error = null
                            onSave(p) { e ->
                                saving = false
                                error = e
                            }
                        }
                    )
                }
                DsHairlineDivider()
                Column(
                    Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    note?.let { Text(it, fontSize = 12.sp, color = muted) }
                    error?.let { Text(it, fontSize = 12.5.sp, color = QuotaRed, fontWeight = FontWeight.SemiBold) }

                    // ---- connection
                    EditorSection("连接", "聊天把请求发到哪里，以及怎样鉴权。") {
                        DsTextField(value = name, onValueChange = { name = it }, label = stringResource(R.string.browser_screen_name), modifier = Modifier.fillMaxWidth())
                        DsTextField(
                            value = baseUrl,
                            onValueChange = { baseUrl = it },
                            label = stringResource(R.string.claude_providers_page_base_url),
                            placeholder = "https://api.example.com/anthropic",
                            supportingText = stringResource(R.string.claude_providers_page_claude_code_calls_base_url_v1_messages),
                            modifier = Modifier.fillMaxWidth()
                        )
                        DsPasswordField(
                            value = key,
                            onValueChange = { key = it },
                            label = stringResource(R.string.claude_providers_page_api_key),
                            showDescription = "显示",
                            hideDescription = "隐藏",
                            supportingText = if (isNew) "sk-…" else stringResource(R.string.claude_providers_page_unchanged, (initial.api_key_hint ?: "saved").toString()),
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text(stringResource(R.string.claude_providers_page_how_the_key_is_sent), fontSize = 12.sp, color = muted)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("bearer" to "Bearer 令牌", "x-api-key" to "x-api-key 请求头").forEach { (mode, label) ->
                                FilterChip(
                                    selected = authMode == mode, onClick = { authMode = mode }, label = { Text(label) },
                                    colors = FilterChipDefaults.filterChipColors(selectedContainerColor = AppColors.primary.copy(alpha = 0.2f))
                                )
                            }
                        }
                        Text(
                            if (authMode == "bearer") stringResource(R.string.claude_providers_page_authorization_bearer_key_anthropic_auth_token_used)
                            else stringResource(R.string.claude_providers_page_x_api_key_key_anthropic_api_key),
                            fontSize = 11.sp, color = muted
                        )
                        DsButton(
                            text = stringResource(R.string.claude_providers_page_test_connection),
                            onClick = { runTest(models.firstOrNull()?.id ?: newModel.trim()) },
                            kind = DsButtonKind.OUTLINE,
                            enabled = !testing && baseUrl.isNotBlank(),
                            loading = testing,
                            leadingIcon = Icons.Outlined.NetworkCheck
                        )
                        Text(
                            stringResource(R.string.claude_providers_page_sends_one_short_message_to_with_these, (models.firstOrNull()?.id ?: "下面输入的模型 ID").toString()),
                            fontSize = 11.sp, color = muted
                        )
                        testResult?.let { TestResultView(it) }
                    }

                    // ---- models
                    EditorSection("模型（${models.size}）", "这些会出现在聊天的模型选择器里。填好上下文窗口，上下文标签和自动压缩才准确。") {
                        if (!openRouter) {
                            DsTextField(
                                value = modelsUrl,
                                onValueChange = { modelsUrl = it },
                                label = stringResource(R.string.claude_providers_page_models_url_optional),
                                placeholder = "https://api.example.com/v1/models",
                                modifier = Modifier.fillMaxWidth()
                            )
                        } else {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                DsSwitch(checked = freeOnly, onCheckedChange = { freeOnly = it })
                                Spacer(Modifier.width(10.dp))
                                Text(stringResource(R.string.claude_providers_page_only_free_models_that_can_call_tools), fontSize = 12.5.sp)
                            }
                        }
                        val canFetch = openRouter || modelsUrl.isNotBlank()
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            DsButton(
                                text = stringResource(R.string.claude_providers_page_fetch_the_provider_s_list),
                                onClick = { runFetch() },
                                kind = DsButtonKind.OUTLINE,
                                enabled = canFetch && !fetching && baseUrl.isNotBlank(),
                                loading = fetching,
                                leadingIcon = Icons.Outlined.CloudDownload
                            )
                            Spacer(Modifier.width(4.dp))
                            fetchRaw?.let { raw ->
                                DsIconButton(
                                    icon = Icons.Outlined.Code,
                                    label = stringResource(R.string.claude_providers_page_show_the_raw_response),
                                    tint = if (raw.status in 200..299) AppColors.primary else QuotaAmber,
                                    onClick = { showRaw = true }
                                )
                            }
                        }
                        DsButton(
                            text = if (mapping == null) stringResource(R.string.claude_providers_page_field_mapping_pagination) else stringResource(R.string.claude_providers_page_field_mapping_pagination_customised),
                            onClick = { showMapping = true },
                            kind = DsButtonKind.TEXT,
                            enabled = canFetch,
                            contentColor = AppColors.primary
                        )
                        fetchError?.let { msg ->
                            Surface(shape = RoundedCornerShape(10.dp), color = QuotaRed.copy(alpha = 0.1f), border = BorderStroke(1.dp, QuotaRed.copy(alpha = 0.35f)), modifier = Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(stringResource(R.string.claude_providers_page_could_not_fetch_the_models), fontWeight = FontWeight.SemiBold, fontSize = 12.5.sp)
                                    Text(msg, fontSize = 11.5.sp)
                                }
                            }
                        }
                        fetchNote?.let { msg ->
                            Surface(shape = RoundedCornerShape(10.dp), color = QuotaAmber.copy(alpha = 0.1f), border = BorderStroke(1.dp, QuotaAmber.copy(alpha = 0.4f)), modifier = Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(stringResource(R.string.claude_providers_page_no_models_to_add), fontWeight = FontWeight.SemiBold, fontSize = 12.5.sp)
                                    Text(msg, fontSize = 11.5.sp)
                                }
                            }
                        }
                        if (!canFetch) Text(stringResource(R.string.claude_providers_page_set_a_models_url_to_fetch_the), fontSize = 11.sp, color = muted)
                        if (isNew && key.isBlank() && canFetch) Text(stringResource(R.string.claude_providers_page_enter_the_api_key_first), fontSize = 11.sp, color = muted)

                        models.forEach { m ->
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f).clickable { editingModel = m }.padding(vertical = 4.dp)) {
                                    Text(m.name?.takeIf { it.isNotBlank() } ?: m.id, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        listOfNotNull(
                                            m.id.takeIf { !m.name.isNullOrBlank() },
                                            m.contextLabel(draft) ?: "上下文未知（点击设置）",
                                            m.thinkingLabel(draft),
                                            "支持推理".takeIf { m.can_think }
                                        ).joinToString(" · "),
                                        fontSize = 10.5.sp, fontFamily = FontFamily.Monospace,
                                        color = if (m.contextLabel(draft) != null) muted else QuotaAmber, maxLines = 1, overflow = TextOverflow.Ellipsis
                                    )
                                }
                                DsButton(
                                    text = stringResource(R.string.claude_providers_page_test),
                                    onClick = { runTest(m.id) },
                                    kind = DsButtonKind.TEXT,
                                    enabled = !testing,
                                    contentColor = AppColors.primary
                                )
                                DsIconButton(icon = Icons.Outlined.Edit, label = stringResource(R.string.claude_providers_page_edit_model), iconSize = 16.dp, modifier = Modifier.size(32.dp), onClick = { editingModel = m })
                                DsIconButton(icon = Icons.Outlined.Close, label = stringResource(R.string.claude_providers_page_remove_model), iconSize = 16.dp, modifier = Modifier.size(32.dp), onClick = { models = models - m })
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            DsTextField(
                                value = newModel,
                                onValueChange = { newModel = it },
                                placeholder = "模型 ID，例如 kimi-k2-0905-preview",
                                modifier = Modifier.weight(1f)
                            )
                            DsIconButton(
                                icon = Icons.Outlined.Add,
                                label = stringResource(R.string.claude_providers_page_add_model),
                                tint = AppColors.primary,
                                enabled = newModel.isNotBlank() && newModel.none { it.isWhitespace() } && models.none { it.id == newModel.trim() },
                                onClick = {
                                    models = models + ClaudeProviderModel(newModel.trim())
                                    newModel = ""
                                }
                            )
                        }
                    }

                    // ---- behaviour
                    EditorSection("行为", "此提供商上的聊天如何运行。") {
                        ModelIdField(
                            value = smallModel, onValueChange = { smallModel = it }, models = models,
                            label = "后台模型（可选）", placeholder = "用于标题与摘要；默认使用聊天自身的模型"
                        )
                        Text(
                            stringResource(R.string.claude_providers_page_sonnet_opus_and_subagent_requests_are_always),
                            fontSize = 11.sp, color = muted
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(stringResource(R.string.claude_providers_page_send_a_thinking_budget), fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                                Text(
                                    stringResource(R.string.claude_providers_page_off_thinking_in_the_chat_never_sends),
                                    fontSize = 11.sp, color = muted
                                )
                            }
                            DsSwitch(checked = sendThinking, onCheckedChange = { sendThinking = it })
                        }
                        if (sendThinking) {
                            DsTextField(
                                value = budgetText,
                                onValueChange = { budgetText = it.filter(Char::isDigit) },
                                label = stringResource(R.string.claude_providers_page_thinking_budget_tokens),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        Text(
                            stringResource(R.string.claude_providers_page_this_is_the_provider_s_default_any),
                            fontSize = 11.sp, color = muted
                        )
                        Text(stringResource(R.string.claude_providers_page_defaults_for_models_without_their_own_size), fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                        DsTextField(
                            value = defaultCtxText,
                            onValueChange = { defaultCtxText = it },
                            label = stringResource(R.string.claude_providers_page_default_context_window),
                            isError = parseTokens(defaultCtxText) == null,
                            placeholder = stringResource(R.string.claude_providers_page_e_g_128k_blank_unknown),
                            modifier = Modifier.fillMaxWidth()
                        )
                        DsTextField(
                            value = defaultOutText,
                            onValueChange = { defaultOutText = it },
                            label = stringResource(R.string.claude_providers_page_default_max_output),
                            isError = parseTokens(defaultOutText) == null,
                            placeholder = stringResource(R.string.claude_providers_page_e_g_8k_blank_unknown),
                            modifier = Modifier.fillMaxWidth()
                        )
                        DsTextField(
                            value = timeoutText,
                            onValueChange = { timeoutText = it.filter(Char::isDigit) },
                            label = stringResource(R.string.claude_providers_page_request_timeout_seconds_optional),
                            placeholder = stringResource(R.string.claude_providers_page_default),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.fillMaxWidth()
                        )
                        DsTextField(
                            value = retriesText,
                            onValueChange = { retriesText = it.filter(Char::isDigit) },
                            label = stringResource(R.string.claude_providers_page_retries_when_a_request_fails_0_10),
                            placeholder = stringResource(R.string.claude_providers_page_default_3),
                            supportingText = stringResource(R.string.claude_providers_page_rate_limits_rejected_keys_and_network_errors),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(stringResource(R.string.claude_providers_page_disable_experimental_betas), fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                                Text(stringResource(R.string.claude_providers_page_turn_on_if_the_provider_answers_400), fontSize = 11.sp, color = muted)
                            }
                            DsSwitch(checked = disableBetas, onCheckedChange = { disableBetas = it })
                        }
                    }

                    // ---- advanced
                    EditorSection("高级", "为这个提供商上的聊天附加请求头和环境变量。") {
                        DsTextField(
                            value = headers,
                            onValueChange = { headers = it },
                            label = stringResource(R.string.claude_providers_page_headers_one_per_line),
                            singleLine = false,
                            minLines = 2,
                            maxLines = 6,
                            placeholder = stringResource(R.string.claude_providers_page_x_title_antigem_http_referer_https_example),
                            modifier = Modifier.fillMaxWidth()
                        )
                        DsTextField(
                            value = env,
                            onValueChange = { env = it },
                            label = stringResource(R.string.claude_providers_page_environment_name_value_one_per_line),
                            singleLine = false,
                            minLines = 2,
                            maxLines = 6,
                            placeholder = "CLAUDE_CODE_MAX_OUTPUT_TOKENS=8192",
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text(stringResource(R.string.claude_providers_page_these_win_over_everything_above_so_they), fontSize = 11.sp, color = muted)
                    }
                    Text(stringResource(R.string.claude_providers_page_changes_apply_the_next_time_a_chat), fontSize = 11.sp, color = muted)
                }
            }
        }
    }

    editingModel?.let { m ->
        ModelEditDialog(m, draft, onDismiss = { editingModel = null }) { updated ->
            models = models.map { if (it.id == m.id) updated else it }
            editingModel = null
        }
    }

    if (showRaw) fetchRaw?.let { raw -> RawResponseDialog(raw, onDismiss = { showRaw = false }) }

    if (showMapping) {
        ModelsMappingDialog(
            raw = fetchRaw, initial = mapping ?: ClaudeModelsMapping(),
            onDismiss = { showMapping = false }
        ) { chosen ->
            val saved = chosen.takeIf { it != ClaudeModelsMapping() }
            mapping = saved
            showMapping = false
            runFetch(saved)
        }
    }

    fetched?.let { list ->
        FetchedModelsDialog(initial.name.ifBlank { name }, list, models, onDismiss = { fetched = null }) { picked ->
            // fill in sizes the saved models lack, then add the new ones
            val bySize = list.associateBy { it.id }
            models = models.map { m ->
                val f = bySize[m.id]
                if (f != null && (m.context_length == 0L || (f.can_think && !m.can_think))) {
                    m.copy(
                        context_length = m.context_length.takeIf { it > 0 } ?: f.context_length,
                        max_output_tokens = m.max_output_tokens.takeIf { it > 0 } ?: f.max_output_tokens,
                        can_think = m.can_think || f.can_think
                    )
                } else m
            } + picked.filter { p -> models.none { it.id == p.id } }
            fetched = null
        }
    }
}

@Composable
private fun EditorSection(title: String, subtitle: String, content: @Composable () -> Unit) {
    ClaudeCard {
        Text(title, style = AntiGemDesign.typography.rowTitle)
        Text(subtitle, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f))
        Column(Modifier.padding(top = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ModelEditDialog(model: ClaudeProviderModel, provider: ClaudeProvider, onDismiss: () -> Unit, onSave: (ClaudeProviderModel) -> Unit) {
    val muted = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
    var name by remember { mutableStateOf(model.name.orEmpty()) }
    var ctx by remember { mutableStateOf(if (model.context_length > 0) model.context_length.toString() else "") }
    var out by remember { mutableStateOf(if (model.max_output_tokens > 0) model.max_output_tokens.toString() else "") }
    var thinkMode by remember { mutableStateOf(model.thinking_mode) }
    var budgetText by remember { mutableStateOf(if (model.thinking_budget > 0) model.thinking_budget.toString() else "16000") }
    val ctxValue = parseTokens(ctx)
    val outValue = parseTokens(out)
    val budget = budgetText.trim().toIntOrNull()
    val budgetOk = thinkMode != "budget" || (budget != null && budget >= 1024)
    val inherited = if (provider.thinking_budget > 0) "思考预算：${tokenLabel(provider.thinking_budget.toLong())}" else "不设思考预算"
    DsConfirmDialog(
        title = model.id,
        confirmLabel = "确定",
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        confirmEnabled = ctxValue != null && outValue != null && budgetOk,
        onDismiss = onDismiss,
        onConfirm = {
            onSave(
                model.copy(
                    name = name.trim().ifBlank { null }, context_length = ctxValue ?: 0, max_output_tokens = outValue ?: 0,
                    thinking_mode = thinkMode, thinking_budget = if (thinkMode == "budget") budget ?: 0 else 0
                )
            )
        }
    ) {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            DsTextField(value = name, onValueChange = { name = it }, label = stringResource(R.string.claude_providers_page_display_name_optional), modifier = Modifier.fillMaxWidth())
            DsTextField(
                value = ctx,
                onValueChange = { ctx = it },
                label = stringResource(R.string.claude_providers_page_context_window_tokens),
                isError = ctxValue == null,
                placeholder = if (provider.default_context > 0) stringResource(R.string.claude_providers_page_default_2, (tokenLabel(provider.default_context)).toString()) else "例如 128k、200000、1m",
                supportingText = stringResource(R.string.claude_providers_page_used_by_the_context_chip_and_for),
                modifier = Modifier.fillMaxWidth()
            )
            DsTextField(
                value = out,
                onValueChange = { out = it },
                label = stringResource(R.string.claude_providers_page_max_output_tokens_optional),
                isError = outValue == null,
                placeholder = if (provider.default_max_output > 0) stringResource(R.string.claude_providers_page_default_2, (tokenLabel(provider.default_max_output)).toString()) else stringResource(R.string.claude_providers_page_e_g_8k),
                modifier = Modifier.fillMaxWidth()
            )
            Text(stringResource(R.string.claude_chat_controls_thinking), fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
            if (model.can_think) Text(stringResource(R.string.claude_providers_page_the_provider_s_model_list_says_this), fontSize = 11.sp, color = muted)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("" to "跟随提供商", "off" to "从不发送", "budget" to "自定义预算").forEach { (mode, label) ->
                    FilterChip(
                        selected = thinkMode == mode, onClick = { thinkMode = mode }, label = { Text(label) },
                        colors = FilterChipDefaults.filterChipColors(selectedContainerColor = AppColors.primary.copy(alpha = 0.2f))
                    )
                }
            }
            if (thinkMode == "") Text(stringResource(R.string.claude_providers_page_inherits_the_provider, inherited.toString()), fontSize = 11.sp, color = muted)
            if (thinkMode == "off") Text(stringResource(R.string.claude_providers_page_thinking_in_the_chat_never_sends_a), fontSize = 11.sp, color = muted)
            if (thinkMode == "budget") {
                DsTextField(
                    value = budgetText,
                    onValueChange = { budgetText = it.filter(Char::isDigit) },
                    label = stringResource(R.string.claude_providers_page_thinking_budget_tokens),
                    isError = !budgetOk,
                    supportingText = stringResource(R.string.claude_providers_page_at_least_1024_sent_when_thinking_is),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

@Composable
private fun FetchedModelsDialog(
    providerName: String,
    models: List<ClaudeProviderModel>,
    current: List<ClaudeProviderModel>,
    onDismiss: () -> Unit,
    onAdd: (List<ClaudeProviderModel>) -> Unit
) {
    val existing = remember(current) { current.map { it.id }.toSet() }
    var picked by remember { mutableStateOf(models.map { it.id }.filter { it !in existing }.toSet()) }
    var query by remember { mutableStateOf("") }
    val shown = models.filter { query.isBlank() || it.id.contains(query, true) || it.name.orEmpty().contains(query, true) }
    DsConfirmDialog(
        title = stringResource(R.string.claude_providers_page_models_2, providerName.toString(), models.size.toString()),
        confirmLabel = if (picked.isEmpty()) stringResource(R.string.claude_providers_page_update_sizes) else stringResource(R.string.claude_providers_page_add, picked.size.toString()),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        onConfirm = { onAdd(models.filter { it.id in picked }) },
        onDismiss = onDismiss
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (models.size > 8) {
                DsTextField(value = query, onValueChange = { query = it }, placeholder = stringResource(R.string.browser_screen_search), modifier = Modifier.fillMaxWidth())
            }
            Row {
                DsButton(text = stringResource(R.string.claude_providers_page_select_all), kind = DsButtonKind.TEXT, onClick = { picked = picked + shown.map { it.id }.filter { it !in existing } })
                DsButton(text = stringResource(R.string.claude_providers_page_none), kind = DsButtonKind.TEXT, onClick = { picked = picked - shown.map { it.id }.toSet() })
            }
            LazyColumn(Modifier.heightIn(max = 380.dp)) {
                items(shown, key = { it.id }) { m ->
                    val added = m.id in existing
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                            .clickable(enabled = !added) { picked = if (m.id in picked) picked - m.id else picked + m.id },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        DsCheckbox(checked = added || m.id in picked, onCheckedChange = null, enabled = !added)
                        Spacer(Modifier.width(6.dp))
                        Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
                            Text(m.name?.takeIf { it.isNotBlank() } ?: m.id, fontSize = 13.sp)
                            Text(
                                listOfNotNull(m.id, m.contextLabel(), "支持推理".takeIf { m.can_think }, "已添加".takeIf { added }).joinToString(" · "),
                                fontSize = 10.5.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
                            )
                        }
                    }
                }
            }
        }
    }
}

/** A text field for a model id with a dropdown of the provider's models (typing any id still works). */
@Composable
private fun ModelIdField(
    value: String,
    onValueChange: (String) -> Unit,
    models: List<ClaudeProviderModel>,
    label: String,
    placeholder: String
) {
    var open by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth()) {
        DsTextField(
            value = value,
            onValueChange = onValueChange,
            label = label,
            placeholder = placeholder,
            modifier = Modifier.fillMaxWidth(),
            trailingIcon = if (models.isNotEmpty()) {
                {
                    DsIconButton(
                        icon = Icons.Filled.ArrowDropDown,
                        label = stringResource(R.string.claude_providers_page_choose_from_the_provider_s_models),
                        onClick = { open = !open }
                    )
                }
            } else null
        )
        DsAnchoredPopup(expanded = open, onDismissRequest = { open = false }) {
            DsActionItem(
                text = { Text(stringResource(R.string.claude_providers_page_same_as_the_chat_s_model), fontSize = 13.sp) },
                onClick = { onValueChange(""); open = false }
            )
            models.forEach { m ->
                DsActionItem(
                    text = {
                        Column {
                            Text(m.name?.takeIf { it.isNotBlank() } ?: m.id, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (!m.name.isNullOrBlank()) Text(m.id, fontSize = 10.5.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f))
                        }
                    },
                    onClick = { onValueChange(m.id); open = false }
                )
            }
        }
    }
}

/** The request and the raw answer of a model fetch, so a server problem can be told from an app problem. */
@Composable
private fun RawResponseDialog(raw: ClaudeFetchRaw, onDismiss: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val muted = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
    val verdict = when {
        raw.status == 0 -> "服务端没有响应（网络或 URL 有问题）。"
        raw.status !in 200..299 -> "服务端拒绝了请求（HTTP ${raw.status}）：不是应用这边的问题。"
        raw.entries == 0 -> "服务端返回 HTTP ${raw.status}，没列出任何模型：应用没有可显示的内容。"
        raw.kept < raw.entries -> "服务端列出 ${raw.entries} 条记录，应用保留了 ${raw.kept} 条（其余没有「id」或被过滤了）。"
        else -> "服务端列出 ${raw.entries} 个模型，应用全部保留了。"
    }
    val text = buildString {
        appendLine("GET ${raw.url}")
        raw.request_headers.forEach { appendLine(it) }
        appendLine()
        appendLine("HTTP ${raw.status}")
        append(raw.body)
        if (raw.truncated) append("\n…（已截断）")
    }
    DsConfirmDialog(
        title = stringResource(R.string.claude_providers_page_raw_response),
        confirmLabel = stringResource(R.string.copy_text),
        dismissLabel = stringResource(R.string.accounts_ui_close),
        onConfirm = {
            clipboard.setText(AnnotatedString(text))
            Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
        },
        onDismiss = onDismiss
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(verdict, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
            Text("GET ${raw.url}", fontSize = 11.sp, fontFamily = FontFamily.Monospace)
            raw.request_headers.forEach { Text(it, fontSize = 10.5.sp, fontFamily = FontFamily.Monospace, color = muted) }
            DsHairlineDivider()
            Text(stringResource(R.string.claude_providers_page_http_listed_kept, raw.status.toString(), raw.entries.toString(), raw.kept.toString()), fontSize = 11.sp, color = muted)
            if (raw.pages > 0) {
                Text(
                    stringResource(R.string.claude_providers_page_page_read_pagination, raw.pages.toString(), (if (raw.pages == 1) "" else "s").toString(), (raw.pagination.ifBlank { "无" }).toString()),
                    fontSize = 11.sp, color = muted
                )
            }
            if (raw.paging_error.isNotBlank()) Text(stringResource(R.string.claude_providers_page_stopped_early, raw.paging_error.toString()), fontSize = 11.sp, color = QuotaAmber)
            Text(stringResource(R.string.claude_providers_page_the_body_below_is_the_first_page), fontSize = 10.5.sp, color = muted)
            Surface(shape = RoundedCornerShape(8.dp), color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f), modifier = Modifier.fillMaxWidth().heightIn(max = 300.dp)) {
                Column(Modifier.verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState()).padding(8.dp)) {
                    Text(raw.body.ifBlank { "（空响应体）" } + if (raw.truncated) "\n…（已截断）" else "", fontSize = 10.5.sp, fontFamily = FontFamily.Monospace)
                }
            }
        }
    }
}

/** A text field for a path / name with a dropdown of suggestions (typing anything still works). */
@Composable
private fun SuggestField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    options: List<ClaudeRawKey>,
    placeholder: String = "自动检测",
    autoLabel: String = "自动检测"
) {
    var open by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth()) {
        DsTextField(
            value = value,
            onValueChange = onValueChange,
            label = label,
            placeholder = placeholder,
            modifier = Modifier.fillMaxWidth(),
            trailingIcon = {
                DsIconButton(
                    icon = Icons.Filled.ArrowDropDown,
                    label = stringResource(R.string.claude_providers_page_choose),
                    onClick = { open = !open }
                )
            }
        )
        DsAnchoredPopup(expanded = open, onDismissRequest = { open = false }) {
            DsActionItem(text = { Text(autoLabel, fontSize = 13.sp) }, onClick = { onValueChange(""); open = false })
            options.forEach { o ->
                DsActionItem(
                    text = {
                        Column {
                            Text(o.path.ifBlank { "（顶层）" }, fontSize = 13.sp, fontFamily = FontFamily.Monospace)
                            if (o.sample.isNotBlank()) Text(o.sample, fontSize = 10.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    },
                    onClick = { onValueChange(o.path); open = false }
                )
            }
        }
    }
}

/**
 * Tells the fetch how to read a provider whose model list the app does not understand by itself: where the array is,
 * which field is the id / name / size, and how the pages are chained. Suggestions come from the last fetch's answer.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ModelsMappingDialog(
    raw: ClaudeFetchRaw?,
    initial: ClaudeModelsMapping,
    onDismiss: () -> Unit,
    onApply: (ClaudeModelsMapping) -> Unit
) {
    val muted = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
    var m by remember { mutableStateOf(initial) }
    val lists = raw?.lists.orEmpty()
    val topKeys = raw?.top_keys.orEmpty()
    // the keys of the list being mapped (the chosen path, else the first list found)
    val current = lists.firstOrNull { it.path == m.list_path } ?: lists.firstOrNull()
    val itemKeys = current?.keys.orEmpty()
    var sizeText by remember { mutableStateOf(if (initial.page_size > 0) initial.page_size.toString() else "") }
    DsConfirmDialog(
        title = stringResource(R.string.claude_providers_page_field_mapping_pagination_2),
        confirmLabel = stringResource(R.string.claude_providers_page_apply_fetch),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        onConfirm = { onApply(m) },
        onDismiss = onDismiss
    ) {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                if (raw == null || lists.isEmpty()) stringResource(R.string.claude_providers_page_fetch_once_to_get_suggestions_from_the)
                else stringResource(R.string.claude_providers_page_suggestions_come_from_the_last_answer_leave),
                style = AntiGemDesign.typography.rowSubtitle, color = muted
            )
            Text(stringResource(R.string.claude_providers_page_where_the_models_are), fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
            SuggestField(
                m.list_path, { m = m.copy(list_path = it) }, "列表路径",
                lists.map { ClaudeRawKey(it.path, "${it.count} 项" + if (it.strings) "（ID 为纯文本）" else "") }
            )
            Text(stringResource(R.string.claude_providers_page_fields_of_one_model), fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
            SuggestField(m.id_field, { m = m.copy(id_field = it) }, "ID", itemKeys)
            SuggestField(m.name_field, { m = m.copy(name_field = it) }, "显示名称", itemKeys, "无")
            SuggestField(m.context_field, { m = m.copy(context_field = it) }, "上下文窗口", itemKeys, "无")
            SuggestField(m.max_output_field, { m = m.copy(max_output_field = it) }, "最大输出", itemKeys, "无")
            DsTextField(
                value = m.strip_prefix,
                onValueChange = { m = m.copy(strip_prefix = it) },
                label = stringResource(R.string.claude_providers_page_remove_from_the_start_of_every_id),
                placeholder = stringResource(R.string.claude_providers_page_e_g_models),
                modifier = Modifier.fillMaxWidth()
            )

            Text(stringResource(R.string.claude_providers_page_pagination), fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("" to "自动检测", "none" to "不分页", "cursor" to "游标", "token" to "页令牌", "next_url" to "下一页 URL").forEach { (mode, label) ->
                    FilterChip(
                        selected = m.pagination == mode, onClick = { m = m.copy(pagination = mode) }, label = { Text(label) },
                        colors = FilterChipDefaults.filterChipColors(selectedContainerColor = AppColors.primary.copy(alpha = 0.2f))
                    )
                }
            }
            Text(
                when (m.pagination) {
                    "" -> "从第一次响应里自动判断：has_more + last_id（Anthropic）、nextPageToken / next_page_token（Google），或者一个下一页 URL。" +
                        (raw?.takeIf { it.pages > 0 }?.let { " 上次抓取：${it.pages} 页，${it.pagination.ifBlank { "无" }}。" } ?: "")
                    "none" -> stringResource(R.string.claude_providers_page_only_the_first_page_is_read)
                    "cursor" -> stringResource(R.string.claude_providers_page_while_the_flag_is_true_the_next)
                    "token" -> stringResource(R.string.claude_providers_page_the_next_request_sends_the_token_from)
                    else -> stringResource(R.string.claude_providers_page_the_next_request_goes_to_the_url)
                },
                fontSize = 11.sp, color = muted
            )
            if (m.pagination == "cursor") {
                SuggestField(m.more_field, { m = m.copy(more_field = it) }, "表示还有下一页的字段", topKeys, "has_more")
            }
            if (m.pagination == "cursor" || m.pagination == "token" || m.pagination == "next_url") {
                SuggestField(
                    m.next_field, { m = m.copy(next_field = it) },
                    when (m.pagination) { "cursor" -> "包含最后一个 ID 的字段"; "token" -> "包含下一页令牌的字段"; else -> "包含下一页 URL 的字段" },
                    topKeys, "默认"
                )
            }
            if (m.pagination == "cursor" || m.pagination == "token") {
                DsTextField(
                    value = m.page_param,
                    onValueChange = { m = m.copy(page_param = it) },
                    label = stringResource(R.string.claude_providers_page_query_parameter_to_send_it_in),
                    placeholder = if (m.pagination == "cursor") "after_id" else "page_token",
                    modifier = Modifier.fillMaxWidth()
                )
            }
            if (m.pagination != "none") {
                DsTextField(
                    value = sizeText,
                    onValueChange = { sizeText = it.filter(Char::isDigit); m = m.copy(page_size = sizeText.toIntOrNull() ?: 0) },
                    label = stringResource(R.string.claude_providers_page_page_size_optional),
                    placeholder = stringResource(R.string.claude_providers_page_provider_s_default),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )
                if (m.page_size > 0) {
                    DsTextField(
                        value = m.limit_param,
                        onValueChange = { m = m.copy(limit_param = it) },
                        label = stringResource(R.string.claude_providers_page_parameter_name_for_the_page_size),
                        placeholder = "limit",
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
            Text(stringResource(R.string.claude_providers_page_at_most_100_pages_20_000_models), fontSize = 10.5.sp, color = muted)
            DsButton(
                text = stringResource(R.string.claude_providers_page_reset),
                onClick = { m = ClaudeModelsMapping(); sizeText = "" },
                kind = DsButtonKind.TEXT
            )
        }
    }
}
