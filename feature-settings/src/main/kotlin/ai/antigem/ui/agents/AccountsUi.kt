package ai.antigem.ui.agents

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Login
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import coil.compose.SubcomposeAsyncImage
import coil.request.ImageRequest
import ai.antigem.data.agent.claude.ClaudeCliStatus
import ai.antigem.data.remote.AgyHubClient
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.components.accent
import ai.antigem.ui.components.label
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsPrimaryPillButton
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import ai.antigem.ui.designsystem.dsSoftSelectedFill

/**
 * Safely parses base64 data URIs ("data:image/jpeg;base64,...") into ByteArray for Coil,
 * or returns original string for standard HTTP/HTTPS URLs.
 */
fun parseProfileAvatarModel(profilePictureUrl: String?): Any? {
    if (profilePictureUrl.isNullOrBlank()) return null
    if (profilePictureUrl.startsWith("data:image/", ignoreCase = true)) {
        try {
            val commaIdx = profilePictureUrl.indexOf(',')
            if (commaIdx != -1) {
                val base64Part = profilePictureUrl.substring(commaIdx + 1).trim()
                return android.util.Base64.decode(base64Part, android.util.Base64.DEFAULT)
            }
        } catch (_: Exception) {}
    }
    return profilePictureUrl
}

/** Account avatar: the profile picture or initial when signed in, a sign-in glyph otherwise; status badge corner. */
@Composable
private fun AccountAvatar(
    agent: AgentKind,
    entry: AgentStatusEntry,
    initial: Char?,
    pictureUrl: String? = null,
    size: Dp = 26.dp
) {
    val accent = agent.accent()
    Box(Modifier.size(size)) {
        val ring = Modifier.size(size).clip(CircleShape).border(1.5.dp, accent.copy(alpha = 0.7f), CircleShape)
        when {
            !entry.isReady -> Box(ring.background(accent.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) {
                if (entry.isSignedOut) {
                    Icon(Icons.AutoMirrored.Outlined.Login, null, tint = accent, modifier = Modifier.size(size * 0.5f))
                } else {
                    AgentMark(agent, size = size)
                }
            }
            pictureUrl != null -> SubcomposeAsyncImage(
                model = ImageRequest.Builder(LocalContext.current).data(parseProfileAvatarModel(pictureUrl)).crossfade(true).build(),
                contentDescription = null,
                modifier = ring,
                contentScale = ContentScale.Crop,
                loading = { InitialCircle(initial, accent, size) },
                error = { InitialCircle(initial, accent, size) }
            )
            else -> Box(ring) { InitialCircle(initial, accent, size) }
        }
        Box(
            Modifier
                .align(Alignment.BottomEnd)
                .offset(x = 2.dp, y = 2.dp)
                .size(size * 0.38f)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surface)
                .padding(1.5.dp)
                .clip(CircleShape)
                .background(entry.color)
        )
    }
}

@Composable
private fun InitialCircle(initial: Char?, accent: Color, size: Dp) {
    Box(Modifier.fillMaxSize().background(accent), contentAlignment = Alignment.Center) {
        Text((initial?.uppercaseChar() ?: '•').toString(), fontSize = (size.value * 0.44f).sp, fontWeight = FontWeight.Bold, color = Color.White)
    }
}

