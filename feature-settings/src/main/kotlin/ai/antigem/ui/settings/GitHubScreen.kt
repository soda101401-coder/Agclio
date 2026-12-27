package ai.antigem.ui.settings
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsInlineHint
import ai.antigem.ui.designsystem.DsDangerRow
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSettingsSubPage

import androidx.compose.ui.text.input.ImeAction
import ai.antigem.ui.designsystem.DsGroupedCard

import ai.antigem.theme.AgclioDesign

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.core.resources.R
import ai.antigem.navigation.LocalAppNavigator
import androidx.activity.compose.BackHandler
import androidx.compose.ui.res.stringResource
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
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
import ai.antigem.data.github.GitHubManager.PrerequisiteIssue
import ai.antigem.theme.QuotaGreen
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsFormFieldRow
import ai.antigem.ui.designsystem.DsFormGroup
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsPasswordFormFieldRow
import ai.antigem.ui.designsystem.DsSearchField
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.ui.designsystem.LocalPageHeaderHeight
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import ai.antigem.ui.designsystem.DsSegmentedContent
import ai.antigem.ui.designsystem.DsInsetBlock
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/**
 * Settings → GitHub: installs the GitHub CLI, signs in with it, makes git use that login, and lists the account's
 * repositories (clone one to open it as a project). In server mode all of it is the server's gh and git.
 */
