package ai.antigem.ui.opencode

import ai.antigem.ui.designsystem.DsSlidingSelectorSize
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsOptionRow
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.core.resources.R
import ai.antigem.data.agent.opencode.OpenCodeAuth
import ai.antigem.data.agent.opencode.OpenCodeBridgeClient
import ai.antigem.data.agent.opencode.OpenCodeSessionFacade
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.BrandLogo
import ai.antigem.ui.components.BrandLogoSizes
import ai.antigem.ui.components.BrandLogoTone
import ai.antigem.ui.components.BrandMarks
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsFormFieldRow
import ai.antigem.ui.designsystem.DsFormGroup
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsPasswordFormFieldRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.settings.SettingsSheet
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import ai.antigem.ui.designsystem.DsInsetBlock
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle

internal fun showOpenCodeProviderToast(msg: String, ok: Boolean = true) = AppToastHelper.showToast(msg, if (ok) ChatToastType.SUCCESS else ChatToastType.ERROR)

private fun methodIcon(m: OpenCodeAuth.Method): ImageVector = when {
    m.isKey -> DsRoundedIcons.Key
    m.isExternal -> DsRoundedIcons.Link
    m.looksLikeDeviceCode -> DsRoundedIcons.Monitor
    else -> DsRoundedIcons.External
}

@Composable
private fun methodHint(m: OpenCodeAuth.Method, remote: Boolean): String = when {
    m.isKey -> m.envNames.firstOrNull()?.let { stringResource(R.string.agclio_opencode_auth_api_key_env, it) }
        ?: stringResource(R.string.agclio_opencode_auth_paste_key)
    m.isExternal -> stringResource(R.string.agclio_opencode_auth_server_credentials)
    m.looksLikeDeviceCode -> stringResource(R.string.agclio_opencode_auth_device_code)
    remote -> stringResource(R.string.agclio_opencode_auth_remote_browser)
    else -> stringResource(R.string.agclio_opencode_auth_local_browser)
}

