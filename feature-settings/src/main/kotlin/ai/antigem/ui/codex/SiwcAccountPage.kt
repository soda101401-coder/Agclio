package ai.antigem.ui.codex

import ai.antigem.core.resources.R
import ai.antigem.data.agent.openai.SiwcAccount
import ai.antigem.data.agent.openai.SiwcAccountState
import ai.antigem.data.agent.openai.SiwcAccounts
import ai.antigem.data.agent.openai.SiwcException
import ai.antigem.data.agent.openai.SiwcModel
import ai.antigem.ui.designsystem.*
import ai.antigem.ui.settings.SettingsSubPage
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import ai.antigem.ui.settings.SettingsDesign
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable
fun SiwcAccountPage(onBack: () -> Unit, embedded: Boolean = false, onStartChat: ((SiwcAccount) -> Unit)? = null) {
    val context = LocalContext.current
    val accounts = remember(context) { SiwcAccounts.get(context) }
    val scope = rememberCoroutineScope()
    val uiPrefs = remember(context) { context.getSharedPreferences("siwc_ui", android.content.Context.MODE_PRIVATE) }
    var state by remember { mutableStateOf<SiwcAccountState?>(null) }
    var models by remember { mutableStateOf<List<SiwcModel>?>(null) }
    var operation by remember { mutableStateOf<Job?>(null) }
    var busy by remember { mutableStateOf(false) }
    var signingIn by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    var revokeUnconfirmed by remember { mutableStateOf(false) }
    var confirmSignOut by remember { mutableStateOf<SiwcAccount?>(null) }
    var welcome by remember { mutableStateOf(false) }

    fun open(url: String) {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun run(login: Boolean = false, action: suspend () -> Unit) {
        if (busy) return
        busy = true
        signingIn = login
        failure = null
        operation = scope.launch {
            try { action() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: SiwcException) { failure = error.diagnostic; state = runCatching { accounts.state() }.getOrDefault(state) }
            catch (_: Exception) { failure = "operation_failed" }
            finally { busy = false; signingIn = false }
        }
    }

    fun signIn(id: String?, requestConsent: Boolean = false) = run(login = true) {
        try {
            val next = accounts.signIn(id, requestConsent, ::open)
            state = next
            models = null
            val authorized = next.accounts.firstOrNull { it.id == next.activeId && it.connected && it.planUsage }
            if (authorized != null && onStartChat != null) onStartChat(authorized)
            else if (authorized != null &&
                !uiPrefs.getBoolean("welcome_shown", false)) {
                uiPrefs.edit().putBoolean("welcome_shown", true).apply()
                welcome = true
            }
        } finally {
            // Keep a newly issued registration visible even when code exchange did not complete.
            try { state = accounts.state() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { }
        }
    }

    LaunchedEffect(accounts) {
        run {
            val loaded = accounts.state()
            state = loaded
        }
    }

    val content: @Composable () -> Unit = {
        val current = state
        val active = current?.accounts?.firstOrNull { it.id == current.activeId }
        DsHintBanner(text = stringResource(R.string.siwc_scope))
        DsSettingsGroup(1) {
            DsSettingsRow(title = stringResource(R.string.siwc_continue),
                icon = DsRoundedIcons.Account, showChevron = true, enabled = current != null && !busy, onClick = { signIn(null) })
        }
        if (busy) {
            DsLoadingRow(label = stringResource(if (signingIn) R.string.siwc_wait_browser else R.string.shared_tools_working))
            if (signingIn) DsButton(text = stringResource(R.string.accounts_ui_cancel),
                kind = DsButtonKind.TEXT, onClick = { operation?.cancel() })
        }
        failure?.let {
            DsHintBanner(text = stringResource(R.string.siwc_error, it), tone = DsStatusTone.DANGER,
                actionLabel = stringResource(R.string.agent_sheet_ui_refresh),
                onAction = { run { state = accounts.state() } })
        }
        if (revokeUnconfirmed) DsHintBanner(text = stringResource(R.string.siwc_revoke_unconfirmed), tone = DsStatusTone.WARNING)
        current?.accounts?.forEach { account ->
            val selected = current.activeId == account.id
            val label = account.email ?: stringResource(R.string.siwc_registration)
            val status = when {
                account.planUsage -> R.string.siwc_plan_enabled
                account.connected -> R.string.siwc_identity_only
                else -> R.string.siwc_reconnect
            }
            DsGroupedCard {
                DsSettingsRow(title = label, subtitle = account.id.takeLast(10) + " · " + stringResource(status),
                    icon = DsRoundedIcons.Account, trailingText = if (selected) stringResource(R.string.siwc_selected) else null)
                if (account.connected && !selected) DsSettingsRow(title = stringResource(R.string.siwc_select),
                    enabled = !busy, onClick = { run { state = accounts.select(account.id); models = null } })
                DsSettingsRow(title = stringResource(R.string.siwc_reconnect), enabled = !busy,
                    onClick = { signIn(account.id, requestConsent = account.connected && !account.planUsage) })
                if (account.connected) DsSettingsRow(title = stringResource(R.string.accounts_ui_sign_out),
                    destructive = true, enabled = !busy, onClick = { confirmSignOut = account })
            }
        }
        if (active?.planUsage == true) DsSettingsGroup(if (onStartChat != null) 2 else 1) { index ->
            if (index == 0 && onStartChat != null) DsSettingsRow(title = stringResource(R.string.siwc_direct_chat),
                subtitle = stringResource(R.string.siwc_direct_chat_scope),
                icon = DsRoundedIcons.Model, showChevron = true, enabled = !busy,
                onClick = { onStartChat?.invoke(active) })
            else DsSettingsRow(title = stringResource(R.string.siwc_models), trailingText = models?.size?.toString(),
                icon = DsRoundedIcons.Refresh, enabled = !busy,
                onClick = { run { models = accounts.models(active.id) } })
        }
        models?.let { catalog ->
            if (catalog.isEmpty()) DsEmptyState(icon = DsRoundedIcons.Model, title = stringResource(R.string.siwc_no_models))
            else DsSettingsGroup(catalog.size) { index ->
                DsSettingsRow(title = catalog[index].displayName, subtitle = catalog[index].slug)
            }
        }
        DsSettingsGroup(1) {
            DsSettingsRow(title = stringResource(R.string.siwc_usage), icon = DsRoundedIcons.External, showChevron = true,
                onClick = { try { open(SiwcAccounts.USAGE_URL) } catch (_: Exception) { failure = "browser_unavailable" } })
        }
    }
    if (embedded) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(SettingsDesign.PageGutter),
            verticalArrangement = Arrangement.spacedBy(12.dp)) { content() }
    } else {
        SettingsSubPage(title = stringResource(R.string.siwc_title), onBack = onBack,
            titleLeading = { ai.antigem.ui.components.ProviderBrandLogo(providerId = "openai", size = 24.dp) }) { content() }
    }
    confirmSignOut?.let { account ->
        DsConfirmDialog(title = stringResource(R.string.accounts_ui_sign_out),
            confirmLabel = stringResource(R.string.accounts_ui_sign_out),
            dismissLabel = stringResource(R.string.accounts_ui_cancel), destructive = true,
            message = account.email ?: account.id.takeLast(10),
            onConfirm = {
                confirmSignOut = null
                run {
                    revokeUnconfirmed = !accounts.signOut(account.id)
                    state = accounts.state()
                    models = null
                }
            }, onDismiss = { confirmSignOut = null })
    }
    if (welcome) DsConfirmDialog(title = stringResource(R.string.siwc_welcome_title),
        message = stringResource(R.string.siwc_welcome_body),
        confirmLabel = stringResource(R.string.siwc_got_it),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        onConfirm = { welcome = false }, onDismiss = { welcome = false })
}
