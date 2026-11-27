package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.core.resources.R
import androidx.activity.compose.BackHandler
import androidx.compose.ui.res.stringResource
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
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
import coil.compose.AsyncImage
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.data.github.GitHubManager
import ai.antigem.data.github.GitHubManager.Login
import ai.antigem.theme.QuotaGreen
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsPasswordField
import ai.antigem.ui.designsystem.DsSearchField
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField

/**
 * Settings → GitHub: installs the GitHub CLI, signs in with it, makes git use that login, and lists the account's
 * repositories (clone one to open it as a project). In server mode all of it is the server's gh and git.
 */
@Composable
fun GitHubScreen(cardBg: Color, cardBorder: BorderStroke, onBack: () -> Unit, onOpenProject: (ProjectItem) -> Unit) {
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        GitHubManager.init(context)
        GitHubManager.refresh()
    }
    val state by GitHubManager.state.collectAsState()
    var advanced by remember { mutableStateOf(false) }
    var showRepos by remember { mutableStateOf(false) }
    var showAccount by remember { mutableStateOf(false) }
    BackHandler(enabled = advanced) { advanced = false }
    var cloneUrl by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(state.signedIn) {
        if (state.signedIn && !state.reposLoaded && !state.reposLoading) GitHubManager.loadRepos()
    }

    Column(Modifier.fillMaxSize()) {
        SettingsTopBar(
            if (advanced) stringResource(R.string.settings_github_advanced) else "GitHub",
            { if (advanced) advanced = false else onBack() }
        ) {
            if (state.refreshing) CircularProgressIndicator(Modifier.padding(horizontal = 12.dp).size(22.dp), strokeWidth = 2.dp)
            else DsIconButton(
                icon = DsRoundedIcons.Refresh,
                label = stringResource(R.string.agent_sheet_ui_refresh),
                onClick = { GitHubManager.refresh() }
            )
        }
        val overviewScroll = rememberScrollState()
        val advancedScroll = rememberScrollState()
        Column(
            Modifier.weight(1f).fillMaxWidth()
                .bouncyVerticalScroll(if (advanced) advancedScroll else overviewScroll)
                .padding(SettingsDesign.PageGutter),
            verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)
        ) {
            state.message?.let { msg ->
                DsHintBanner(
                    text = msg,
                    tone = if (state.isError) DsStatusTone.DANGER else DsStatusTone.SUCCESS,
                    actionLabel = stringResource(R.string.browser_screen_dismiss),
                    onAction = GitHubManager::clearMessage
                )
            }

            if (advanced) {
                GitHubAdvanced(state, cardBg)
            } else {
                GitHubStatusCard(state, cardBg)
                when {
                    state.ghInstalled == null -> Hint(if (GitHubManager.remote) stringResource(R.string.git_hub_screen_checking_the_server_for_the_github_cli) else stringResource(R.string.git_hub_screen_checking_the_terminal_for_the_github_cli))
                    state.ghInstalled == false || state.installing -> InstallCard(state, cardBg, cardBorder)
                    !state.signedIn -> SignInCard(state, cardBg, cardBorder)
                    else -> {
                        DevToolMenu(listOf(
                            DevToolEntry("账号详情", Icons.Outlined.Person) { showAccount = true },
                            DevToolEntry("Git 配置", Icons.Outlined.Settings, if (state.gitCredentialHelper) "已配置" else null, state.gitCredentialHelper) { advanced = true },
                            DevToolEntry("仓库", Icons.Outlined.Book, if (state.reposLoaded) state.repos.size.toString() else null) { showRepos = true }
                        ), cardBg)
                        GitHubSignOut(state, cardBg)
                    }
                }
            }
        }
    }

    if (showAccount) SettingsSubPage(title = "GitHub 账号", onBack = { showAccount = false }) {
        AccountCard(state, cardBg, onAdvanced = { showAccount = false; advanced = true })
    }
    if (showRepos) SettingsSubPage(title = "GitHub 仓库", onBack = { showRepos = false }) {
        ReposCard(state, cardBg, onClone = { showRepos = false; cloneUrl = it })
    }

    cloneUrl?.let { url ->
        ai.antigem.ui.components.GitCloneDialog(
            initialUrl = url,
            onCloned = { project ->
                cloneUrl = null
                onOpenProject(project)
            },
            onDismiss = { cloneUrl = null }
        )
    }
}

