package ai.antigem.ui.opencode

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.settings.SettingsDesign
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle

import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.Login
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Devices
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.OpenInBrowser
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsPresetChip
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsPasswordField
import ai.antigem.ui.designsystem.DsSearchField
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.agent.opencode.OpenCodeAuth
import ai.antigem.data.agent.opencode.OpenCodeChatBackend
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.ui.claude.ClaudeCard
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Subscriptions people sign in with most, shown as quick tiles (id → tile title and hint). */
private val QUICK = listOf(
    Triple("openai", "ChatGPT / OpenAI", "ChatGPT Plus / Pro，或 API 密钥"),
    Triple("github-copilot", "GitHub Copilot", "你的 Copilot 订阅"),
    Triple("claude-agent", "Claude 订阅", "复用 Claude Code 的登录"),
    Triple("xai", "SuperGrok / xAI", "Grok 订阅或 API 密钥"),
    Triple("opencode", "OpenCode Zen", "OpenCode Console 账号"),
    Triple("opencode-go", "OpenCode Go", "OpenCode 套餐 · 密钥"),
    Triple("openrouter", "OpenRouter", "几百个模型 · 密钥"),
    Triple("anthropic", "Anthropic API", "Claude 模型 · 密钥")
)

private fun toast(msg: String, ok: Boolean = true) = AppToastHelper.showToast(msg, if (ok) ChatToastType.SUCCESS else ChatToastType.ERROR)

private fun methodIcon(m: OpenCodeAuth.Method): ImageVector = when {
    m.isKey -> Icons.Outlined.Key
    m.isExternal -> DsRoundedIcons.Link
    m.looksLikeDeviceCode -> Icons.Outlined.Devices
    else -> Icons.Outlined.OpenInBrowser
}

private fun methodHint(m: OpenCodeAuth.Method, remote: Boolean): String = when {
    m.isKey -> "粘贴该提供商的 API 密钥" + (m.envNames.firstOrNull()?.let { "（或在服务器上设置 $it）" } ?: "")
    m.isExternal -> "使用服务器上已配置好的凭据"
    m.looksLikeDeviceCode -> "在提供商网站上输入短码 · 任何设备都行"
    remote -> "在浏览器里登录，然后把地址粘贴回这里"
    else -> "在这台手机的浏览器里登录"
}

