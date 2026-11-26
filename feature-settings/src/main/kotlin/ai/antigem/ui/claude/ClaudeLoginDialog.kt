package ai.antigem.ui.claude

import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import android.content.Intent
import android.net.Uri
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.OpenInBrowser
import androidx.compose.material.icons.outlined.WorkspacePremium
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.agent.claude.ClaudeAccountManager

/**
 * Claude sign-in: the bridge starts the CLI's OAuth flow. The browser link redirects to the CLI's local callback
 * (works when the bridge runs on this phone); the code option works everywhere (paste the code Claude shows).
 */
@Composable
fun ClaudeLoginDialog(account: ClaudeAccountManager, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val login by account.login.collectAsState()
    val busy by account.isBusy.collectAsState()
    val status by account.status.collectAsState()
    var useCode by remember { mutableStateOf(false) }
    var code by remember { mutableStateOf("") }
    var openedFor by remember { mutableStateOf<String?>(null) }

    fun open(url: String) {
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    // close once signed in
    LaunchedEffect(status?.auth?.loggedIn, login) {
        if (login == null && status?.auth?.loggedIn == true && openedFor != null) onDismiss()
    }
    // open the browser automatically when the flow starts
    LaunchedEffect(login?.login_id) {
        val l = login ?: return@LaunchedEffect
        if (openedFor != l.login_id && l.automatic_url.isNotBlank()) {
            openedFor = l.login_id
            open(l.automatic_url)
        }
    }

    val l = login
    val dismiss: () -> Unit = {
        if (login != null) account.cancelLogin()
        onDismiss()
    }
    DsConfirmDialog(
        title = stringResource(R.string.claude_login_dialog_sign_in_to_claude_code),
        confirmLabel = when {
            l == null -> stringResource(R.string.claude_login_dialog_claude_subscription_pro_max)
            useCode -> stringResource(R.string.claude_login_dialog_submit_code)
            else -> stringResource(R.string.claude_login_dialog_open_the_sign_in_page_again)
        },
        dismissLabel = if (l != null) stringResource(R.string.claude_login_dialog_cancel_sign_in) else stringResource(R.string.accounts_ui_close),
        confirmEnabled = when {
            l == null -> !busy
            useCode -> code.isNotBlank()
            else -> true
        },
        onConfirm = {
            when {
                l == null -> account.startLogin("claudeai")
                useCode -> account.submitCode(code.trim())
                else -> open(l.automatic_url)
            }
        },
        onDismiss = dismiss
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (l == null) {
                Text(
                    stringResource(R.string.claude_login_dialog_choose_how_you_pay_for_claude_you),
                    fontSize = 13.5.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f)
                )
                DsButton(
                    text = stringResource(R.string.claude_login_dialog_anthropic_console_api_billing),
                    onClick = { account.startLogin("console") },
                    kind = DsButtonKind.OUTLINE,
                    enabled = !busy,
                    leadingIcon = Icons.Outlined.Key,
                    modifier = Modifier.fillMaxWidth()
                )
                if (busy) DsLoadingRow(stringResource(R.string.claude_login_dialog_starting))
            } else {
                DsLoadingRow(stringResource(R.string.claude_login_dialog_waiting_for_you_to_approve_in_the))
                if (!useCode) {
                    DsButton(
                        text = stringResource(R.string.claude_login_dialog_browser_can_t_return_to_the_app),
                        onClick = {
                            useCode = true
                            open(l.manual_url)
                        },
                        kind = DsButtonKind.TEXT
                    )
                } else {
                    Text(
                        stringResource(R.string.claude_login_dialog_after_approving_claude_shows_a_code_paste),
                        fontSize = 12.5.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f)
                    )
                    DsTextField(
                        value = code,
                        onValueChange = { code = it },
                        placeholder = stringResource(R.string.claude_login_dialog_code_state),
                        modifier = Modifier.fillMaxWidth()
                    )
                    DsButton(
                        text = stringResource(R.string.claude_login_dialog_open_code_page),
                        onClick = { open(l.manual_url) },
                        kind = DsButtonKind.OUTLINE,
                        leadingIcon = Icons.Outlined.OpenInBrowser,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
    }
}
