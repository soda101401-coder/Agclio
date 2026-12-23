package ai.antigem.ui.agents

import ai.antigem.ui.designsystem.dsSoftSelectedFill
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsRefreshStatusBanner

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.theme.AgclioDesign

import ai.antigem.data.remote.AgyAccounts
import ai.antigem.data.remote.AgyHubClient
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.core.resources.R
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** A question before an action: what is asked and what each answer does. */
private class AccountsAsk(val title: String, val text: String, val confirm: String, val destructive: Boolean = false,
                          val other: String? = null, val onOther: () -> Unit = {}, val onConfirm: () -> Unit)

/**
 * Settings > Antigravity > Account & CLI, under the account card: saved Antigravity logins and switching between them.
 * The bridge keeps the copies (~/.gemini/antigem-accounts) and swaps agy's login file; after a switch the app re-checks
 * the sign-in at once, so the new account is used without restarting anything.
 */
@Composable
fun AgyAccountsCard(
    entry: AgentStatusEntry?,
    auth: AgyHubClient.AgyAuthInfo,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val state by AgyAccounts.state.collectAsState()
    val error by AgyAccounts.error.collectAsState()
    val listError = when (error) {
        "agy_saved_account_conflict" -> stringResource(R.string.agy_saved_account_conflict)
        "agy_saved_accounts_format" -> stringResource(R.string.upgrade_201_accounts_list_format)
        "agy_saved_accounts_permission" -> stringResource(R.string.upgrade_201_accounts_list_permission)
        "agy_saved_accounts_storage" -> stringResource(R.string.upgrade_201_accounts_list_storage)
        "agy_saved_accounts_hub_unavailable", "agy_saved_accounts_interrupted" ->
            stringResource(R.string.upgrade_201_accounts_list_hub)
        "Hub account operation not confirmed" -> stringResource(R.string.upgrade_201_accounts_list_unconfirmed)
        else -> error
    }
    val busy by AgyAccounts.busy.collectAsState()
    val subtle = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
    var ask by remember { mutableStateOf<AccountsAsk?>(null) }
    var expanded by remember { mutableStateOf(false) }
    // Add account: once agy shows signed out, Google sign-in starts on its own
    var signInWhenSignedOut by remember { mutableStateOf(false) }

    // the list follows the signed-in account (switches from here, a terminal or a new sign-in)
    LaunchedEffect(auth.isLoggedIn, auth.email) {
        AgyAccounts.refresh(context)
    }
    LaunchedEffect(entry?.isSignedOut, auth.isLoggedIn, signInWhenSignedOut) {
        if (signInWhenSignedOut && entry?.isSignedOut == true && !auth.isLoggedIn) {
            AgyAccounts.observeSignedOutForAutoSave()
            signInWhenSignedOut = false
            entry.action?.onClick?.invoke()
        }
    }

    fun failed(err: Throwable) {
        val message = when (err.message) {
            "agy_saved_account_conflict" -> context.getString(R.string.agy_saved_account_conflict)
            else -> err.message ?: context.getString(R.string.upgrade_201_operation_failed)
        }
        AppToastHelper.showToast(message, ChatToastType.ERROR)
    }

    LaunchedEffect(auth.isLoggedIn, auth.email, busy) {
        if (auth.isLoggedIn && auth.email.isNotBlank() && !busy) {
            AgyAccounts.saveCurrent(auth.email, automatic = true) { err ->
                if (err == null) AppToastHelper.showToast(context.getString(R.string.upgrade_201_saved_account, auth.email), ChatToastType.SUCCESS)
                else failed(err)
            }
        }
    }

    // Auto-cache any normally signed-in AGY account that is not yet saved so drops never require re-login.
    LaunchedEffect(auth.isLoggedIn, auth.email, state?.supported, state?.current?.saved, state?.saveBlocked, busy) {
        val st = state
        if (auth.isLoggedIn && auth.email.isNotBlank() && !busy &&
            st != null && st.supported && !st.current.saved && !st.saveBlocked) {
            AgyAccounts.autoSaveIfUnsaved(auth.email) { err ->
                if (err == null) {
                    AppToastHelper.showToast(context.getString(R.string.upgrade_201_saved_account, auth.email), ChatToastType.SUCCESS)
                }
            }
        }
    }

    // The signed-in login would be replaced or removed while it has no saved copy: save it first, or lose it.
    fun withCurrentKept(action: String, op: (saveCurrent: Boolean, force: Boolean, done: (Throwable?) -> Unit) -> Unit, onOk: () -> Unit) {
        op(false, false) { err ->
            when (err) {
                null -> onOk()
                is AgyAccounts.NotSavedException -> ask = AccountsAsk(
                    title = context.getString(R.string.upgrade_201_account_not_saved, err.email.ifBlank { context.getString(R.string.upgrade_201_this_account) }),
                    text = context.getString(R.string.upgrade_201_save_first_explanation),
                    confirm = context.getString(R.string.upgrade_201_save_and_action, action.lowercase()),
                    other = context.getString(R.string.upgrade_201_action_without_saving, action),
                    onOther = { op(false, true) { e -> if (e == null) onOk() else failed(e) } },
                    onConfirm = { op(true, false) { e -> if (e == null) onOk() else failed(e) } }
                )
                else -> failed(err)
            }
        }
    }

    fun switchTo(acc: AgyAccounts.Account) {
        val go = {
            AgyAccounts.cancelPendingAutoSave()
            withCurrentKept(context.getString(R.string.upgrade_201_switch), { save, force, done -> AgyAccounts.switchTo(acc.email, save, force, context = context, onDone = done) }) {
                AppToastHelper.showToast(context.getString(R.string.upgrade_201_switched_to, acc.name), ChatToastType.SUCCESS)
            }
        }
        if (AgyAccounts.replyRunning()) {
            if (ai.antigem.data.local.LocalServerManager.ownsAgyHub()) {
                failed(IllegalStateException(context.getString(R.string.agy_saved_account_running_switch)))
            } else {
                ask = AccountsAsk(context.getString(R.string.upgrade_201_reply_running), context.getString(R.string.upgrade_201_switch_may_stop), context.getString(R.string.upgrade_201_switch_anyway), onConfirm = go)
            }
        } else go()
    }

    fun addAccount() {
        val go = {
            withCurrentKept(context.getString(R.string.accounts_ui_sign_out), { save, force, done -> AgyAccounts.clearForNewSignIn(save, force, done) }) {
                signInWhenSignedOut = true
                AppToastHelper.showToast(context.getString(R.string.upgrade_201_sign_in_other_google), ChatToastType.INFO)
            }
        }
        if (AgyAccounts.replyRunning()) {
            if (ai.antigem.data.local.LocalServerManager.ownsAgyHub()) {
                failed(IllegalStateException(context.getString(R.string.agy_saved_account_running_add)))
            } else {
                ask = AccountsAsk(context.getString(R.string.upgrade_201_reply_running), context.getString(R.string.upgrade_201_sign_out_may_stop), context.getString(R.string.upgrade_201_go_on), onConfirm = go)
            }
        } else go()
    }

    DsGroupedCard(modifier = modifier.fillMaxWidth()) {
        val st = state
        DsSettingsRow(
            title = stringResource(R.string.upgrade_201_saved_accounts),
            icon = DsRoundedIcons.Account,
            trailingText = st?.accounts?.size?.toString(),
            expanded = expanded,
            onClick = {
                expanded = !expanded
                if (expanded) AgyAccounts.refresh(context)
            }
        )
        DsExpandableContent(expanded = expanded) {
            Column {
                DsHairlineDivider()
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                ) {
                    DsRefreshStatusBanner(
                        visible = busy && st != null,
                        label = stringResource(R.string.upgrade_201_loading)
                    )
                    if (listError == null && st != null) {
                        val warning = when {
                            st.saveBlocked -> R.string.agy_saved_account_conflict
                            st.partial -> R.string.agy_saved_accounts_partial
                            else -> null
                        }
                        if (warning != null) DsHintBanner(text = stringResource(warning), tone = DsStatusTone.WARNING)
                    }
                    when {
                        st == null && listError != null -> {
                            DsHintBanner(text = listError.orEmpty(), tone = DsStatusTone.DANGER)
                        }
                        st == null -> DsLoadingRow(stringResource(R.string.upgrade_201_loading))
                        !st.supported && st.partial -> {
                            if (listError != null) DsHintBanner(text = listError, tone = DsStatusTone.DANGER)
                        }
                        !st.supported -> Text(
                            stringResource(R.string.upgrade_201_keychain_accounts_unavailable),
                            style = AgclioDesign.typography.rowSubtitle, color = subtle
                        )
                        else -> {
                            // signed in with a login that has no saved copy
                            if (st.current.signedIn && !st.current.saved) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(st.current.email.ifBlank { stringResource(R.string.upgrade_201_signed_in_account) }, style = AgclioDesign.typography.rowTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(stringResource(R.string.upgrade_201_signed_in_not_saved), style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    DsButton(
                                        text = stringResource(R.string.upgrade_201_save),
                                        enabled = !busy && !st.saveBlocked,
                                        kind = DsButtonKind.TEXT,
                                        onClick = {
                                            AgyAccounts.saveCurrent(st.current.email) { err ->
                                                if (err == null) AppToastHelper.showToast(context.getString(R.string.upgrade_201_saved_account, st.current.email), ChatToastType.SUCCESS) else failed(err)
                                            }
                                        }
                                    )
                                }
                            }
                            st.accounts.forEach { acc ->
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(
                                        modifier = Modifier.size(30.dp).background(dsSoftSelectedFill(), CircleShape),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(acc.name.trim().take(1).uppercase().ifBlank { "?" }, style = AgclioDesign.typography.rowTitle, color = MaterialTheme.colorScheme.onSurface)
                                    }
                                    Spacer(Modifier.width(10.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(acc.name, style = AgclioDesign.typography.rowTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(
                                            if (acc.active) stringResource(R.string.upgrade_201_signed_in_now) else stringResource(R.string.upgrade_201_last_used, formatAccountTime(acc.usedAt.takeIf { it > 0 } ?: acc.savedAt)),
                                            style = AgclioDesign.typography.rowSubtitle, color = subtle
                                        )
                                    }
                                    if (acc.active) {
                                        DsStatusPill(label = stringResource(R.string.upgrade_201_active), tone = DsStatusTone.SUCCESS)
                                    } else {
                                        DsButton(text = stringResource(R.string.upgrade_201_switch), enabled = !busy && !st.saveBlocked, kind = DsButtonKind.TEXT, onClick = { switchTo(acc) })
                                    }
                                    DsIconButton(
                                        icon = DsRoundedIcons.Delete,
                                        label = stringResource(R.string.upgrade_201_delete_saved_copy_label),
                                        enabled = !busy,
                                        tint = subtle,
                                        iconSize = 18.dp,
                                        onClick = {
                                            ask = AccountsAsk(
                                                title = context.getString(R.string.upgrade_201_delete_saved_copy, acc.name),
                                                text = context.getString(if (acc.active) R.string.upgrade_201_delete_copy_stays_signed_in else R.string.upgrade_201_sign_in_again_after_delete),
                                                confirm = context.getString(R.string.browser_screen_remove), destructive = true,
                                                onConfirm = { AgyAccounts.delete(acc.email) { err -> if (err != null) failed(err) } }
                                            )
                                        }
                                    )
                                }
                            }
                            if (st.accounts.isEmpty() && !(st.current.signedIn && !st.current.saved)) {
                                Text(stringResource(R.string.upgrade_201_no_saved_accounts), style = AgclioDesign.typography.rowSubtitle, color = subtle)
                            }
                            if (listError != null) DsHintBanner(text = listError.orEmpty(), tone = DsStatusTone.DANGER)
                        }
                    }
                }
            }
        }
        if (st?.supported == true && auth.isLoggedIn && entry?.isReady == true) {
            DsInsetDivider()
            DsSettingsRow(
                title = stringResource(R.string.upgrade_201_add_account),
                icon = DsRoundedIcons.Add,
                showChevron = true,
                enabled = !busy && !st.saveBlocked,
                onClick = { addAccount() }
            )
        }
    }

    ask?.let { a ->
        DsConfirmDialog(
            title = a.title,
            message = a.text,
            confirmLabel = a.confirm,
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = a.destructive,
            onConfirm = { ask = null; a.onConfirm() },
            onDismiss = { ask = null },
            content = a.other?.let { label ->
                {
                    DsButton(
                        text = label,
                        onClick = { ask = null; a.onOther() },
                        kind = DsButtonKind.DANGER,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        )
    }
}

private fun formatAccountTime(ms: Long): String =
    if (ms <= 0) "—" else java.text.SimpleDateFormat("d MMM, HH:mm", java.util.Locale.getDefault()).format(java.util.Date(ms))