/** Settings → OpenCode → Providers: connected accounts, quick tiles, every provider, and signing in. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OpenCodeProvidersPage(backend: OpenCodeChatBackend) {
    val scope = rememberCoroutineScope()
    val models by backend.availableModels.collectAsState()
    var integrations by remember { mutableStateOf<List<OpenCodeAuth.Integration>>(emptyList()) }
    var credentials by remember { mutableStateOf<List<OpenCodeAuth.Credential>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var signingIn by remember { mutableStateOf<OpenCodeAuth.Integration?>(null) }
    var showAll by remember { mutableStateOf(false) }

    suspend fun reload() {
        loading = true
        backend.client.integrations().onSuccess { integrations = it; error = null }.onFailure { error = it.message }
        backend.client.credentials().onSuccess { credentials = it }
        loading = false
    }
    LaunchedEffect(Unit) { reload() }
    val byId = integrations.associateBy { it.id }

    ClaudeCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.open_code_providers_page_your_providers), style = AntiGemDesign.typography.rowTitle)
                Text(
                    "用订阅（ChatGPT、GitHub Copilot、SuperGrok、Claude……）或 API 密钥登录。" +
                        "它们的模型随后会出现在模型选择器里；现在可用 ${models.size} 个。",
                    fontSize = 11.5.sp, lineHeight = 15.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                )
            }
            if (loading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = AppColors.primary)
            else DsIconButton(icon = DsRoundedIcons.Refresh, label = stringResource(R.string.agent_sheet_ui_refresh), onClick = { scope.launch { reload() } })
        }
        error?.let { Text(it, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 4.dp)) }

        val connected = integrations.filter { it.connected }
        if (connected.isEmpty() && error == null && !loading) {
            Text(stringResource(R.string.open_code_providers_page_nothing_connected_yet_opencode_s_free_models), fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f), modifier = Modifier.padding(top = 8.dp))
        }
        connected.forEach { integ ->
            DsHairlineDivider(Modifier.padding(vertical = 8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                val providerMark = remember(integ.id, integ.name) {
                    ai.antigem.ui.components.BrandMarks.forProvider(integ.id, integ.name)
                }
                if (providerMark != null) {
                    ai.antigem.ui.components.BrandLogo(
                        spec = providerMark,
                        size = 18.dp,
                        tone = ai.antigem.ui.components.BrandLogoTone.BrandColor
                    )
                    Spacer(Modifier.width(8.dp))
                }
                Text(integ.name, style = AntiGemDesign.typography.rowTitle, modifier = Modifier.weight(1f))
                DsButton(text = stringResource(R.string.open_code_providers_page_add_account), kind = DsButtonKind.TEXT, onClick = { signingIn = integ })
            }
            val creds = credentials.filter { it.integrationId == integ.id }
            integ.connections.forEach { conn ->
                val cred = creds.firstOrNull { it.id == conn.id }
                val active = cred?.active ?: (integ.connections.size == 1)
                Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(if (active) Icons.Outlined.CheckCircle else Icons.AutoMirrored.Outlined.Login, null,
                        tint = if (active) AppColors.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f), modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text(conn.label, fontSize = 12.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            listOfNotNull(
                                when (cred?.type ?: conn.method) { "key" -> "API 密钥"; "oauth" -> "已登录"; else -> cred?.type ?: conn.method },
                                if (active && integ.connections.size > 1) "使用中" else null
                            ).joinToString(" · "),
                            fontSize = 10.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                        )
                    }
                    if (!active && conn.id.startsWith("cred")) {
                        DsButton(
                            text = stringResource(R.string.open_code_providers_page_use_this),
                            kind = DsButtonKind.TEXT,
                            onClick = {
                                scope.launch {
                                    backend.client.activateCredential(conn.id)
                                        .onSuccess { toast("已切换到 ${conn.label}"); backend.refreshModels() }
                                        .onFailure { toast("无法切换：${it.message}", ok = false) }
                                    reload()
                                }
                            }
                        )
                    }
                    if (conn.id.startsWith("cred")) {
                        DsButton(
                            text = stringResource(R.string.agy_cloud_ui_disconnect),
                            kind = DsButtonKind.TEXT,
                            contentColor = MaterialTheme.colorScheme.error,
                            onClick = {
                                scope.launch {
                                    backend.client.removeCredential(conn.id)
                                        .onSuccess { toast("${integ.name} 已断开"); backend.refreshModels() }
                                        .onFailure { toast("无法断开：${it.message}", ok = false) }
                                    reload()
                                }
                            }
                        )
                    }
                }
            }
        }
    }

    ModelsCard(backend)

    ClaudeCard {
        Text(stringResource(R.string.agy_cloud_ui_connect), style = AntiGemDesign.typography.rowTitle)
        Spacer(Modifier.height(8.dp))
        val tiles = QUICK.filter { byId.containsKey(it.first) }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            tiles.chunked(2).forEach { row ->
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { (id, title, hint) ->
                        val integ = byId.getValue(id)
                        ai.antigem.ui.settings.McpPresetTile(
                            name = title, subtitle = hint, icon = Icons.AutoMirrored.Outlined.Login, accent = AppColors.primary,
                            added = integ.connected, addedLabel = "已连接 · 点按可再加一个",
                            modifier = Modifier.weight(1f).fillMaxHeight()
                        ) { signingIn = integ }
                    }
                    if (row.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        DsButton(
            text = stringResource(R.string.open_code_providers_page_all_providers, (integrations.size.takeIf { it > 0 } ?: "").toString()),
            onClick = { showAll = true },
            kind = DsButtonKind.PRIMARY,
            enabled = integrations.isNotEmpty(),
            leadingIcon = DsRoundedIcons.Search,
            modifier = Modifier.fillMaxWidth()
        )
    }

    if (showAll) {
        AllProvidersSheet(integrations.filter { it.signInMethods.isNotEmpty() }, onDismiss = { showAll = false }) {
            showAll = false
            signingIn = it
        }
    }
    signingIn?.let { integ ->
        ProviderSignInSheet(backend, integ, onDismiss = { signingIn = null }) {
            signingIn = null
            backend.refreshModels()
            scope.launch { reload() }
        }
    }
}

/**
 * Every provider that has models (connected accounts, OpenCode's free models, custom endpoints), each with a switch
 * for the whole provider and, opened, a switch per model. Turned-off ones are left out of the model picker; this is
 * kept by the app only, OpenCode itself still has them.
 */