@Composable
private fun GitHubStatusCard(state: GitHubManager.State, cardBg: Color) {
    val account = state.account
    val onSurfaceDim = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
    GroupedSettingsSurface(count = if (account != null) 2 else 1, color = cardBg) { index ->
        if (index == 1 && account != null) {
            val context = LocalContext.current
            SettingsDetailRow(
                stringResource(R.string.git_hub_screen_open_profile),
                icon = DsRoundedIcons.External,
                onClick = { openUrl(context, account.htmlUrl) }
            )
        } else {
            Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                if (account?.avatarUrl != null) {
                    AsyncImage(
                        model = account.avatarUrl, contentDescription = stringResource(R.string.settings_github_avatar, account.login),
                        modifier = Modifier.size(52.dp).clip(CircleShape).background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f))
                    )
                } else {
                    val (icon, tint) = when {
                        state.ghInstalled == false -> DsRoundedIcons.Download to Amber
                        state.signedIn -> DsRoundedIcons.Account to QuotaGreen
                        else -> DsRoundedIcons.Branch to onSurfaceDim
                    }
                    Box(Modifier.size(52.dp).clip(RoundedCornerShape(12.dp)).background(tint.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) {
                        Icon(icon, null, tint = tint, modifier = Modifier.size(28.dp))
                    }
                }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    val title = when {
                        account != null -> account.name ?: account.login
                        state.signedIn -> "已登录"
                        state.ghInstalled == false -> "未安装 GitHub CLI"
                        state.ghInstalled == true -> "未登录"
                        else -> "GitHub"
                    }
                    Text(title, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val subtitle = when {
                        account != null -> "@${account.login}"
                        state.signedIn -> state.accountError ?: "正在加载账号…"
                        state.ghInstalled == false -> if (GitHubManager.remote) "请先在服务器上安装 gh 再继续" else "在下方安装即可开始"
                        state.ghInstalled == true -> "在下方登录"
                        else -> "检查中…"
                    }
                    Text(subtitle, fontSize = 12.sp, color = onSurfaceDim, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                if (state.signedIn) Pill(stringResource(R.string.git_hub_screen_signed_in), QuotaGreen)
                account?.plan?.let { plan ->
                    Spacer(Modifier.width(4.dp))
                    Pill(plan.uppercase(), QuotaGreen)
                }
            }
        }
    }
}

@Composable
private fun InstallCard(state: GitHubManager.State, cardBg: Color, cardBorder: BorderStroke) {
    val context = LocalContext.current
    StepCard(1, stringResource(R.string.git_hub_screen_install_github_cli), null, cardBg, cardBorder) {
        if (GitHubManager.remote) {
            Hint(stringResource(R.string.git_hub_screen_the_github_cli_gh_isn_t_installed))
            Mono("sudo apt install gh        # Debian / Ubuntu\nsudo dnf install gh        # Fedora\nbrew install gh            # macOS / Homebrew")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DsButton(
                    text = stringResource(R.string.git_hub_screen_install_guide),
                    onClick = { openUrl(context, GitHubManager.INSTALL_DOCS_URL) },
                    kind = DsButtonKind.OUTLINE
                )
                DsButton(
                    text = stringResource(R.string.agent_sheet_ui_refresh),
                    onClick = { GitHubManager.refresh() },
                    kind = DsButtonKind.PRIMARY
                )
            }
            return@StepCard
        }
        if (!state.installing) {
            Hint(stringResource(R.string.git_hub_screen_gh_isn_t_installed_in_the_terminal))
            DsButton(
                text = stringResource(R.string.git_hub_screen_install_gh),
                onClick = GitHubManager::installGh,
                kind = DsButtonKind.PRIMARY,
                leadingIcon = DsRoundedIcons.Download
            )
        } else {
            DsLoadingRow(label = state.installLog.lastOrNull { !it.startsWith("$") } ?: stringResource(R.string.claude_login_dialog_starting))
        }
        if (state.installLog.isNotEmpty()) DevToolLog(state.installLog)
        state.installError?.let { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.error) }
    }
}

