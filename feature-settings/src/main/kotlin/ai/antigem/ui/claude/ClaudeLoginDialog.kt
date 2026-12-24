package ai.antigem.ui.claude

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.ui.components.openAgentSignInBrowser
import ai.antigem.ui.settings.AutoOpenAgentSignIn

import ai.antigem.theme.AgclioDesign

import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import ai.antigem.data.agent.claude.ClaudeAccountManager
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsSpacedColumn

/**
 * Claude sign-in: the bridge starts the CLI's OAuth flow. The browser link redirects to the CLI's local callback
 * (works when the bridge runs on this phone); the code option works everywhere (paste the code Claude shows).
 */
@Composable
fun ClaudeLoginDialog(account: ClaudeAccountManager, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val login by account.login.collectAsStateWithLifecycle()
    val busy by account.isBusy.collectAsStateWithLifecycle()
    val status by account.status.collectAsStateWithLifecycle()
    var useCode by remember { mutableStateOf(false) }
    var code by remember { mutableStateOf("") }
    var observedAttempt by remember { mutableStateOf(false) }
    val l = login
    val manualOnly = l != null && l.automatic_url.isBlank() && l.manual_url.isNotBlank()
    val enteringCode = useCode || manualOnly
    val automaticUrl = l?.automatic_url?.takeIf(String::isNotBlank) ?: l?.manual_url

    fun open(url: String) {
        openAgentSignInBrowser(context, url)
    }

    LaunchedEffect(status?.auth?.loggedIn, login) {
        if (login != null) observedAttempt = true
        else if (observedAttempt && status?.auth?.loggedIn == true) onDismiss()
    }
    AutoOpenAgentSignIn(l?.login_id, automaticUrl, enabled = !useCode)

    val dismiss: () -> Unit = {
        if (login != null) account.cancelLogin()
        onDismiss()
    }
    DsConfirmDialog(
        title = stringResource(R.string.claude_login_dialog_sign_in_to_claude_code),
        confirmLabel = when {
            l == null -> stringResource(R.string.claude_login_dialog_claude_subscription_pro_max)
            enteringCode -> stringResource(R.string.claude_login_dialog_submit_code)
            else -> stringResource(R.string.claude_login_dialog_open_the_sign_in_page_again)
        },
        dismissLabel = if (l != null) stringResource(R.string.claude_login_dialog_cancel_sign_in) else stringResource(R.string.accounts_ui_close),
        confirmEnabled = when {
            l == null -> !busy
            enteringCode -> code.isNotBlank()
            else -> true
        },
        onConfirm = {
            when {
                l == null -> account.startLogin("claudeai")
                enteringCode -> account.submitCode(code.trim())
                else -> open(automaticUrl.orEmpty())
            }
        },
        onDismiss = dismiss
    ) {
        val loginStep = when {
            l == null -> 0
            !enteringCode -> 1
            else -> 2
        }
        DsMorphingContent(
            targetState = loginStep,
            modifier = Modifier.fillMaxWidth(),
            direction = { from, to -> to.compareTo(from) },
            label = "claude_login_step"
        ) { step ->
            DsSpacedColumn(
                modifier = Modifier.fillMaxWidth(),
                verticalSpacing = 10.dp
            ) {
                when (step) {
                    0 -> {
                        Text(
                            stringResource(R.string.claude_login_dialog_choose_how_you_pay_for_claude_you),
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        DsButton(
                            text = stringResource(R.string.claude_login_dialog_anthropic_console_api_billing),
                            onClick = { account.startLogin("console") },
                            kind = DsButtonKind.SECONDARY,
                            enabled = !busy,
                            leadingIcon = DsRoundedIcons.Key,
                            modifier = Modifier.fillMaxWidth()
                        )
                        DsExpandableContent(expanded = busy) {
                            DsLoadingRow(stringResource(R.string.claude_login_dialog_starting))
                        }
                    }
                    1 -> {
                        DsLoadingRow(stringResource(R.string.claude_login_dialog_waiting_for_you_to_approve_in_the))
                        DsButton(
                            text = stringResource(R.string.claude_login_dialog_browser_can_t_return_to_the_app),
                            onClick = {
                                useCode = true
                                l?.let { open(it.manual_url) }
                            },
                            kind = DsButtonKind.TEXT
                        )
                    }
                    else -> {
                        DsLoadingRow(stringResource(R.string.claude_login_dialog_waiting_for_you_to_approve_in_the))
                        Text(
                            stringResource(R.string.claude_login_dialog_after_approving_claude_shows_a_code_paste),
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        DsTextField(
                            value = code,
                            onValueChange = { code = it },
                            placeholder = stringResource(R.string.claude_login_dialog_code_state),
                            modifier = Modifier.fillMaxWidth()
                        )
                        DsButton(
                            text = stringResource(R.string.claude_login_dialog_open_code_page),
                            onClick = { l?.let { open(it.manual_url) } },
                            kind = DsButtonKind.SECONDARY,
                            leadingIcon = DsRoundedIcons.External,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        }
    }
}
