package ai.antigem.ui.ide

import ai.antigem.core.resources.R
import ai.antigem.data.daemon.GitApiClient
import ai.antigem.data.daemon.GitCommitDetails
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.designsystem.DsActivityIndicator
import ai.antigem.ui.designsystem.DsFullScreenDialog
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTopBar
import ai.antigem.ui.designsystem.DsTopBarIconButton
import ai.antigem.ui.designsystem.LocalPageHeaderHeight
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import kotlinx.coroutines.launch

internal fun buildRemoteCommitWebUrl(remoteUrl: String, hash: String): String? {
    val trimmed = remoteUrl.trim().removeSuffix("/").removeSuffix(".git")
    val cleanHash = hash.trim()
    if (trimmed.isEmpty() || cleanHash.isEmpty()) return null
    val base = when {
        trimmed.startsWith("https://", ignoreCase = true) || trimmed.startsWith("http://", ignoreCase = true) -> {
            // Strip embedded credentials if any (e.g. https://token@github.com/owner/repo)
            val schemeEnd = trimmed.indexOf("://") + 3
            val rest = trimmed.substring(schemeEnd)
            val at = rest.indexOf('@')
            val slash = rest.indexOf('/')
            if (at in 0 until slash) trimmed.substring(0, schemeEnd) + rest.substring(at + 1) else trimmed
        }
        trimmed.startsWith("ssh://", ignoreCase = true) -> {
            val rest = trimmed.substring(6).substringAfter('@')
            val slash = rest.indexOf('/')
            if (slash <= 0) return null
            val host = rest.substring(0, slash).substringBefore(':')
            val path = rest.substring(slash + 1)
            "https://$host/$path"
        }
        trimmed.contains('@') && trimmed.contains(':') -> {
            val afterAt = trimmed.substringAfter('@')
            val host = afterAt.substringBefore(':')
            val path = afterAt.substringAfter(':').removePrefix("/")
            if (host.isBlank() || path.isBlank()) return null
            "https://$host/$path"
        }
        else -> return null
    }
    val lower = base.lowercase()
    return when {
        "bitbucket.org/" in lower -> "$base/commits/$cleanHash"
        "gitlab.com/" in lower || "/gitlab/" in lower -> "$base/-/commit/$cleanHash"
        else -> "$base/commit/$cleanHash"
    }
}