@Composable
private fun SignInCard(state: GitHubManager.State, cardBg: Color, cardBorder: BorderStroke) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    StepCard(1, stringResource(R.string.git_hub_screen_sign_in_to_github), null, cardBg, cardBorder) {
        state.ghVersion?.let { Hint(it) }
        state.authProblem?.let { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.error) }
        when (val login = state.login) {
            Login.Idle, is Login.Failed -> {
                Hint(stringResource(R.string.git_hub_screen_sign_in_with_your_browser_github_shows))
                if (login is Login.Failed) {
                    DsHintBanner(text = login.message, tone = DsStatusTone.DANGER)
                }
                DsButton(
                    text = stringResource(R.string.git_hub_screen_sign_in_with_browser),
                    onClick = GitHubManager::startBrowserLogin,
                    kind = DsButtonKind.PRIMARY
                )
                TokenLogin()
            }
            Login.Starting -> Busy("正在向 GitHub 申请登录码…") { GitHubManager.cancelLogin() }
            is Login.WaitingForBrowser -> {
                Text(stringResource(R.string.git_hub_screen_your_one_time_code), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.primary.copy(alpha = 0.1f)) {
                    Text(
                        login.code, fontFamily = FontFamily.Monospace, fontSize = 28.sp, fontWeight = FontWeight.Bold,
                        letterSpacing = 4.sp, color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 14.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center
                    )
                }
                Hint(stringResource(R.string.git_hub_screen_1_tap_the_button_below_the_code))
                DsButton(
                    text = stringResource(R.string.git_hub_screen_copy_code_open_github),
                    onClick = {
                        clipboard.setText(AnnotatedString(login.code))
                        openUrl(context, login.url)
                    },
                    modifier = Modifier.fillMaxWidth(),
                    kind = DsButtonKind.PRIMARY
                )
                Busy("正在等待你在浏览器中确认…") { GitHubManager.cancelLogin() }
            }
            Login.Finishing -> Busy("正在完成登录并配置 git…", onCancel = null)
        }
    }
}

@Composable
private fun TokenLogin() {
    val context = LocalContext.current
    var open by remember { mutableStateOf(false) }
    var token by remember { mutableStateOf("") }
    DsButton(
        text = if (open) stringResource(R.string.git_hub_screen_hide_token_sign_in) else stringResource(R.string.git_hub_screen_use_a_personal_access_token_instead),
        onClick = { open = !open },
        kind = DsButtonKind.TEXT,
        minHeight = 36.dp
    )
    if (!open) return
    Hint(stringResource(R.string.git_hub_screen_classic_tokens_need_the_repo_and_read))
    DsButton(
        text = stringResource(R.string.git_hub_screen_create_a_token_on_github),
        onClick = { openUrl(context, GitHubManager.TOKEN_URL) },
        kind = DsButtonKind.TEXT,
        minHeight = 36.dp
    )
    DsPasswordField(
        value = token,
        onValueChange = { token = it.trim() },
        label = stringResource(R.string.git_hub_screen_token),
        showDescription = stringResource(R.string.git_hub_screen_token),
        hideDescription = stringResource(R.string.git_hub_screen_token),
        modifier = Modifier.fillMaxWidth()
    )
    DsButton(
        text = stringResource(R.string.git_hub_screen_sign_in_with_token),
        onClick = { GitHubManager.loginWithToken(token); token = "" },
        kind = DsButtonKind.PRIMARY,
        enabled = token.isNotEmpty()
    )
}

@Composable
private fun Busy(text: String, onCancel: (() -> Unit)?) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        DsLoadingRow(label = text, modifier = Modifier.weight(1f))
        if (onCancel != null) DsButton(
            text = stringResource(R.string.accounts_ui_cancel),
            onClick = onCancel,
            kind = DsButtonKind.TEXT,
            minHeight = 36.dp
        )
    }
}