@Composable
private fun ModelsCard(backend: OpenCodeChatBackend) {
    val all by backend.allModels.collectAsState()
    val hiddenModels by backend.hiddenModels.collectAsState()
    val hiddenProviders by backend.hiddenProviders.collectAsState()
    if (all.isEmpty()) return
    val groups = all.groupBy { backend.providerOf(it.id) }.toList().sortedBy { (_, ms) -> ms.first().baseName.lowercase() }
    val expanded = remember { mutableStateMapOf<String, Boolean>() }
    val dim = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)

    ClaudeCard {
        Text(stringResource(R.string.open_code_providers_page_models), style = AntiGemDesign.typography.rowTitle)
        Text(
            stringResource(R.string.open_code_providers_page_turn_providers_or_single_models_off_to),
            fontSize = 11.5.sp, lineHeight = 15.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
        )
        groups.forEach { (providerId, models) ->
            val providerOn = providerId !in hiddenProviders
            val onCount = models.count { it.id !in hiddenModels }
            val open = expanded[providerId] == true
            DsHairlineDivider(Modifier.padding(vertical = 6.dp))
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { expanded[providerId] = !open }.padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    if (open) DsRoundedIcons.Down else DsRoundedIcons.Right, null,
                    tint = dim, modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(6.dp))
                Column(Modifier.weight(1f)) {
                    Text(models.first().baseName, style = AntiGemDesign.typography.rowTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        if (providerOn) stringResource(R.string.open_code_providers_page_of_models_on, onCount.toString(), models.size.toString()) else stringResource(R.string.open_code_providers_page_off_models, models.size.toString()),
                        fontSize = 10.5.sp, color = dim
                    )
                }
                DsSwitch(checked = providerOn, onCheckedChange = { backend.setProviderEnabled(providerId, it) })
            }
            if (open) {
                var query by remember(providerId) { mutableStateOf("") }
                Column(Modifier.padding(start = 24.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        DsButton(text = stringResource(R.string.open_code_providers_page_all_on), kind = DsButtonKind.TEXT, enabled = providerOn, onClick = { backend.setProviderModelsEnabled(providerId, true) })
                        DsButton(text = stringResource(R.string.open_code_providers_page_all_off), kind = DsButtonKind.TEXT, enabled = providerOn, onClick = { backend.setProviderModelsEnabled(providerId, false) })
                    }
                    if (models.size > 12) {
                        DsSearchField(
                            value = query,
                            onValueChange = { query = it },
                            placeholder = stringResource(R.string.open_code_providers_page_search_models, models.size.toString()),
                            clearDescription = stringResource(R.string.accounts_ui_close),
                            modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp)
                        )
                    }
                    // a lazy list of its own height: a provider can have hundreds of models (OpenRouter has over 400)
                    val visible = models.filter { query.isBlank() || it.displayName.contains(query, true) || it.id.contains(query, true) }
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
                        items(visible, key = { it.id }) { m ->
                            Row(Modifier.fillMaxWidth().padding(vertical = 1.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        m.displayName, fontSize = 12.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (providerOn) 1f else 0.45f)
                                    )
                                    Text(m.id.substringAfter('/'), fontSize = 10.sp, color = dim, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                DsSwitch(
                                    checked = m.id !in hiddenModels,
                                    onCheckedChange = { backend.setModelEnabled(m.id, it) },
                                    enabled = providerOn
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AllProvidersSheet(list: List<OpenCodeAuth.Integration>, onDismiss: () -> Unit, onPick: (OpenCodeAuth.Integration) -> Unit) {
    var query by remember { mutableStateOf("") }
    DsBottomSheet(onDismiss = onDismiss, skipPartiallyExpanded = true) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp).padding(bottom = 16.dp).navigationBarsPadding()) {
            Text(stringResource(R.string.open_code_providers_page_connect_a_provider), fontSize = 17.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(10.dp))
            DsSearchField(
                value = query,
                onValueChange = { query = it },
                placeholder = stringResource(R.string.open_code_providers_page_search_providers, list.size.toString()),
                clearDescription = stringResource(R.string.accounts_ui_close),
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(8.dp))
            val shown = list.filter { query.isBlank() || it.name.contains(query, true) || it.id.contains(query, true) }
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 520.dp)) {
                items(shown, key = { it.id }) { integ ->
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { onPick(integ) }.padding(horizontal = 8.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(integ.name, fontSize = 14.sp)
                            Text(
                                integ.signInMethods.joinToString(" · ") { m ->
                                    when { m.isKey -> "密钥"; m.isExternal -> "服务器登录"; else -> "登录" }
                                }.let { s -> s.split(" · ").distinct().joinToString(" · ") },
                                fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                            )
                        }
                        if (integ.connected) DsStatusPill(label = stringResource(R.string.open_code_providers_page_connected), tone = DsStatusTone.SUCCESS)
                    }
                }
            }
        }
    }
}