/** Both agents' accounts: who is signed in, plan, and sign in / out (usage lives in Settings and the model picker). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AccountsDialog(
    agy: AgentStatusEntry?,
    claude: AgentStatusEntry?,
    agyAuth: AgyHubClient.AgyAuthInfo,
    claudeStatus: ClaudeCliStatus?,
    onAgySignOut: () -> Unit,
    onAgyCancelSignIn: () -> Unit,
    onAgySettings: () -> Unit = {},
    onClaudeSignOut: () -> Unit,
    onClaudeSettings: () -> Unit,
    onDismiss: () -> Unit,
    openCode: AgentStatusEntry? = null,
    /** Version, connected providers, model count. */
    openCodeFacts: List<String> = emptyList(),
    onOpenCodeSettings: () -> Unit = {},
    codex: AgentStatusEntry? = null,
    codexEmail: String? = null,
    /** Plan, version, usage. */
    codexFacts: List<String> = emptyList(),
    onCodexSignOut: () -> Unit = {},
    onCodexSettings: () -> Unit = {}
) {
    val context = LocalContext.current
    // `agy --version`, asked from the bridge (this phone's or the server's) each time the dialog opens
    val agyCli by ai.antigem.data.remote.BridgeInfo.agyCli.collectAsState()
    LaunchedEffect(Unit) { ai.antigem.data.remote.BridgeInfo.refreshAgyCli() }
    val agyVersion = agyCli?.takeIf { it.installed }?.version?.let { v ->
        Regex("\\d+(\\.\\d+)+\\S*").find(v)?.value ?: v.takeIf { it.isNotBlank() }
    }
    Dialog(onDismissRequest = onDismiss) {
        Card(
            shape = RoundedCornerShape(AntiGemDesign.radii.sheet),
            colors = CardDefaults.cardColors(containerColor = dsGroupedCanvasColor()),
            elevation = CardDefaults.cardElevation(defaultElevation = 8.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.accounts_ui_accounts), style = AntiGemDesign.typography.pageTitle, modifier = Modifier.weight(1f))
                    DsCircleIconButton(
                        icon = Icons.Outlined.Close,
                        contentDescription = stringResource(R.string.accounts_ui_close),
                        onClick = onDismiss,
                        size = 36.dp,
                        iconSize = 18.dp
                    )
                }
                Text(
                    stringResource(R.string.accounts_ui_each_agent_signs_in_on_its_own),
                    style = AntiGemDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(16.dp))

                agy?.let { entry ->
                    AccountSection(
                        entry = entry,
                        avatar = { AccountAvatar(AgentKind.AGY, entry, agyAuth.displayName.firstOrNull(), agyAuth.profilePictureUrl?.takeIf { it.isNotBlank() }, size = 44.dp) },
                        title = if (entry.isReady) agyAuth.displayName.ifBlank { AgentKind.AGY.label() } else AgentKind.AGY.label(),
                        subtitle = if (entry.isReady) agyAuth.email.ifBlank { null } else entry.detail,
                        facts = if (entry.isReady) listOfNotNull(
                            agyAuth.userTier.ifBlank { agyAuth.planName }.ifBlank { null },
                            agyVersion?.let { "CLI $it" }
                        ) else listOfNotNull(agyVersion?.let { "CLI $it" })
                    ) {
                        when {
                            entry.isReady -> {
                                if (agyAuth.upgradeSubscriptionUri.isNotBlank()) {
                                    SectionButton(agyAuth.upgradeSubscriptionText.ifBlank { stringResource(R.string.main_ui_manage_plan) }, Icons.AutoMirrored.Outlined.OpenInNew) {
                                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(agyAuth.upgradeSubscriptionUri))) }
                                    }
                                }
                                SectionButton(stringResource(R.string.accounts_ui_sign_out), Icons.AutoMirrored.Outlined.Logout, danger = true) {
                                    onAgySignOut()
                                    onDismiss()
                                }
                            }
                            entry.pending && entry.action != null -> {
                                entry.action.let { SectionButton(it.label, primary = AgentKind.AGY.accent()) { it.onClick() } }
                                SectionButton(stringResource(R.string.accounts_ui_cancel)) { onAgyCancelSignIn() }
                            }
                            else -> entry.action?.let {
                                SectionButton(it.label, primary = AgentKind.AGY.accent()) {
                                    it.onClick()
                                    onDismiss()
                                }
                            }
                        }
                        SectionButton(stringResource(R.string.accounts_ui_agy_settings), Icons.Outlined.Settings) {
                            onAgySettings()
                            onDismiss()
                        }
                    }
                }

                if (agy != null && claude != null) Spacer(Modifier.height(12.dp))

                claude?.let { entry ->
                    val auth = claudeStatus?.auth
                    AccountSection(
                        entry = entry,
                        avatar = { AccountAvatar(AgentKind.CLAUDE, entry, auth?.email?.firstOrNull(), size = 44.dp) },
                        title = AgentKind.CLAUDE.label(),
                        subtitle = if (entry.isReady) auth?.email else entry.detail,
                        facts = if (entry.isReady) listOfNotNull(
                            auth?.subscriptionType?.let { claudePlanLabel(it) },
                            auth?.authMethod?.let { claudeAuthMethodLabel(it) },
                            claudeStatus?.version?.substringBefore(" ")?.let { "CLI $it" }
                        ) else listOfNotNull(claudeStatus?.version?.substringBefore(" ")?.let { "CLI $it" })
                    ) {
                        if (entry.isReady) {
                            SectionButton(stringResource(R.string.accounts_ui_sign_out), Icons.AutoMirrored.Outlined.Logout, danger = true) { onClaudeSignOut() }
                        } else {
                            entry.action?.let {
                                SectionButton(it.label, primary = AgentKind.CLAUDE.accent()) {
                                    it.onClick()
                                    onDismiss()
                                }
                            }
                        }
                        SectionButton(stringResource(R.string.accounts_ui_claude_settings), Icons.Outlined.Settings) {
                            onClaudeSettings()
                            onDismiss()
                        }
                    }
                }

                openCode?.let { entry ->
                    if (agy != null || claude != null) Spacer(Modifier.height(12.dp))
                    OpenCodeAccountSection(entry, openCodeFacts, onOpenCodeSettings, onDismiss)
                }

                codex?.let { entry ->
                    if (agy != null || claude != null || openCode != null) Spacer(Modifier.height(12.dp))
                    CodexAccountSection(entry, codexEmail, codexFacts, onCodexSignOut, onCodexSettings, onDismiss)
                }
            }
        }
    }
}