@Composable
private fun AccountCard(state: GitHubManager.State, cardBg: Color, onAdvanced: () -> Unit) {
    val account = state.account
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SettingsSectionTitle(stringResource(R.string.settings_github_account_info))
        if (account == null) {
            Hint(state.accountError ?: stringResource(R.string.git_hub_screen_loading_account_details))
        } else {
            val details = listOfNotNull(
                stringResource(R.string.profile_detail_dialog_email) to (account.email ?: stringResource(R.string.agy_cloud_ui_private)),
                stringResource(R.string.git_hub_screen_repositories) to (account.publicRepos.toString() + (account.privateRepos?.let { " · $it private" } ?: "")),
                stringResource(R.string.git_hub_screen_followers) to stringResource(R.string.git_hub_screen_followers_following, account.followers.toString(), account.following.toString()),
                account.createdAt?.take(10)?.let { stringResource(R.string.git_hub_screen_member_since) to it }
            )
            GroupedSettingsSurface(details.size, cardBg) { index ->
                val (title, value) = details[index]
                SettingsDetailRow(title, value)
            }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SettingsSectionTitle(stringResource(R.string.settings_github_development))
        val details = listOfNotNull(
            stringResource(R.string.settings_github_git_auth) to stringResource(
                if (state.gitCredentialHelper) R.string.settings_github_enabled else R.string.settings_github_disabled
            ),
            state.gitProtocol?.let { stringResource(R.string.git_hub_screen_git_protocol) to it.uppercase() },
            state.ghVersion?.let { "GitHub CLI" to it.removePrefix("gh version ").substringBefore(' ') },
            stringResource(R.string.git_hub_screen_runs_on) to stringResource(
                if (GitHubManager.remote) R.string.git_hub_screen_server else R.string.git_hub_screen_this_phone
            )
        )
        GroupedSettingsSurface(details.size + 1, cardBg) { index ->
            if (index == details.size) {
                SettingsDetailRow(stringResource(R.string.settings_github_advanced), onClick = onAdvanced)
            } else {
                val (title, value) = details[index]
                SettingsDetailRow(title, value, valueColor = if (index == 0 && state.gitCredentialHelper)
                    QuotaGreen else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun GitHubAdvanced(state: GitHubManager.State, cardBg: Color) {
    val details = listOfNotNull(
        state.account?.company?.takeIf { it.isNotBlank() }?.let { stringResource(R.string.git_hub_screen_company) to it },
        state.account?.location?.takeIf { it.isNotBlank() }?.let { stringResource(R.string.file_details_dialog_location) to it },
        state.account?.blog?.takeIf { it.isNotBlank() }?.let { stringResource(R.string.git_hub_screen_website) to it },
        state.scopes?.takeIf { it.isNotBlank() }?.let { stringResource(R.string.git_hub_screen_token_scopes) to it },
        state.tokenSource?.takeIf { it.isNotBlank() }?.let { stringResource(R.string.git_hub_screen_token_stored_in) to it }
    )
    state.account?.bio?.takeIf { it.isNotBlank() }?.let { Hint(it) }
    if (details.isNotEmpty()) GroupedSettingsSurface(details.size, cardBg) { index ->
        val (title, value) = details[index]
        SettingsDetailRow(title, value)
    }
    GitSetupCard(state, cardBg)
    state.busy?.let { Busy(it, onCancel = null) }
}

@Composable
private fun GitHubSignOut(state: GitHubManager.State, cardBg: Color) {
    var confirmLogout by remember { mutableStateOf(false) }
    GroupedSettingsSurface(1, cardBg) {
        val danger = MaterialTheme.colorScheme.error
        SettingsDetailRow(
            stringResource(R.string.accounts_ui_sign_out),
            icon = Icons.AutoMirrored.Outlined.Logout,
            onClick = if (state.busy == null) ({ confirmLogout = true }) else null,
            foreground = if (state.busy == null) danger else MaterialTheme.colorScheme.onSurfaceVariant,
            iconTint = danger,
            showChevron = false
        )
    }
    state.busy?.let { Busy(it, onCancel = null) }
    if (confirmLogout) {
        DsConfirmDialog(
            title = stringResource(R.string.git_hub_screen_sign_out_of_github),
            message = "gh 会忘记此次登录，因此在重新登录之前，git 无法推送，也无法访问私有仓库" +
                (if (GitHubManager.remote) "（服务器上）" else "（终端中）") + "。已克隆的项目仍保留在原处。",
            confirmLabel = stringResource(R.string.accounts_ui_sign_out),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = { confirmLogout = false; GitHubManager.logout() },
            onDismiss = { confirmLogout = false },
            destructive = true
        )
    }
}

@Composable
private fun GitSetupCard(state: GitHubManager.State, cardBg: Color) {
    val account = state.account
    var name by remember(state.gitUserName, account) { mutableStateOf(state.gitUserName ?: account?.name ?: account?.login.orEmpty()) }
    var email by remember(state.gitUserEmail, account) { mutableStateOf(state.gitUserEmail ?: account?.email ?: account?.noreplyEmail.orEmpty()) }
    Surface(shape = RoundedCornerShape(SettingsDesign.LargeCorner), color = cardBg) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Git", fontSize = 14.5.sp, fontWeight = FontWeight.Bold)
            if (!state.gitInstalled) {
                Text(if (GitHubManager.remote) stringResource(R.string.github_screen_git_not_installed_remote) else stringResource(R.string.github_screen_git_not_installed_local),
                    fontSize = 12.5.sp, color = MaterialTheme.colorScheme.error)
                return@Column
            }
            CheckRow("git 使用你的 GitHub 登录", state.gitCredentialHelper)
            if (state.gitCredentialHelper) {
                Hint("通过 https://github.com 进行的 git clone、pull 和 push 都会使用此账号，包括终端、IDE 以及智能体命令" +
                    (if (GitHubManager.remote) "（在服务器上）。" else "。"))
            } else {
                Hint(stringResource(R.string.git_hub_screen_without_this_git_asks_for_a_password))
                DsButton(
                    text = stringResource(R.string.git_hub_screen_set_up_git),
                    onClick = { GitHubManager.setupGit() },
                    kind = DsButtonKind.PRIMARY,
                    enabled = state.busy == null
                )
            }
            DsHairlineDivider()
            Text(stringResource(R.string.git_hub_screen_commit_identity), fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
            Hint(if (state.gitUserName == null || state.gitUserEmail == null) stringResource(R.string.git_hub_screen_not_set_yet_git_won_t_commit)
                else stringResource(R.string.git_hub_screen_new_commits_are_signed_as, state.gitUserName.toString(), state.gitUserEmail.toString()))
            DsTextField(value = name, onValueChange = { name = it }, label = "user.name", singleLine = true, modifier = Modifier.fillMaxWidth())
            DsTextField(
                value = email,
                onValueChange = { email = it.trim() },
                label = "user.email",
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                modifier = Modifier.fillMaxWidth()
            )
            if (account != null && account.email == null) Hint(stringResource(R.string.git_hub_screen_your_github_email_is_private_keeps_it, account.noreplyEmail.toString()))
            val changed = name.trim() != state.gitUserName.orEmpty() || email.trim() != state.gitUserEmail.orEmpty()
            DsButton(
                text = stringResource(R.string.claude_providers_page_save),
                onClick = { GitHubManager.setGitIdentity(name, email) },
                kind = DsButtonKind.PRIMARY,
                enabled = changed && name.isNotBlank() && email.contains('@') && state.busy == null
            )
        }
    }
}

private const val REPO_PAGE = 30

@Composable
private fun ReposCard(state: GitHubManager.State, cardBg: Color, onClone: (String) -> Unit) {
    var query by remember { mutableStateOf("") }
    var shown by remember { mutableIntStateOf(REPO_PAGE) }
    val q = query.trim()
    val filtered = remember(state.repos, q) {
        if (q.isEmpty()) state.repos
        else state.repos.filter { it.fullName.contains(q, true) || it.description?.contains(q, true) == true || it.language?.contains(q, true) == true }
    }
    Surface(shape = RoundedCornerShape(SettingsDesign.LargeCorner), color = cardBg) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (state.reposLoaded) stringResource(R.string.github_screen_repositories_count, state.repos.size) else stringResource(R.string.github_screen_repositories), fontSize = 14.5.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                if (state.reposLoading) CircularProgressIndicator(Modifier.padding(8.dp).size(18.dp), strokeWidth = 2.dp)
                else DsIconButton(
                    icon = DsRoundedIcons.Refresh,
                    label = stringResource(R.string.git_hub_screen_reload_repositories),
                    onClick = GitHubManager::loadRepos,
                    iconSize = 20.dp
                )
            }
            state.reposError?.let { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.error) }
            if (state.repos.isNotEmpty()) {
                DsSearchField(
                    value = query,
                    onValueChange = { query = it; shown = REPO_PAGE },
                    placeholder = stringResource(R.string.git_clone_dialog_search_repositories),
                    clearDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
                    modifier = Modifier.fillMaxWidth()
                )
            } else if (state.reposLoaded && !state.reposLoading) {
                Hint(stringResource(R.string.git_hub_screen_no_repositories_yet))
            } else if (state.reposLoading) {
                DsLoadingRow(label = stringResource(R.string.git_clone_dialog_loading_your_repositories))
            }
            filtered.take(shown).forEachIndexed { i, repo ->
                if (i > 0) DsHairlineDivider()
                RepoRow(repo, ownLogin = state.account?.login, onClone = { onClone(repo.cloneUrl) })
            }
            if (filtered.size > shown) {
                DsButton(
                    text = stringResource(R.string.git_hub_screen_show_more_left, (filtered.size - shown).toString()),
                    onClick = { shown += REPO_PAGE },
                    kind = DsButtonKind.TEXT,
                    minHeight = 36.dp
                )
            } else if (q.isNotEmpty() && filtered.isEmpty()) {
                Hint(stringResource(R.string.git_clone_dialog_no_repository_matches, q.toString()))
            }
        }
    }
}