/**
 * Signing in to one provider: pick the method (when it has several), answer its questions, then the key, the
 * device code, the browser (with the server-mode address step) or the server's own login.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun ProviderSignInSheet(backend: OpenCodeSessionFacade, integ: OpenCodeAuth.Integration,
    location: OpenCodeBridgeClient.McpLocation, onDismiss: () -> Unit, onConnected: () -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val remote = AuthPreferences.currentRemoteMode
    val methods = integ.signInMethods.sortedBy { m ->
        // in server mode the device code works best; on the phone the browser sign-in is as good
        when { m.isOAuth && m.looksLikeDeviceCode -> 0; m.isOAuth -> if (remote) 2 else 0; m.isExternal -> 1; else -> 3 }
    }
    val loginStates by backend.providerSignIns.collectAsStateWithLifecycle()
    val login = backend.providerSignIn(location, integ.id, loginStates)
    var method by remember { mutableStateOf(methods.firstOrNull { it.id == login?.methodId } ?: methods.singleOrNull()) }
    val answers = remember { mutableStateMapOf<String, String>() }
    var key by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var autoOpen by remember { mutableStateOf(false) }
    val attempt = login?.takeIf { it.active }?.attempt
    var failed by remember { mutableStateOf<String?>(null) }
    var pasted by remember { mutableStateOf("") }
    var now by remember { mutableStateOf(System.currentTimeMillis()) }

    fun finish(msg: String) {
        showOpenCodeProviderToast(msg)
        if (login?.completed != true) backend.refreshModels()
        onConnected()
    }
    LaunchedEffect(login?.methodId) {
        login?.methodId?.let { id -> methods.firstOrNull { it.id == id }?.let { method = it } }
    }
    LaunchedEffect(login) {
        val state = login ?: return@LaunchedEffect
        when {
            state.completed -> {
                backend.forgetProviderSignIn(location, integ.id)
                finish(context.getString(R.string.agclio_opencode_auth_connected, integ.name))
            }
            state.error != null -> {
                autoOpen = false
                failed = state.error
                backend.forgetProviderSignIn(location, integ.id)
            }
            state.attempt != null && autoOpen -> {
                autoOpen = false
                val a = state.attempt ?: return@LaunchedEffect
                now = System.currentTimeMillis()
                a.userCode?.let { c -> (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Code", c)) }
                if (a.url.isNotBlank()) {
                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(a.url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        .onFailure { failed = context.getString(R.string.agclio_opencode_auth_no_browser) }
                }
            }
        }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner, attempt?.id) {
        if (attempt == null) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                now = System.currentTimeMillis()
                delay(1_000)
            }
        }
    }

    val signInMark = remember(integ.id, integ.name) { BrandMarks.forProvider(integ.id, integ.name) }
    SettingsSheet(
        title = integ.name,
        subtitle = if (integ.connected) stringResource(R.string.open_code_providers_page_add_another_account) else stringResource(R.string.open_code_providers_page_connect_your_account),
        leading = {
            if (signInMark != null) {
                BrandLogo(spec = signInMark, size = BrandLogoSizes.Detail, tone = BrandLogoTone.BrandColor)
            } else {
                AgentBrandLogo(ai.antigem.domain.model.AgentKind.OPENCODE, size = BrandLogoSizes.Detail, tone = BrandLogoTone.BrandColor)
            }
        },
        onDismiss = onDismiss
    ) {
        Column(Modifier.fillMaxWidth()) {

            val signInPhase = when {
                method == null -> 0
                attempt != null -> 2
                else -> 1
            }
            DsMorphingContent(
                targetState = Triple(signInPhase, method, attempt),
                modifier = Modifier.fillMaxWidth(),
                direction = { from, to -> to.first.compareTo(from.first) },
                contentKey = { it.first },
                label = "opencode_provider_signin_step"
            ) { (phase, m, currentAttempt) ->
                Column(Modifier.fillMaxWidth()) {
            when {
                // ---- pick a method
                phase == 0 || m == null -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (methods.isEmpty()) Text(stringResource(R.string.open_code_providers_page_this_provider_has_no_way_to_sign), style = AgclioDesign.typography.rowSubtitle)
                    methods.forEach { opt ->
                        DsGroupedCard {
                            DsSettingsRow(title = OpenCodeAuth.methodTitle(opt),
                                subtitle = methodHint(opt, remote), icon = methodIcon(opt),
                                onClick = { method = opt; failed = null })
                        }
                    }
                }

                // ---- an attempt is running
                phase == 2 && currentAttempt != null -> {
                    val a = currentAttempt
                    val code = a.userCode
                    Text(OpenCodeAuth.methodTitle(m), style = AgclioDesign.typography.rowTitle)
                    Spacer(Modifier.height(10.dp))
                    if (code != null) {
                        Text(stringResource(R.string.open_code_providers_page_enter_this_code_on_the_sign_in), style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.height(6.dp))
                        DsInsetBlock(modifier = Modifier.fillMaxWidth(), radius = AgclioDesign.radii.md) {
                            Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(code, fontSize = 26.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, letterSpacing = 2.sp,
                                    modifier = Modifier.weight(1f), textAlign = TextAlign.Center)
                                DsIconButton(
                                    icon = DsRoundedIcons.Copy,
                                    label = stringResource(R.string.code_block_copy_code),
                                    tint = MaterialTheme.colorScheme.onSurface,
                                    onClick = {
                                        (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Code", code))
                                        showOpenCodeProviderToast(context.getString(R.string.agclio_opencode_auth_copied))
                                    }
                                )
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                    } else if (a.instructions.isNotBlank()) {
                        Text(a.instructions, style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                                .onFailure { showOpenCodeProviderToast(context.getString(R.string.agclio_opencode_auth_no_browser), ok = false) }
                        }
                    )
                    Spacer(Modifier.height(10.dp))
                    val left = a.expiresAt?.let { ((it - now) / 1000).coerceAtLeast(0) }
                    DsLoadingRow(
                        left?.let {
                            val timer = "${it / 60}:${(it % 60).toString().padStart(2, '0')}"
                            stringResource(R.string.agclio_opencode_auth_waiting_timed, timer)
                        } ?: stringResource(R.string.agclio_opencode_auth_waiting)
                    )
                    // the provider shows a code to paste back
                    if (a.mode == "code" || a.paste) {
                        Spacer(Modifier.height(12.dp))
                        DsFormGroup {
                            DsFormFieldRow(
                                label = stringResource(R.string.open_code_providers_page_code_from_the_provider),
                                value = pasted,
                                onValueChange = { pasted = it },
                                placeholder = stringResource(R.string.agclio_opencode_auth_paste_code),
                                required = true,
                                imeAction = ImeAction.Done,
                                showDivider = false
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        DsButton(
                            text = stringResource(R.string.claude_login_dialog_submit_code),
                            kind = DsButtonKind.SECONDARY,
                            enabled = pasted.isNotBlank() && !busy,
                            loading = busy,
                            onClick = {
                                busy = true
                                scope.launch {
                                    backend.client.completeOAuth(integ.id, a.id, pasted.trim(), location).onFailure { failed = it.message }
                                    busy = false
                                }
                            }
                        )
                    } else if (a.returnsToLoopback && remote) {
                        // server mode: the browser lands on this phone's 127.0.0.1; its address goes to the server
                        Spacer(Modifier.height(12.dp))
                        DsGroupedCard(
                            contentPadding = PaddingValues(AgclioDesign.spacing.cardPadding),
                            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    stringResource(R.string.open_code_providers_page_after_you_sign_in),
                                    style = AgclioDesign.typography.rowTitle,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    stringResource(R.string.agclio_opencode_auth_loopback_help),
                                    style = AgclioDesign.typography.rowSubtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            DsFormGroup {
                                DsFormFieldRow(
                                    label = "URL",
                                    value = pasted,
                                    onValueChange = { pasted = it },
                                    placeholder = "http://127.0.0.1:…/callback?code=…",
                                    isUrl = true,
                                    required = true,
                                    imeAction = ImeAction.Done,
                                    showDivider = false
                                )
                            }
                            DsButton(
                                text = stringResource(R.string.open_code_providers_page_finish_sign_in),
                                kind = DsButtonKind.SECONDARY,
                                enabled = pasted.isNotBlank() && !busy,
                                loading = busy,
                                onClick = {
                                    busy = true
                                    scope.launch {
                                        backend.client.forwardOAuthCallback(pasted.trim(), location)
                                            .onSuccess { showOpenCodeProviderToast(context.getString(R.string.agclio_opencode_auth_sent_to_server)) }
                                            .onFailure { failed = it.message }
                                        busy = false
                                    }
                                }
                            )
                        }
                    }
                    DsExpandableContent(expanded = failed != null) {
                        failed?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
                    }
                    DsButton(
                        text = stringResource(R.string.accounts_ui_cancel),
                        kind = DsButtonKind.TEXT,
                        onClick = {
                            backend.cancelProviderSignIn(location, integ.id)
                        }
                    )
                }

                // ---- the chosen method: its form, then the action
                else -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(methodIcon(m), null, tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(OpenCodeAuth.methodTitle(m), style = AgclioDesign.typography.rowTitle, modifier = Modifier.weight(1f))
                        if (methods.size > 1) DsButton(text = stringResource(R.string.open_code_providers_page_other_ways), kind = DsButtonKind.TEXT, onClick = { method = null; failed = null })
                    }
                    Text(methodHint(m, remote), style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(10.dp))
                    AuthForm(m.form, answers)
                    if (m.isKey) {
                        DsFormGroup {
                            DsPasswordFormFieldRow(
                                label = stringResource(R.string.claude_providers_page_api_key),
                                value = key,
                                onValueChange = { key = it },
                                showDescription = stringResource(R.string.agclio_opencode_auth_show),
                                hideDescription = stringResource(R.string.agclio_opencode_auth_hide),
                                required = true,
                                imeAction = ImeAction.Done,
                                showDivider = false
                            )
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            if (integ.connections.any { it.method == "key" }) stringResource(R.string.open_code_providers_page_saved_by_opencode_on_the_server_it, integ.name.toString())
                            else stringResource(R.string.open_code_providers_page_saved_by_opencode_on_the_server),
                            style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    DsExpandableContent(expanded = failed != null) {
                        failed?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
                    }
                    Spacer(Modifier.height(12.dp))
                    val missing = OpenCodeAuth.missing(m.form, answers)
                    DsButton(
                        text = when {
                            m.isKey -> stringResource(R.string.agy_cloud_ui_connect)
                            m.isExternal -> stringResource(R.string.open_code_providers_page_use_the_server_s_login)
                            else -> stringResource(R.string.open_code_providers_page_start_sign_in)
                        },
                        kind = DsButtonKind.PRIMARY,
                        enabled = !busy && login?.active != true && missing == null && (!m.isKey || key.isNotBlank()),
                        loading = busy || login?.starting == true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            busy = true
                            failed = null
                            scope.launch {
                                val answer = OpenCodeAuth.answer(m.form, answers)
                                when {
                                    m.isKey -> backend.client.connectKey(integ.id, key.trim(), answer, location = location)
                                        .onSuccess { finish(context.getString(R.string.agclio_opencode_auth_connected, integ.name)) }.onFailure { failed = it.message }
                                    m.isExternal -> backend.client.connectExternal(integ.id, m.id.orEmpty(), answer, location)
                                        .onSuccess { finish(context.getString(R.string.agclio_opencode_auth_connected, integ.name)) }.onFailure { failed = it.message }
                                    else -> {
                                        autoOpen = true
                                        backend.startProviderSignIn(location, integ.id, m.id.orEmpty(), answer)
                                    }
                                }
                                busy = false
                            }
                        }
                    )
                    if (missing != null) Text(stringResource(R.string.open_code_providers_page_fill_in, missing.toString()), style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
                }
            }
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
        Text(if (f.required) f.title else stringResource(R.string.agclio_opencode_auth_optional_field, f.title), style = AgclioDesign.typography.rowTitle)
        f.description?.let { Text(it, style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        Spacer(Modifier.height(4.dp))
        if (f.options.isNotEmpty()) {
            if (f.options.size <= 3) {
                DsAdaptiveSlidingSelector(
                    options = f.options.map { (v, label, _) -> DsSegmentOption(v, label) },
                    selected = value,
                    onSelect = { answers[f.key] = it },
                    size = DsSlidingSelectorSize.Compact,
                )
            } else {
                DsSettingsGroup(1) {
                    DsOptionRow(
                        title = f.title,
                        options = f.options.map { (v, label, _) -> DsSegmentOption(v, label) },
                        selected = value,
                        onSelect = { answers[f.key] = it },
                    )
                }
            }
            if (f.custom) {
                Spacer(Modifier.height(6.dp))
                DsFormGroup {
                    DsFormFieldRow(
                        label = f.title,
                        value = value,
                        onValueChange = { answers[f.key] = it },
                        placeholder = f.placeholder ?: stringResource(R.string.open_code_providers_page_or_type_it),
                        required = f.required,
                        imeAction = ImeAction.Next,
                        showDivider = false
                    )
                }
            }
        } else if (f.type == "boolean") {
            DsAdaptiveSlidingSelector(
                options = listOf(
                    DsSegmentOption("true", stringResource(R.string.open_code_providers_page_yes)),
                    DsSegmentOption("false", stringResource(android.R.string.no)),
                ),
                selected = value,
                onSelect = { answers[f.key] = it },
                size = DsSlidingSelectorSize.Compact,
            )
        } else {
            DsFormGroup {
                DsFormFieldRow(
                    label = f.title,
                    value = value,
                    onValueChange = { answers[f.key] = it },
                    placeholder = f.placeholder,
                    digitsOnly = f.type == "integer",
                    keyboardOptions = if (f.type == "number") KeyboardOptions(keyboardType = KeyboardType.Number) else KeyboardOptions.Default,
                    required = f.required,
                    imeAction = ImeAction.Next,
                    showDivider = false
                )
            }
        }
        Spacer(Modifier.height(10.dp))
    }
}