@Composable
private fun CodexAccountSection(
    entry: AgentStatusEntry,
    email: String?,
    facts: List<String>,
    onSignOut: () -> Unit,
    onSettings: () -> Unit,
    onDismiss: () -> Unit
) {
    AccountSection(
        entry = entry,
        avatar = { AccountAvatar(AgentKind.CODEX, entry, email?.firstOrNull(), size = 44.dp) },
        title = AgentKind.CODEX.label(),
        subtitle = if (entry.isReady) email ?: stringResource(R.string.claude_settings_screen_signed_in) else entry.detail,
        facts = facts
    ) {
        if (entry.isReady) {
            SectionButton(stringResource(R.string.accounts_ui_sign_out), Icons.AutoMirrored.Outlined.Logout, danger = true) { onSignOut() }
        } else {
            entry.action?.let {
                SectionButton(it.label, primary = AgentKind.CODEX.accent()) {
                    it.onClick()
                    onDismiss()
                }
            }
        }
        SectionButton(stringResource(R.string.accounts_ui_codex_settings), Icons.Outlined.Settings) {
            onSettings()
            onDismiss()
        }
    }
}

@Composable
private fun OpenCodeAccountSection(entry: AgentStatusEntry, facts: List<String>, onSettings: () -> Unit, onDismiss: () -> Unit) {
    AccountSection(
        entry = entry,
        avatar = { AccountAvatar(AgentKind.OPENCODE, entry, null, size = 44.dp) },
        title = AgentKind.OPENCODE.label(),
        subtitle = if (entry.isReady) stringResource(R.string.main_ui_no_sign_in_each_provider_uses_its) else entry.detail,
        facts = facts
    ) {
        if (!entry.isReady) entry.action?.let {
            SectionButton(it.label, primary = AgentKind.OPENCODE.accent()) {
                it.onClick()
                onDismiss()
            }
        }
        SectionButton(if (entry.isReady) stringResource(R.string.accounts_ui_providers_settings) else stringResource(R.string.accounts_ui_opencode_settings), Icons.Outlined.Settings) {
            onSettings()
            onDismiss()
        }
    }
}

@Composable
private fun claudeAuthMethodLabel(raw: String): String = when (raw.lowercase()) {
    "claude.ai", "claudeai", "oauth" -> stringResource(R.string.main_ui_claude_account)
    "console", "api_key", "apikey" -> "Anthropic Console"
    else -> raw
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AccountSection(
    entry: AgentStatusEntry,
    avatar: @Composable () -> Unit,
    title: String,
    subtitle: String?,
    facts: List<String>,
    actions: @Composable () -> Unit
) {
    DsGroupedCard {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                avatar()
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(title, style = AntiGemDesign.typography.rowTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    subtitle?.let {
                        Text(it, style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                }
                Spacer(Modifier.width(8.dp))
                DsStatusPill(label = entry.label, dotColor = entry.color)
            }
            if (facts.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    facts.forEach { fact ->
                        Text(
                            fact,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .clip(RoundedCornerShape(AntiGemDesign.radii.pill))
                                .background(dsSoftSelectedFill())
                                .padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) { actions() }
        }
    }
}

@Composable
private fun SectionButton(
    text: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    danger: Boolean = false,
    primary: Color? = null,
    onClick: () -> Unit
) {
    val color = when {
        danger -> ai.antigem.theme.AppColors.danger
        primary != null -> primary
        else -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f)
    }
    if (primary != null) {
        DsPrimaryPillButton(
            text = text,
            leadingIcon = icon,
            onClick = onClick
        )
        return
    }
    TextButton(onClick = onClick, contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 6.dp)) {
        icon?.let {
            Icon(it, null, tint = color, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(5.dp))
        }
        Text(text, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = color)
    }
}