@Composable
fun GitHubScreen(
    cardBg: Color,
    onBack: () -> Unit,
    onOpenProject: (ProjectItem) -> Unit,
    onOpenServers: () -> Unit = {}
) {
    val context = LocalContext.current
    val appNavigator = LocalAppNavigator.current
    LaunchedEffect(Unit) {
        GitHubManager.init(context)
        GitHubManager.refresh()
    }
    val state by GitHubManager.state.collectAsStateWithLifecycle()
    var selectedTab by remember { mutableStateOf(0) }
    var cloneUrl by remember { mutableStateOf<String?>(null) }
    var skippedInitialResume by remember { mutableStateOf(false) }

    LaunchedEffect(state.signedIn) {
        if (state.signedIn && !state.reposLoading) GitHubManager.loadRepos()
    }
    OnAppResume {
        if (!skippedInitialResume) {
            skippedInitialResume = true
            return@OnAppResume
        }
        GitHubManager.refresh()
        if (state.signedIn && !state.reposLoading) GitHubManager.loadRepos()
    }

    val scrollState = rememberScrollState()
    DsPageFrame(
        overlayHeader = true,
        containerColor = dsGroupedCanvasColor(),
        insets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top),
        header = {
            SettingsTopBar(
                "GitHub",
                onBack,
                scrolled = scrollState.value > 0,
                titleLeading = { ai.antigem.ui.components.ProviderBrandLogo("github", size = 24.dp) }
            )
        }
    ) {
        DsSettingsSubPage(scrollState = scrollState) {
            state.message?.let { msg ->
                DsHintBanner(
                    text = msg,
                    tone = if (state.isError) DsStatusTone.DANGER else DsStatusTone.SUCCESS,
                    actionLabel = stringResource(R.string.browser_screen_dismiss),
                    onAction = GitHubManager::clearMessage
                )
            }

            GitHubStatusCard(state, cardBg)
            if (state.runtimeLabel.isNotBlank()) Hint("运行环境：" + state.runtimeLabel)
            when {
                state.prerequisiteIssue == PrerequisiteIssue.LOCAL_RUNTIME_NOT_INSTALLED -> {
                    StepCard(stringResource(R.string.github_prereq_local_steps_title), null, cardBg) {
                        Hint(stringResource(R.string.github_prereq_local_steps_body))
                        DsButton(
                            text = stringResource(R.string.github_prereq_install_linux_cta),
                            onClick = { appNavigator.openRuntimeSetup() },
                            modifier = Modifier.fillMaxWidth(),
                            kind = DsButtonKind.PRIMARY
                        )
                        DsButton(
                            text = stringResource(R.string.github_prereq_open_servers_cta),
                            onClick = onOpenServers,
                            modifier = Modifier.fillMaxWidth(),
                            kind = DsButtonKind.SECONDARY
                        )
                        DsButton(
                            text = stringResource(R.string.agent_sheet_ui_refresh),
                            onClick = { GitHubManager.refresh() },
                            kind = DsButtonKind.TEXT,
                            minHeight = 36.dp
                        )
                    }
                }
                state.prerequisiteIssue == PrerequisiteIssue.REMOTE_SSH_DISCONNECTED -> {
                    StepCard(stringResource(R.string.github_prereq_remote_steps_title), null, cardBg) {
                        Hint(stringResource(R.string.github_prereq_remote_steps_body))
                        DsActionPair(
                            secondaryLabel = stringResource(R.string.agent_sheet_ui_refresh),
                            primaryLabel = stringResource(R.string.github_prereq_open_server_settings_cta),
                            onSecondary = { GitHubManager.refresh() },
                            onPrimary = onOpenServers,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
                state.installing || state.ghInstalled == false -> InstallCard(state, cardBg)
                state.ghInstalled == null -> {
                    val error = state.statusError
                    if (error != null) {
                        StepCard(stringResource(R.string.github_status_check_failed_title), null, cardBg) {
                            DsHintBanner(
                                text = stringResource(R.string.github_status_check_failed_summary),
                                tone = DsStatusTone.DANGER
                            )
                            DsActionPair(
                                secondaryLabel = stringResource(R.string.shared_tools_retry),
                                primaryLabel = stringResource(R.string.github_prereq_open_servers_cta),
                                onSecondary = { GitHubManager.refresh() },
                                onPrimary = onOpenServers,
                                modifier = Modifier.fillMaxWidth()
                            )
                            var diagExpanded by remember { mutableStateOf(false) }
                            DsDisclosureHeader(
                                title = stringResource(R.string.github_diagnostics_details_title),
                                expanded = diagExpanded,
                                onToggle = { diagExpanded = !diagExpanded },
                                compact = true
                            )
                            DsExpandableContent(expanded = diagExpanded) {
                                Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                                    Mono(error)
                                    if (state.installLog.isNotEmpty()) DevToolLog(state.installLog)
                                    state.installError?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
                                }
                            }
                        }
                    } else Hint(if (GitHubManager.remote) stringResource(R.string.git_hub_screen_checking_the_server_for_the_github_cli) else stringResource(R.string.git_hub_screen_checking_the_terminal_for_the_github_cli))
                }
                !state.signedIn -> SignInCard(state, cardBg)
                else -> {
                    val repoTabLabel = if (state.reposLoaded) {
                        stringResource(R.string.github_screen_repositories_count, state.repos.size)
                    } else stringResource(R.string.github_screen_repositories)
                    ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector(
                        options = listOf(
                            ai.antigem.ui.designsystem.DsSegmentOption(0, stringResource(R.string.github_screen_account_and_git)),
                            ai.antigem.ui.designsystem.DsSegmentOption(1, repoTabLabel)
                        ),
                        selected = selectedTab,
                        onSelect = { selectedTab = it },
                        style = ai.antigem.ui.designsystem.DsSlidingSelectorStyle.HighContrast
                    )
                    DsSegmentedContent(
                        selected = selectedTab,
                        indexOf = { it },
                        modifier = Modifier.fillMaxWidth(),
                        label = "github_screen_tab"
                    ) { activeTab ->
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
                        ) {
                            if (activeTab == 0) {
                                AccountCard(state, cardBg)
                                GitHubAdvanced(state, cardBg)
                                GitHubSignOut(state, cardBg)
                            } else {
                                ReposCard(state, cardBg, onClone = { cloneUrl = it })
                            }
                        }
                    }
                }
            }
        }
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
    val onSurfaceDim = MaterialTheme.colorScheme.onSurfaceVariant
    GroupedSettingsSurface(count = if (account != null) 2 else 1, color = cardBg) { index ->
        if (index == 1 && account != null) {
            val context = LocalContext.current
            DsSettingsRow(
                title = stringResource(R.string.git_hub_screen_open_profile),
                icon = DsRoundedIcons.External,
                onClick = { openUrl(context, account.htmlUrl) }
            )
        } else {
            Row(
                Modifier.fillMaxWidth().padding(AgclioDesign.spacing.cardPadding),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (account?.avatarUrl != null) {
                    AsyncImage(
                        model = account.avatarUrl, contentDescription = stringResource(R.string.settings_github_avatar, account.login),
                        modifier = Modifier.size(36.dp).clip(CircleShape).background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f))
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f)),
                        contentAlignment = Alignment.Center
                    ) {
                        ai.antigem.ui.components.ProviderBrandLogo("github", size = 20.dp)
                    }
                }
                Spacer(Modifier.width(AgclioDesign.spacing.md))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    val title = when {
                        account != null -> account.name ?: account.login
                        state.signedIn -> stringResource(R.string.git_hub_screen_status_signed_in)
                        state.prerequisiteIssue == PrerequisiteIssue.LOCAL_RUNTIME_NOT_INSTALLED ->
                            stringResource(R.string.github_prereq_local_title)
                        state.prerequisiteIssue == PrerequisiteIssue.REMOTE_SSH_DISCONNECTED ->
                            stringResource(R.string.github_prereq_remote_title)
                        state.installing -> stringResource(R.string.full_screen_local_tools_installer_installing)
                        state.ghInstalled == false -> stringResource(R.string.git_hub_screen_status_cli_missing)
                        state.ghInstalled == true -> stringResource(R.string.settings_signed_out)
                        state.statusError != null -> stringResource(R.string.github_status_check_failed_title)
                        else -> "GitHub"
                    }
                    Text(
                        title,
                        style = AgclioDesign.typography.rowTitle,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    val subtitle = when {
                        account != null -> "@${account.login}"
                        state.signedIn -> state.accountError ?: stringResource(R.string.git_hub_screen_loading_account_details)
                        state.prerequisiteIssue == PrerequisiteIssue.LOCAL_RUNTIME_NOT_INSTALLED ->
                            stringResource(R.string.github_prereq_local_subtitle)
                        state.prerequisiteIssue == PrerequisiteIssue.REMOTE_SSH_DISCONNECTED ->
                            stringResource(R.string.github_prereq_remote_subtitle)
                        state.installing -> stringResource(
                            if (state.installProcessing) R.string.component_transfer_gh_processing else R.string.component_transfer_gh
                        )
                        state.ghInstalled == false -> stringResource(
                            if (GitHubManager.remote) R.string.git_hub_screen_status_install_server
                            else R.string.git_hub_screen_status_install_below
                        )
                        state.ghInstalled == true -> stringResource(R.string.git_hub_screen_status_sign_in_below)
                        state.statusError != null -> stringResource(R.string.github_status_check_failed_summary)
                        else -> stringResource(R.string.git_hub_screen_status_checking)
                    }
                    Text(subtitle, style = AgclioDesign.typography.rowSubtitle, color = onSurfaceDim, maxLines = 2, overflow = TextOverflow.Ellipsis)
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
private fun InstallCard(state: GitHubManager.State, cardBg: Color) {
    val context = LocalContext.current
    StepCard(stringResource(R.string.git_hub_screen_install_github_cli), null, cardBg) {
        if (GitHubManager.remote) {
            Hint(stringResource(R.string.git_hub_screen_the_github_cli_gh_isn_t_installed))
            Mono("sudo apt install gh        # Debian / Ubuntu\nsudo dnf install gh        # Fedora\nbrew install gh            # macOS / Homebrew")
            DsActionPair(
                secondaryLabel = stringResource(R.string.git_hub_screen_install_guide),
                primaryLabel = stringResource(R.string.agent_sheet_ui_refresh),
                onSecondary = { openUrl(context, GitHubManager.INSTALL_DOCS_URL) },
                onPrimary = { GitHubManager.refresh() },
                modifier = Modifier.fillMaxWidth()
            )
            return@StepCard
        }
        if (!state.installing) {
            DsButton(
                text = stringResource(R.string.git_hub_screen_install_gh),
                modifier = Modifier.fillMaxWidth(),
                onClick = GitHubManager::installGh,
                kind = DsButtonKind.PRIMARY
            )
        } else {
            ComponentTransferProgress(
                label = stringResource(R.string.component_transfer_gh),
                downloaded = state.installDownloadedBytes,
                total = state.installTotalBytes,
                processingLabel = if (state.installProcessing)
                    stringResource(R.string.component_transfer_gh_processing) else null
            )
        }
        if (state.installLog.isNotEmpty()) DevToolLog(state.installLog)
        state.installError?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
    }
}

@Composable
private fun SignInCard(state: GitHubManager.State, cardBg: Color) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    StepCard(stringResource(R.string.git_hub_screen_sign_in_to_github), null, cardBg) {
        state.ghVersion?.let { Hint(it) }
        state.authProblem?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
        when (val login = state.login) {
            Login.Idle, is Login.Failed -> {
                if (login is Login.Failed) {
                    DsHintBanner(text = login.message, tone = DsStatusTone.DANGER)
                }
                DsButton(
                    text = stringResource(R.string.git_hub_screen_sign_in_with_browser),
                    modifier = Modifier.fillMaxWidth(),
                    onClick = GitHubManager::startBrowserLogin,
                    kind = DsButtonKind.PRIMARY
                )
                TokenLogin()
            }
            Login.Starting -> Busy(stringResource(R.string.git_hub_screen_browser_login_requesting_code)) { GitHubManager.cancelLogin() }
            is Login.WaitingForBrowser -> {
                Text(stringResource(R.string.git_hub_screen_your_one_time_code), style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                DsInsetBlock {
                    Text(
                        login.code, fontFamily = FontFamily.Monospace, fontSize = 28.sp, fontWeight = FontWeight.Bold,
                        letterSpacing = 4.sp, color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center
                    )
                }
                var stepsExpanded by remember { mutableStateOf(false) }
                DsDisclosureHeader(title = stringResource(R.string.git_hub_screen_browser_login_steps), expanded = stepsExpanded, onToggle = { stepsExpanded = !stepsExpanded }, compact = true)
                DsExpandableContent(expanded = stepsExpanded) {
                    Hint(stringResource(R.string.git_hub_screen_1_tap_the_button_below_the_code))
                }
                DsButton(
                    text = stringResource(R.string.git_hub_screen_copy_code_open_github),
                    onClick = {
                        clipboard.setText(AnnotatedString(login.code))
                        openUrl(context, login.url)
                    },
                    modifier = Modifier.fillMaxWidth(),
                    kind = DsButtonKind.PRIMARY
                )
                Busy(stringResource(R.string.git_hub_screen_browser_login_waiting)) { GitHubManager.cancelLogin() }
            }
            Login.Finishing -> Busy(stringResource(R.string.git_hub_screen_browser_login_finishing), onCancel = null)
        }
    }
}

@Composable
private fun TokenLogin() {
    val context = LocalContext.current
    var open by remember { mutableStateOf(false) }
    val title = stringResource(R.string.git_hub_screen_use_a_personal_access_token_instead)
    DsSettingsRow(title = title, icon = DsRoundedIcons.Key, showChevron = true, onClick = { open = true })
    if (open) {
        var token by remember { mutableStateOf("") }
        SettingsSheet(title = title, onDismiss = { open = false }, footer = {
            DsButton(
                text = stringResource(R.string.git_hub_screen_sign_in_with_token),
                onClick = { GitHubManager.loginWithToken(token); token = ""; open = false },
                kind = DsButtonKind.PRIMARY,
                modifier = Modifier.fillMaxWidth(),
                enabled = token.isNotEmpty()
            )
        }) {
            Hint(stringResource(R.string.git_hub_screen_classic_tokens_need_the_repo_and_read))
            DsPasswordFormFieldRow(
                label = stringResource(R.string.git_hub_screen_token),
                value = token,
                onValueChange = { token = it.trim() },
                showDescription = stringResource(R.string.settings_form_show_token),
                hideDescription = stringResource(R.string.settings_form_hide_token),
                showDivider = false,
                imeAction = ImeAction.Done
            )
            DsButton(
                text = stringResource(R.string.git_hub_screen_create_a_token_on_github),
                onClick = { openUrl(context, GitHubManager.TOKEN_URL) },
                kind = DsButtonKind.TEXT
            )
        }
    }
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
private fun AccountCard(state: GitHubManager.State, cardBg: Color) {
    val account = state.account
    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        DsSectionHeader(stringResource(R.string.settings_github_account_info))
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
                DsSettingsRow(title = title, trailingText = value)
            }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        DsSectionHeader(stringResource(R.string.settings_github_development))
        val details = listOfNotNull(
            stringResource(R.string.settings_github_git_auth) to stringResource(
                if (state.gitCredentialHelper) R.string.settings_github_enabled else R.string.settings_github_disabled
            ),
            state.gitProtocol?.let { stringResource(R.string.git_hub_screen_git_protocol) to it.uppercase() },
            state.ghVersion?.let { "GitHub CLI" to it.removePrefix("gh version ").substringBefore(' ') },
            stringResource(R.string.git_hub_screen_runs_on) to state.runtimeLabel.ifBlank {
                stringResource(if (GitHubManager.remote) R.string.git_hub_screen_server else R.string.git_hub_screen_this_phone)
            }
        )
        GroupedSettingsSurface(details.size, cardBg) { index ->
            val (title, value) = details[index]
            DsSettingsRow(title = title, trailingText = value)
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
        DsSettingsRow(title = title, trailingText = value)
    }
    GitSetupCard(state, cardBg)
    state.busy?.let { Busy(it, onCancel = null) }
}

@Composable
private fun GitHubSignOut(state: GitHubManager.State, cardBg: Color) {
    var confirmLogout by remember { mutableStateOf(false) }
    DsDangerRow(
        label = stringResource(R.string.accounts_ui_sign_out),
        icon = DsRoundedIcons.Logout,
        enabled = state.busy == null,
        onClick = { confirmLogout = true },
    )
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
    var showIdentity by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        DsSectionHeader("Git")
        DsGroupedCard(containerColor = cardBg) {
        Column(Modifier.fillMaxWidth().padding(AgclioDesign.spacing.cardPadding), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            if (!state.gitInstalled) {
                Text(if (GitHubManager.remote) stringResource(R.string.github_screen_git_not_installed_remote) else stringResource(R.string.github_screen_git_not_installed_local),
                    style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.error)
                return@Column
            }
            CheckRow("git 使用你的 GitHub 登录", state.gitCredentialHelper)
            if (!state.gitCredentialHelper) {
                Hint(stringResource(R.string.git_hub_screen_without_this_git_asks_for_a_password))
                DsButton(
                    text = stringResource(R.string.git_hub_screen_set_up_git),
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { GitHubManager.setupGit() },
                    kind = DsButtonKind.PRIMARY,
                    enabled = state.busy == null
                )
            }
        }
        if (state.gitInstalled) {
            DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
            DsSettingsRow(
                title = stringResource(R.string.git_hub_screen_commit_identity),
                subtitle = listOfNotNull(state.gitUserName, state.gitUserEmail).joinToString(" · ").ifBlank {
                    stringResource(R.string.settings_form_identity_none)
                },
                icon = DsRoundedIcons.Account,
                showChevron = true,
                onClick = { showIdentity = true }
            )
        }
        }
    }
    if (showIdentity) {
        var name by remember(state.gitUserName, account) { mutableStateOf(state.gitUserName ?: account?.name ?: account?.login.orEmpty()) }
        var email by remember(state.gitUserEmail, account) { mutableStateOf(state.gitUserEmail ?: account?.email ?: account?.noreplyEmail.orEmpty()) }
        val changed = name.trim() != state.gitUserName.orEmpty() || email.trim() != state.gitUserEmail.orEmpty()
        SettingsSheet(
            title = stringResource(R.string.git_hub_screen_commit_identity),
            onDismiss = { showIdentity = false },
            footer = {
                DsButton(
                    text = stringResource(R.string.claude_providers_page_save),
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { GitHubManager.setGitIdentity(name, email); showIdentity = false },
                    enabled = changed && name.isNotBlank() && email.contains('@') && state.busy == null
                )
            }
        ) {
            DsFormGroup {
                DsFormFieldRow(
                    label = "user.name",
                    value = name,
                    onValueChange = { name = it },
                    placeholder = stringResource(R.string.settings_form_git_name),
                    imeAction = ImeAction.Next
                )
                DsFormFieldRow(
                    label = "user.email",
                    value = email,
                    onValueChange = { email = it.trim() },
                    placeholder = "you@example.com",
                    showDivider = false,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Done)
                )
            }
            if (account != null && account.email == null) {
                Hint(stringResource(R.string.git_hub_screen_your_github_email_is_private_keeps_it, account.noreplyEmail.toString()))
            }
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
    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        DsSectionHeader(
            if (state.reposLoaded) stringResource(R.string.github_screen_repositories_count, state.repos.size)
            else stringResource(R.string.github_screen_repositories)
        )
        DsGroupedCard(
            containerColor = cardBg,
            contentPadding = PaddingValues(AgclioDesign.spacing.cardPadding),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
        ) {
            state.reposError?.let { DsInlineHint(text = it, tone = DsStatusTone.DANGER) }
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
                if (i > 0) DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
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
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    Box {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .clickable { menu = true }
                .padding(vertical = AgclioDesign.spacing.sm),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    if (repo.isPrivate) DsRoundedIcons.Lock else DsRoundedIcons.Repository,
                    contentDescription = null,
                    tint = dim,
                    modifier = Modifier.size(18.dp)
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        if (repo.owner.equals(ownLogin, true)) repo.name else repo.fullName,
                        style = AgclioDesign.typography.rowTitle,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (repo.isPrivate) Pill(stringResource(R.string.agy_cloud_ui_private), Amber)
                    if (repo.isFork) Pill(stringResource(R.string.git_hub_screen_fork), MaterialTheme.colorScheme.primary)
                    if (repo.isArchived) Pill(stringResource(R.string.git_hub_screen_archived), dim)
                }
                repo.description?.let {
                    Text(
                        it,
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                val meta = listOfNotNull(repo.language, if (repo.stars > 0) "${repo.stars} stars" else null, repo.pushedAt?.take(10)?.let { "更新于 $it" })
                if (meta.isNotEmpty()) {
                    Text(
                        meta.joinToString("  ·  "),
                        style = AgclioDesign.typography.rowSubtitle,
                        color = dim,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
        DsAnchoredPopup(expanded = menu, onDismissRequest = { menu = false }) {
            DsActionItem(
                text = { Text(stringResource(R.string.git_hub_screen_clone_and_open)) },
                leadingIcon = { Icon(DsRoundedIcons.Download, null) },
                onClick = { menu = false; onClone() }
            )
            DsActionItem(
                text = { Text(stringResource(R.string.git_hub_screen_open_on_github)) },
                leadingIcon = { Icon(DsRoundedIcons.External, null) },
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

/** Runs [onResume] when the app comes back to the front (e.g. from the browser after signing in). */
@Composable
private fun OnAppResume(onResume: () -> Unit) {
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    val latest = rememberUpdatedState(onResume)
    DisposableEffect(owner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) latest.value()
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
}

private fun openUrl(context: android.content.Context, url: String) {
    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}