/**
 * Signing in to one provider: pick the method (when it has several), answer its questions, then the key, the
 * device code, the browser (with the server-mode address step) or the server's own login.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun ProviderSignInSheet(backend: OpenCodeChatBackend, integ: OpenCodeAuth.Integration, onDismiss: () -> Unit, onConnected: () -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val remote = AuthPreferences.currentRemoteMode
    val methods = integ.signInMethods.sortedBy { m ->
        // in server mode the device code works best; on the phone the browser sign-in is as good
        when { m.isOAuth && m.looksLikeDeviceCode -> 0; m.isOAuth -> if (remote) 2 else 0; m.isExternal -> 1; else -> 3 }
    }
    var method by remember { mutableStateOf(methods.singleOrNull()) }
    val answers = remember { mutableStateMapOf<String, String>() }
    var key by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var attempt by remember { mutableStateOf<OpenCodeAuth.Attempt?>(null) }
    var failed by remember { mutableStateOf<String?>(null) }
    var pasted by remember { mutableStateOf("") }
    var now by remember { mutableStateOf(System.currentTimeMillis()) }

    fun finish(msg: String) {
        toast(msg)
        attempt = null
        onConnected()
    }
    // a sign-in left open is cancelled
    DisposableEffect(Unit) {
        onDispose {
            attempt?.let { a -> backend.cancelSignIn(integ.id, a.id) }
        }
    }
    // follow the attempt until OpenCode says it is done
    LaunchedEffect(attempt?.id) {
        val a = attempt ?: return@LaunchedEffect
        while (attempt?.id == a.id) {
            delay(2_000)
            now = System.currentTimeMillis()
            when (val st = backend.client.oauthStatus(integ.id, a.id).getOrNull()) {
                is OpenCodeAuth.AttemptStatus.Complete -> { finish("${integ.name} 已连接"); return@LaunchedEffect }
                is OpenCodeAuth.AttemptStatus.Failed -> { failed = st.message; attempt = null; return@LaunchedEffect }
                else -> Unit
            }
            val exp = a.expiresAt
            if (exp != null && System.currentTimeMillis() > exp) {
                failed = "登录已过期，请重新开始。"
                attempt = null
            }
        }
    }

    DsBottomSheet(onDismiss = onDismiss, skipPartiallyExpanded = true) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp).padding(bottom = 22.dp).navigationBarsPadding()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ai.antigem.ui.agents.AgentMark(ai.antigem.domain.model.AgentKind.OPENCODE, size = 36.dp)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(integ.name, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                    Text(if (integ.connected) stringResource(R.string.open_code_providers_page_add_another_account) else stringResource(R.string.open_code_providers_page_connect_your_account), fontSize = 12.sp, color = AppColors.primary)
                }
            }
            Spacer(Modifier.height(14.dp))

            val m = method
            when {
                // ---- pick a method
                m == null -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (methods.isEmpty()) Text(stringResource(R.string.open_code_providers_page_this_provider_has_no_way_to_sign), fontSize = 13.sp)
                    methods.forEach { opt ->
                        Surface(
                            onClick = { method = opt; failed = null },
                            shape = RoundedCornerShape(14.dp),
                            color = ai.antigem.ui.claude.claudeCardColor(),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.size(36.dp).clip(RoundedCornerShape(10.dp)).background(AppColors.primary.copy(alpha = 0.13f)), contentAlignment = Alignment.Center) {
                                    Icon(methodIcon(opt), null, tint = AppColors.primary, modifier = Modifier.size(19.dp))
                                }
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(OpenCodeAuth.methodTitle(opt), fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                                    Text(methodHint(opt, remote), fontSize = 12.sp, lineHeight = 16.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                                }
                            }
                        }
                    }
                }

                // ---- an attempt is running
                attempt != null -> {
                    val a = attempt!!
                    val code = a.userCode
                    Text(OpenCodeAuth.methodTitle(m), style = AntiGemDesign.typography.rowTitle)
                    Spacer(Modifier.height(10.dp))
                    if (code != null) {
                        Text(stringResource(R.string.open_code_providers_page_enter_this_code_on_the_sign_in), fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f))
                        Spacer(Modifier.height(6.dp))
                        Surface(
                            shape = RoundedCornerShape(14.dp), color = AppColors.primary.copy(alpha = 0.1f),
                            border = BorderStroke(1.dp, AppColors.primary.copy(alpha = 0.4f)), modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(code, fontSize = 26.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, letterSpacing = 2.sp,
                                    modifier = Modifier.weight(1f), textAlign = TextAlign.Center)
                                DsIconButton(
                                    icon = DsRoundedIcons.Copy,
                                    label = stringResource(R.string.code_block_copy_code),
                                    tint = AppColors.primary,
                                    onClick = {
                                        (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Code", code))
                                        toast("代码已复制")
                                    }
                                )
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                    } else if (a.instructions.isNotBlank()) {
                        Text(a.instructions, fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f))
                        Spacer(Modifier.height(10.dp))
                    }
                    DsButton(
                        text = if (code != null) stringResource(R.string.open_code_providers_page_copy_code_open_sign_in_page) else stringResource(R.string.codex_settings_screen_open_sign_in_page),
                        kind = DsButtonKind.PRIMARY,
                        leadingIcon = DsRoundedIcons.External,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            if (code != null) (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Code", code))
                            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(a.url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                                .onFailure { toast("没有可打开该页面的浏览器", ok = false) }
                        }
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = AppColors.primary)
                        Spacer(Modifier.width(8.dp))
                        val left = a.expiresAt?.let { ((it - now) / 1000).coerceAtLeast(0) }
                        Text(
                            "等待你完成登录" + (left?.let { " · 剩余 ${it / 60}:${String.format("%02d", it % 60)}" } ?: ""),
                            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)
                        )
                    }
                    // the provider shows a code to paste back
                    if (a.mode == "code" || a.paste) {
                        Spacer(Modifier.height(12.dp))
                        DsTextField(value = pasted, onValueChange = { pasted = it }, label = stringResource(R.string.open_code_providers_page_code_from_the_provider), modifier = Modifier.fillMaxWidth())
                        Spacer(Modifier.height(6.dp))
                        DsButton(
                            text = stringResource(R.string.claude_login_dialog_submit_code),
                            kind = DsButtonKind.OUTLINE,
                            enabled = pasted.isNotBlank() && !busy,
                            loading = busy,
                            onClick = {
                                busy = true
                                scope.launch {
                                    backend.client.completeOAuth(integ.id, a.id, pasted.trim()).onFailure { failed = it.message }
                                    busy = false
                                }
                            }
                        )
                    } else if (a.returnsToLoopback && remote) {
                        // server mode: the browser lands on this phone's 127.0.0.1; its address goes to the server
                        Spacer(Modifier.height(12.dp))
                        Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f), modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(12.dp)) {
                                Text(stringResource(R.string.open_code_providers_page_after_you_sign_in), fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                                Text(
                                    "浏览器最后会停在一个无法加载的页面（地址以 http://127.0.0.1 或 http://localhost 开头）。" +
                                        "使用服务器模式时这是正常的：请从地址栏复制完整地址并粘贴到这里。",
                                    fontSize = 12.sp, lineHeight = 16.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)
                                )
                                Spacer(Modifier.height(8.dp))
                                DsTextField(
                                    value = pasted,
                                    onValueChange = { pasted = it },
                                    placeholder = "http://127.0.0.1:…/callback?code=…",
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Spacer(Modifier.height(6.dp))
                                DsButton(
                                    text = stringResource(R.string.open_code_providers_page_finish_sign_in),
                                    kind = DsButtonKind.OUTLINE,
                                    enabled = pasted.isNotBlank() && !busy,
                                    loading = busy,
                                    onClick = {
                                        busy = true
                                        scope.launch {
                                            backend.client.forwardOAuthCallback(pasted.trim())
                                                .onSuccess { toast("已发送到服务器，正在完成…") }
                                                .onFailure { failed = it.message }
                                            busy = false
                                        }
                                    }
                                )
                            }
                        }
                    }
                    failed?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp)) }
                    DsButton(
                        text = stringResource(R.string.accounts_ui_cancel),
                        kind = DsButtonKind.TEXT,
                        onClick = {
                            scope.launch { backend.client.cancelOAuth(integ.id, a.id) }
                            attempt = null
                        }
                    )
                }

                // ---- the chosen method: its form, then the action
                else -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(methodIcon(m), null, tint = AppColors.primary, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(OpenCodeAuth.methodTitle(m), style = AntiGemDesign.typography.rowTitle, modifier = Modifier.weight(1f))
                        if (methods.size > 1) DsButton(text = stringResource(R.string.open_code_providers_page_other_ways), kind = DsButtonKind.TEXT, onClick = { method = null; failed = null })
                    }
                    Text(methodHint(m, remote), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                    Spacer(Modifier.height(10.dp))
                    AuthForm(m.form, answers)
                    if (m.isKey) {
                        DsPasswordField(
                            value = key,
                            onValueChange = { key = it },
                            label = stringResource(R.string.claude_providers_page_api_key),
                            showDescription = "显示",
                            hideDescription = "隐藏",
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            if (integ.connections.any { it.method == "key" }) stringResource(R.string.open_code_providers_page_saved_by_opencode_on_the_server_it, integ.name.toString())
                            else stringResource(R.string.open_code_providers_page_saved_by_opencode_on_the_server),
                            fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                        )
                    }
                    failed?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp)) }
                    Spacer(Modifier.height(12.dp))
                    val missing = OpenCodeAuth.missing(m.form, answers)
                    DsButton(
                        text = when {
                            m.isKey -> stringResource(R.string.agy_cloud_ui_connect)
                            m.isExternal -> stringResource(R.string.open_code_providers_page_use_the_server_s_login)
                            else -> stringResource(R.string.open_code_providers_page_start_sign_in)
                        },
                        kind = DsButtonKind.PRIMARY,
                        enabled = !busy && missing == null && (!m.isKey || key.isNotBlank()),
                        loading = busy,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            busy = true
                            failed = null
                            scope.launch {
                                val answer = OpenCodeAuth.answer(m.form, answers)
                                when {
                                    m.isKey -> backend.client.connectKey(integ.id, key.trim(), answer)
                                        .onSuccess { finish("${integ.name} 已连接") }.onFailure { failed = it.message }
                                    m.isExternal -> backend.client.connectExternal(integ.id, m.id.orEmpty(), answer)
                                        .onSuccess { finish("${integ.name} 已连接") }.onFailure { failed = it.message }
                                    else -> backend.client.startOAuth(integ.id, m.id.orEmpty(), answer)
                                        .onSuccess { a ->
                                            attempt = a
                                            now = System.currentTimeMillis()
                                            // a device code or a browser page: open it right away (the code is copied first)
                                            a.userCode?.let { c -> (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Code", c)) }
                                            if (a.url.isNotBlank() && a.userCode == null) {
                                                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(a.url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                                            }
                                        }
                                        .onFailure { failed = it.message }
                                }
                                busy = false
                            }
                        }
                    )
                    if (missing != null) Text(stringResource(R.string.open_code_providers_page_fill_in, missing.toString()), fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f), modifier = Modifier.padding(top = 4.dp))
                }
            }
        }
    }
}

/** A sign-in method's questions (choices as chips, typed answers as text fields); hidden ones keep their default. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AuthForm(form: List<OpenCodeAuth.Field>, answers: MutableMap<String, String>) {
    val visible = OpenCodeAuth.visibleFields(form, answers)
    visible.forEach { f ->
        val value = answers[f.key] ?: f.default.orEmpty()
        Text(f.title + if (f.required) "" else "（可选）", fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
        f.description?.let { Text(it, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)) }
        Spacer(Modifier.height(4.dp))
        if (f.options.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                f.options.forEach { (v, label, _) ->
                    DsPresetChip(selected = value == v, onClick = { answers[f.key] = v }, label = label)
                }
            }
            if (f.custom) {
                DsTextField(
                    value = value,
                    onValueChange = { answers[f.key] = it },
                    placeholder = f.placeholder ?: stringResource(R.string.open_code_providers_page_or_type_it),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        } else if (f.type == "boolean") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                DsPresetChip(selected = value == "true", onClick = { answers[f.key] = "true" }, label = stringResource(R.string.open_code_providers_page_yes))
                DsPresetChip(selected = value == "false", onClick = { answers[f.key] = "false" }, label = stringResource(android.R.string.no))
            }
        } else {
            DsTextField(
                value = value,
                onValueChange = { answers[f.key] = it },
                placeholder = f.placeholder,
                keyboardOptions = KeyboardOptions(keyboardType = if (f.type == "number" || f.type == "integer") KeyboardType.Number else KeyboardType.Text),
                modifier = Modifier.fillMaxWidth()
            )
        }
        Spacer(Modifier.height(10.dp))
    }
}
