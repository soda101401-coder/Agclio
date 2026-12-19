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
import ai.antigem.ui.designsystem.DsAction
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsActivityIndicator
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsJoinedActionPair
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsSheetHeightCap
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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

/** Open the commit detail bottom sheet for an explicit, conversation-owned reference. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun CommitReferenceDialog(reference: IdeDaemonManager.CommitReference, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current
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
        val fallbackProject = IdeDaemonManager.activeProject.value?.path?.removePrefix("file://")?.takeIf {
            it.isNotBlank() && it != effectivePath
        }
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

    val displayHash = details?.shortHash?.ifBlank { reference.hash.take(7) } ?: reference.hash
    val scheme = MaterialTheme.colorScheme
    val cardColor = scheme.surfaceContainerHigh
    val hairlineBorder = scheme.outlineVariant.copy(alpha = 0.45f)

    DsBottomSheet(
        onDismiss = onDismiss,
        skipPartiallyExpanded = true,
        containerColor = dsGroupedCardColor()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .dsSheetHeightCap(0.82f)
        ) {
            // Pinned Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.sm),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                        .background(AppColors.current.primary.copy(alpha = 0.14f))
                        .border(AgclioDesign.borders.hairline, AppColors.current.primary.copy(alpha = 0.25f), RoundedCornerShape(AgclioDesign.radii.sm)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = DsRoundedIcons.Branch,
                        contentDescription = null,
                        tint = AppColors.current.primary,
                        modifier = Modifier.size(18.dp)
                    )
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                    ) {
                        Text(
                            text = stringResource(R.string.ide_git_commit_title),
                            modifier = Modifier.align(Alignment.CenterVertically),
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = scheme.onSurface,
                        )
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(cardColor)
                                .border(AgclioDesign.borders.hairline, hairlineBorder, RoundedCornerShape(6.dp))
                                .align(Alignment.CenterVertically)
                                .clickable { copyHash(displayHash) }
                                .padding(horizontal = 7.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = displayHash,
                                modifier = Modifier.weight(1f, fill = false),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Medium,
                                color = AppColors.current.primary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Icon(
                                imageVector = DsRoundedIcons.Copy,
                                contentDescription = stringResource(R.string.ide_git_copy_sha),
                                tint = scheme.onSurfaceVariant,
                                modifier = Modifier.size(12.dp)
                            )
                        }
                    }
                    Text(
                        text = resolvedProjectPath,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                webCommitUrl?.takeIf { details != null }?.let { url ->
                    DsCircleIconButton(
                        icon = DsRoundedIcons.External,
                        contentDescription = stringResource(R.string.ide_git_open_browser),
                        onClick = {
                            runCatching { uriHandler.openUri(url) }
                                .onFailure { AppToastHelper.showToast(context.getString(R.string.ide_git_open_commit_failed), ChatToastType.ERROR) }
                        },
                        size = 36.dp,
                        iconSize = AgclioDesign.iconSizes.sm,
                        containerColor = cardColor,
                        contentColor = scheme.onSurfaceVariant,
                        shadowElevation = 0.dp,
                        border = null
                    )
                }
                DsCircleIconButton(
                    icon = DsRoundedIcons.Close,
                    contentDescription = stringResource(R.string.ide_git_close_commit),
                    onClick = onDismiss,
                    size = 36.dp,
                    iconSize = AgclioDesign.iconSizes.sm,
                    containerColor = cardColor,
                    contentColor = scheme.onSurfaceVariant,
                    shadowElevation = 0.dp,
                    border = null
                )
            }

            DsHairlineDivider()

            // Scrollable Body
            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
            ) {
                val bodyState = when {
                    loading -> 0
                    details == null -> 1
                    else -> 2
                }
                DsMorphingContent(
                    targetState = bodyState,
                    modifier = Modifier.fillMaxWidth(),
                    label = "commit_sheet_body"
                ) { state ->
                    when (state) {
                        0 -> {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = AgclioDesign.spacing.md),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                        ) {
                            DsActivityIndicator(modifier = Modifier.size(24.dp))
                            Text(
                                text = stringResource(R.string.ide_git_loading_commit),
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant
                            )
                        }
                    }
                        1 -> {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = AgclioDesign.spacing.lg),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(48.dp)
                                    .clip(RoundedCornerShape(AgclioDesign.radii.md))
                                    .background(AppColors.current.dangerContainer)
                                    .border(AgclioDesign.borders.hairline, AppColors.current.danger.copy(alpha = 0.3f), RoundedCornerShape(AgclioDesign.radii.md)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = DsRoundedIcons.Error,
                                    contentDescription = null,
                                    tint = AppColors.current.danger,
                                    modifier = Modifier.size(24.dp)
                                )
                            }
                            Text(
                                text = stringResource(R.string.ide_git_commit_unavailable),
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = scheme.onSurface,
                                textAlign = TextAlign.Center
                            )
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(AppColors.current.dangerContainer)
                                    .border(AgclioDesign.borders.hairline, AppColors.current.danger.copy(alpha = 0.25f), RoundedCornerShape(6.dp))
                                    .padding(horizontal = 10.dp, vertical = 4.dp)
                            ) {
                                Text(
                                    text = reference.hash,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                    color = AppColors.current.danger
                                )
                            }
                            Text(
                                text = stringResource(R.string.ide_git_commit_unavailable_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.padding(horizontal = AgclioDesign.spacing.md)
                            )
                            Spacer(modifier = Modifier.height(AgclioDesign.spacing.xs))
                            webCommitUrl?.let { url ->
                                val isGitHub = "github.com/" in url.lowercase()
                                DsButton(
                                    text = if (isGitHub) stringResource(R.string.ide_git_open_github) else stringResource(R.string.ide_git_open_browser),
                                    onClick = {
                                        runCatching { uriHandler.openUri(url) }
                                            .onFailure { AppToastHelper.showToast(context.getString(R.string.ide_git_open_commit_failed), ChatToastType.ERROR) }
                                    },
                                    kind = DsButtonKind.PRIMARY,
                                    leadingIcon = DsRoundedIcons.External,
                                    size = DsButtonSize.COMPACT,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                            if (webCommitUrl != null) {
                                DsJoinedActionPair(
                                    first = DsAction(
                                        label = stringResource(R.string.ide_git_retry_commit),
                                        onClick = { reloadNonce++ },
                                        leadingIcon = DsRoundedIcons.Refresh
                                    ),
                                    second = DsAction(
                                        label = stringResource(R.string.ide_git_copy_sha),
                                        onClick = { copyHash(reference.hash) },
                                        leadingIcon = DsRoundedIcons.Copy
                                    )
                                )
                            } else {
                                DsActionPair(
                                    secondaryLabel = stringResource(R.string.ide_git_copy_sha),
                                    primaryLabel = stringResource(R.string.ide_git_retry_commit),
                                    onSecondary = { copyHash(reference.hash) },
                                    onPrimary = { reloadNonce++ }
                                )
                            }
                        }
                    }
                        else -> {
                            val commit = details ?: return@DsMorphingContent
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
                            ) {
                        error?.let { errText ->
                            Text(
                                text = errText,
                                style = MaterialTheme.typography.bodySmall,
                                color = AppColors.current.danger,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                                    .background(AppColors.current.dangerContainer)
                                    .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.sm)
                            )
                        }

                        // Commit Summary Card
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(AgclioDesign.radii.md))
                                .background(cardColor)
                                .border(AgclioDesign.borders.hairline, hairlineBorder, RoundedCornerShape(AgclioDesign.radii.md))
                                .padding(AgclioDesign.spacing.md),
                            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                        ) {
                            Text(
                                text = commit.subject.ifBlank { stringResource(R.string.ide_git_no_commit_message) },
                                fontSize = 15.sp,
                                lineHeight = 21.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = scheme.onSurface
                            )
                            if (commit.body.isNotBlank()) {
                                Row(modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                                    Box(
                                        modifier = Modifier
                                            .width(2.dp)
                                            .fillMaxHeight()
                                            .padding(vertical = 2.dp)
                                            .background(scheme.outlineVariant.copy(alpha = 0.7f))
                                    )
                                    Text(
                                        text = commit.body.trim(),
                                        fontSize = 12.5.sp,
                                        lineHeight = 18.sp,
                                        color = scheme.onSurfaceVariant,
                                        modifier = Modifier.padding(start = AgclioDesign.spacing.sm)
                                    )
                                }
                            }
                            DsHairlineDivider()
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(22.dp)
                                        .clip(CircleShape)
                                        .background(AppColors.current.primary.copy(alpha = 0.16f)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = commit.author.trim().take(2).ifBlank { "?" },
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = AppColors.current.primary,
                                        maxLines = 1
                                    )
                                }
                                Text(
                                    text = commit.author.ifBlank { stringResource(R.string.ide_git_unknown_author) },
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = scheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Text(
                                    text = commit.date,
                                    fontSize = 11.5.sp,
                                    color = scheme.onSurfaceVariant,
                                    maxLines = 1
                                )
                            }
                        }

                        // Changed Files Section
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = stringResource(R.string.git_source_control_view_changed_files, commit.changedFiles.size.toString()),
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = scheme.onSurfaceVariant
                            )
                            if (openingDiff) {
                                DsActivityIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            }
                        }

                        if (commit.changedFiles.isEmpty()) {
                            Text(
                                text = stringResource(R.string.git_source_control_view_no_changed_files_in_this_commit),
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant
                            )
                        } else {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                commit.changedFiles.forEach { fileChange ->
                                    val (badgeBg, badgeFg) = when (fileChange.status) {
                                        "M" -> Pair(AppColors.current.warningContainer, AppColors.current.warning)
                                        "A" -> Pair(AppColors.current.successContainer, AppColors.current.success)
                                        "D" -> Pair(AppColors.current.dangerContainer, AppColors.current.danger)
                                        else -> Pair(AppColors.current.fill, AppColors.current.textSecondary)
                                    }
                                    val fileName = fileChange.path.substringAfterLast('/')
                                    val parentDir = fileChange.path.substringBeforeLast('/', "")
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                                            .background(cardColor)
                                            .border(AgclioDesign.borders.hairline, hairlineBorder, RoundedCornerShape(AgclioDesign.radii.sm))
                                            .clickable(enabled = !openingDiff) {
                                                scope.launch {
                                                    openingDiff = true
                                                    error = null
                                                    val diff = if (sameConnection())
                                                        GitApiClient.getCommitFileDiff(resolvedProjectPath, commit.hash, fileChange.path) else null
                                                    openingDiff = false
                                                    if (diff != null && sameConnection()) {
                                                        IdeDaemonManager.setActiveProject(
                                                            ProjectItem(
                                                                name = resolvedProjectPath.substringAfterLast('/'),
                                                                path = resolvedProjectPath
                                                            )
                                                        )
                                                        val path = if (fileChange.path.startsWith("/")) fileChange.path
                                                            else "${resolvedProjectPath.trimEnd('/')}/${fileChange.path}"
                                                        IdeDaemonManager.openDiffTab(path, diff, false, commit.hash, diffReviewWorkspace = resolvedProjectPath)
                                                        onDismiss()
                                                    } else {
                                                        error = context.getString(R.string.ide_git_commit_diff_failed)
                                                    }
                                                }
                                            }
                                            .padding(horizontal = AgclioDesign.spacing.md, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(22.dp)
                                                .clip(RoundedCornerShape(6.dp))
                                                .background(badgeBg),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                text = fileChange.status,
                                                fontSize = 10.5.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = badgeFg
                                            )
                                        }
                                        Column(
                                            modifier = Modifier.weight(1f),
                                            verticalArrangement = Arrangement.spacedBy(1.dp)
                                        ) {
                                            Text(
                                                text = fileName,
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.Medium,
                                                color = scheme.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            if (parentDir.isNotEmpty()) {
                                                Text(
                                                    text = parentDir,
                                                    fontFamily = FontFamily.Monospace,
                                                    fontSize = 10.5.sp,
                                                    color = scheme.onSurfaceVariant,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        }
                                        Icon(
                                            imageVector = DsRoundedIcons.Right,
                                            contentDescription = null,
                                            tint = scheme.onSurfaceVariant.copy(alpha = 0.7f),
                                            modifier = Modifier.size(14.dp)
                                        )
                                    }
                                }
                            }
                        }
                            }
                        }
                    }
                }
            }

            // Pinned Footer
            DsExpandableContent(expanded = details != null) {
                details?.let { commit ->
                    DsHairlineDivider()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.sm),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        DsButton(
                            text = stringResource(R.string.ide_git_copy_full_sha),
                            onClick = { copyHash(commit.hash, context.getString(R.string.ide_git_copied_full_sha)) },
                            kind = DsButtonKind.TEXT,
                            leadingIcon = DsRoundedIcons.Copy,
                            size = DsButtonSize.COMPACT
                        )
                    }
                }
            }
        }
    }
}