@Composable
private fun RepoRow(repo: GitHubManager.Repo, ownLogin: String?, onClone: () -> Unit) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var menu by remember { mutableStateOf(false) }
    val dim = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
    Box {
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { menu = true }.padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(if (repo.isPrivate) DsRoundedIcons.Lock else Icons.Outlined.Book, null, tint = dim, modifier = Modifier.size(15.dp))
                Text(
                    if (repo.owner.equals(ownLogin, true)) repo.name else repo.fullName,
                    fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false)
                )
                if (repo.isPrivate) Pill(stringResource(R.string.agy_cloud_ui_private), Amber)
                if (repo.isFork) Pill(stringResource(R.string.git_hub_screen_fork), MaterialTheme.colorScheme.primary)
                if (repo.isArchived) Pill(stringResource(R.string.git_hub_screen_archived), dim)
            }
            repo.description?.let { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f), maxLines = 2, overflow = TextOverflow.Ellipsis) }
            val meta = listOfNotNull(repo.language, if (repo.stars > 0) "★ ${repo.stars}" else null, repo.pushedAt?.take(10)?.let { "更新于 $it" })
            if (meta.isNotEmpty()) Text(meta.joinToString("  ·  "), fontSize = 11.sp, color = dim)
        }
        DsAnchoredPopup(expanded = menu, onDismissRequest = { menu = false }) {
            DsActionItem(
                text = { Text(stringResource(R.string.git_hub_screen_clone_and_open)) },
                leadingIcon = { Icon(Icons.Outlined.CloudDownload, null) },
                onClick = { menu = false; onClone() }
            )
            DsActionItem(
                text = { Text(stringResource(R.string.git_hub_screen_open_on_github)) },
                leadingIcon = { Icon(Icons.Outlined.OpenInBrowser, null) },
                onClick = { menu = false; openUrl(context, repo.htmlUrl) }
            )
            DsActionItem(
                text = { Text(stringResource(R.string.git_hub_screen_copy_clone_url)) },
                leadingIcon = { Icon(DsRoundedIcons.Copy, null) },
                onClick = { menu = false; clipboard.setText(AnnotatedString(repo.cloneUrl)) }
            )
        }
    }
}

private fun openUrl(context: android.content.Context, url: String) {
    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}