/** Open a full commit detail for an explicit, conversation-owned reference. */
@Composable
internal fun CommitReferenceDialog(
    reference: IdeDaemonManager.CommitReference,
    fromProjectHistory: Boolean = false,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    var resolvedProjectPath by remember(reference) { mutableStateOf(reference.projectPath) }
    var webCommitUrl by remember(reference) { mutableStateOf<String?>(null) }
    var details by remember(reference) { mutableStateOf<GitCommitDetails?>(null) }
    var loading by remember(reference) { mutableStateOf(true) }
    var openingDiff by remember(reference) { mutableStateOf(false) }
    var error by remember(reference) { mutableStateOf<String?>(null) }
    var reloadNonce by remember(reference) { mutableIntStateOf(0) }

    fun sameConnection() = reference.connectionScope == ai.antigem.data.local.RustPublicServices.gitConnectionScope()
    fun copyHash(hash: String, label: String = context.getString(R.string.ide_git_copied_sha, hash)) {
        clipboard.setText(AnnotatedString(hash))
        AppToastHelper.showToast(label, ChatToastType.SUCCESS)
    }

    LaunchedEffect(reference, reloadNonce) {
        loading = true
        error = null
        var effectivePath = reference.projectPath
        var loaded = if (sameConnection()) GitApiClient.getCommitDetails(effectivePath, reference.hash) else null
        // A history row already belongs to one exact project; never look it up in another checkout.
        val fallbackProject = if (!fromProjectHistory) {
            IdeDaemonManager.activeProject.value?.path?.removePrefix("file://")?.takeIf {
                it.isNotBlank() && it != effectivePath
            }
        } else null
        if (loaded == null && fallbackProject != null && sameConnection()) {
            val fallbackLoaded = GitApiClient.getCommitDetails(fallbackProject, reference.hash)
            if (fallbackLoaded != null) {
                effectivePath = fallbackProject
                loaded = fallbackLoaded
            }
        }
        val remoteUrl = if (sameConnection()) {
            GitApiClient.getConfig(effectivePath)?.remoteUrl?.takeIf { it.isNotBlank() }
                ?: fallbackProject?.let { GitApiClient.getConfig(it)?.remoteUrl?.takeIf { u -> u.isNotBlank() } }
        } else null
        if (sameConnection()) {
            resolvedProjectPath = effectivePath
            details = loaded
            webCommitUrl = remoteUrl?.let { buildRemoteCommitWebUrl(it, loaded?.hash ?: reference.hash) }
        } else {
            details = null
            webCommitUrl = null
        }
        loading = false
        if (details == null) error = context.getString(R.string.ide_git_commit_unavailable_with_sha, reference.hash)
    }

    val commit = details
    val fullHash = commit?.hash ?: reference.hash
    val displayHash = commit?.shortHash?.ifBlank { reference.hash.take(7) } ?: reference.hash

    fun openDiff(commitHash: String, filePath: String) {
        if (openingDiff) return
        openingDiff = true
        error = null
        scope.launch {
            try {
                val diff = if (sameConnection()) {
                    GitApiClient.getCommitFileDiff(resolvedProjectPath, commitHash, filePath)
                } else null
                if (diff != null && sameConnection()) {
                    if (!fromProjectHistory) {
                        IdeDaemonManager.setActiveProject(
                            ProjectItem(
                                name = resolvedProjectPath.substringAfterLast('/'),
                                path = resolvedProjectPath,
                            ),
                        )
                    }
                    val path = if (fromProjectHistory || filePath.startsWith("/")) filePath
                        else "${resolvedProjectPath.trimEnd('/')}/$filePath"
                    IdeDaemonManager.openDiffTab(path, diff, false, commitHash, diffReviewWorkspace = resolvedProjectPath)
                    onDismiss()
                } else {
                    error = context.getString(R.string.ide_git_commit_diff_failed)
                }
            } finally {
                openingDiff = false
            }
        }
    }

    DsFullScreenDialog(onDismissRequest = onDismiss) {
        DsPageFrame(
            overlayHeader = true,
            containerColor = dsGroupedCanvasColor(),
            header = {
                DsTopBar(
                    title = stringResource(R.string.ide_git_commit_title),
                    navigationIcon = DsRoundedIcons.Back,
                    navigationDescription = stringResource(R.string.agent_approval_panel_back),
                    onNavigateBack = onDismiss,
                ) {
                    DsTopBarIconButton(
                        icon = DsRoundedIcons.Copy,
                        contentDescription = stringResource(
                            if (commit != null) R.string.ide_git_copy_full_sha else R.string.ide_git_copy_sha,
                        ),
                        onClick = {
                            if (commit != null) copyHash(fullHash, context.getString(R.string.ide_git_copied_full_sha))
                            else copyHash(fullHash)
                        },
                    )
                    webCommitUrl?.let { url ->
                        val label = if (commit == null && "github.com/" in url.lowercase()) {
                            R.string.ide_git_open_github
                        } else R.string.ide_git_open_browser
                        DsTopBarIconButton(
                            icon = DsRoundedIcons.External,
                            contentDescription = stringResource(label),
                            onClick = {
                                runCatching { uriHandler.openUri(url) }
                                    .onFailure {
                                        AppToastHelper.showToast(
                                            context.getString(R.string.ide_git_open_commit_failed),
                                            ChatToastType.ERROR,
                                        )
                                    }
                            },
                        )
                    }
                    if (!loading && commit == null) {
                        DsTopBarIconButton(
                            icon = DsRoundedIcons.Refresh,
                            contentDescription = stringResource(R.string.ide_git_retry_commit),
                            onClick = { reloadNonce++ },
                        )
                    }
                }
            },
        ) {
            val headerHeight = LocalPageHeaderHeight.current
            val canCopyShortHash = displayHash != fullHash
            LazyColumn(
                modifier = Modifier.fillMaxSize().navigationBarsPadding(),
                contentPadding = PaddingValues(
                    start = AgclioDesign.spacing.screenHorizontal,
                    end = AgclioDesign.spacing.screenHorizontal,
                    top = headerHeight + AgclioDesign.spacing.sm,
                    bottom = AgclioDesign.spacing.xl,
                ),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
            ) {
                item("commit_identity") {
                    DsSettingsRow(
                        title = displayHash,
                        subtitle = resolvedProjectPath,
                        icon = DsRoundedIcons.Branch,
                        trailing = if (canCopyShortHash) {
                            {
                                DsIconButton(
                                    icon = DsRoundedIcons.Copy,
                                    label = stringResource(R.string.ide_git_copy_sha),
                                    onClick = { copyHash(displayHash) },
                                )
                            }
                        } else null,
                    )
                }
                if (loading) {
                    item("commit_loading") { DsLoadingRow(stringResource(R.string.ide_git_loading_commit)) }
                } else if (commit == null) {
                    item("commit_unavailable") {
                        Column(
                            modifier = Modifier.padding(AgclioDesign.spacing.md),
                            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                        ) {
                            DsSectionHeader(title = stringResource(R.string.ide_git_commit_unavailable))
                            Text(
                                text = stringResource(R.string.ide_git_commit_unavailable_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                } else {
                    item("commit_summary") {
                        Column(
                            modifier = Modifier.padding(AgclioDesign.spacing.md),
                            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                        ) {
                            DsSectionHeader(
                                title = commit.subject.ifBlank { stringResource(R.string.ide_git_no_commit_message) },
                                subtitle = listOf(
                                    commit.author.ifBlank { stringResource(R.string.ide_git_unknown_author) },
                                    commit.date,
                                ).filter(String::isNotBlank).joinToString(" · "),
                            )
                            if (commit.body.isNotBlank()) {
                                SelectionContainer {
                                    Text(
                                        text = commit.body.trim(),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
                        }
                    }
                    item("commit_file_heading") {
                        DsSectionHeader(
                            title = stringResource(R.string.git_source_control_view_changed_files, commit.changedFiles.size.toString()),
                            modifier = Modifier.padding(horizontal = AgclioDesign.spacing.md),
                            trailing = if (openingDiff) {
                                { DsActivityIndicator(modifier = Modifier.width(AgclioDesign.iconSizes.md)) }
                            } else null,
                        )
                    }
                    if (commit.changedFiles.isEmpty()) {
                        item("commit_no_files") {
                            Text(
                                text = stringResource(R.string.git_source_control_view_no_changed_files_in_this_commit),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = AgclioDesign.spacing.md),
                            )
                        }
                    }
                    items(commit.changedFiles) { file ->
                        val color = when (file.status) {
                            "M" -> AppColors.current.warning
                            "A" -> AppColors.current.success
                            "D" -> AppColors.current.danger
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        }
                        DsSettingsRow(
                            title = file.path.substringAfterLast('/'),
                            subtitle = file.path.substringBeforeLast('/', "").takeIf(String::isNotBlank),
                            leading = {
                                Text(
                                    text = file.status,
                                    color = color,
                                    style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.width(AgclioDesign.iconSizes.lg),
                                )
                            },
                            enabled = !openingDiff,
                            showChevron = true,
                            onClick = { openDiff(commit.hash, file.path) },
                        )
                    }
                }
            }
        }
    }
}
