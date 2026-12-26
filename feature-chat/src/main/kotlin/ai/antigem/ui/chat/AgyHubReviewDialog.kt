package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AgyHubClient
import ai.antigem.data.remote.services.AgyTrajectoryReview
import ai.antigem.domain.model.FileDiffEntry
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.ui.components.FileDiffCard
import ai.antigem.ui.designsystem.*
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import exa.language_server_pb.CortexStepType
import exa.language_server_pb.Step
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

private enum class AgyDiffViewMode {
    ALL,
    BY_TURN
}

internal data class AgyDiffTurnGroup(
    val id: String,
    val turnNumber: Int?,
    val title: String,
    val promptPreview: String?,
    val entries: List<FileDiffEntry>,
) {
    fun toFileDiffBlock(conversationId: String): StructuredBlock.FileDiff = StructuredBlock.FileDiff(
        id = "hub-review:$conversationId:$id",
        entries = entries,
        summary = "$title · ${entries.size} 个文件"
    )
}

internal data class AgyDiffSearchFilter(
    val includePathPatterns: List<String> = emptyList(),
    val excludePathPatterns: List<String> = emptyList(),
    val contentTerms: List<String> = emptyList(),
) {
    val isActive: Boolean
        get() = includePathPatterns.isNotEmpty() || excludePathPatterns.isNotEmpty() || contentTerms.isNotEmpty()

    fun matches(entry: FileDiffEntry): Boolean {
        if (!isActive) return true
        val normalizedPath = normalizeDiffPath(entry.path)
        if (includePathPatterns.isNotEmpty() && includePathPatterns.none { matchesDiffPathPattern(normalizedPath, it) }) {
            return false
        }
        if (excludePathPatterns.any { matchesDiffPathPattern(normalizedPath, it) }) {
            return false
        }
        if (contentTerms.isNotEmpty()) {
            val matchesContent = contentTerms.all { term ->
                normalizedPath.contains(term, ignoreCase = true) ||
                    entry.diffPreview.contains(term, ignoreCase = true)
            }
            if (!matchesContent) return false
        }
        return true
    }
}

@Composable
internal fun AgyHubReviewDialog(conversationId: String, onDismiss: () -> Unit) {
    val endpoint = AuthPreferences.currentHubUrl
    val owner by LocalServerManager.agyHubPreviewStatus.collectAsStateWithLifecycle()
    var retryNonce by remember(conversationId, endpoint) { mutableIntStateOf(0) }
    var result by remember(conversationId, endpoint, owner.hostGeneration, owner.generation, owner.accountRevision, retryNonce) {
        mutableStateOf<AgyTrajectoryReview.Snapshot?>(null)
    }
    var trajectorySteps by remember(conversationId, endpoint, owner.hostGeneration, owner.generation, owner.accountRevision, retryNonce) {
        mutableStateOf<List<Step>>(emptyList())
    }
    var failed by remember(conversationId, endpoint, owner.hostGeneration, owner.generation, owner.accountRevision, retryNonce) {
        mutableStateOf(false)
    }
    var searchQuery by remember(conversationId) { mutableStateOf("") }
    var viewMode by remember(conversationId) { mutableStateOf(AgyDiffViewMode.ALL) }

    LaunchedEffect(conversationId, endpoint, owner.hostGeneration, owner.generation, owner.accountRevision, retryNonce) {
        result = null
        trajectorySteps = emptyList()
        failed = false
        try {
            coroutineScope {
                val reviewDeferred = async { AgyTrajectoryReview.read(conversationId, endpoint) }
                val stepsDeferred = async {
                    runCatching { AgyHubClient().getCascadeTrajectorySteps(conversationId, endpoint).getOrNull() }
                        .getOrNull()
                        .orEmpty()
                }
                result = reviewDeferred.await().getOrThrow()
                trajectorySteps = stepsDeferred.await()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        }
    }

    val loading = result == null && !failed
    val filter = remember(searchQuery) { parseAgyDiffSearchFilter(searchQuery) }
    val allEntries = result?.block?.entries.orEmpty()
    val allTurnGroups = remember(allEntries, trajectorySteps) {
        buildAgyDiffTurnGroups(allEntries, trajectorySteps)
    }
    val hasTurnMetadata = allTurnGroups.any { it.turnNumber != null }
    val activeViewMode = if (hasTurnMetadata) viewMode else AgyDiffViewMode.ALL

    val filteredEntries = remember(allEntries, filter) {
        if (!filter.isActive) allEntries else allEntries.filter(filter::matches)
    }
    val filteredTurnGroups = remember(allTurnGroups, filter) {
        if (!filter.isActive) allTurnGroups
        else allTurnGroups.mapNotNull { group ->
            val matched = group.entries.filter(filter::matches)
            if (matched.isEmpty()) null else group.copy(entries = matched)
        }
    }

    val subtitle = result?.let { snapshot ->
        val total = snapshot.block.entries.size
        when {
            total == 0 -> null
            filter.isActive -> stringResource(R.string.agclio_agy_review_matches, filteredEntries.size, total)
            activeViewMode == AgyDiffViewMode.BY_TURN && hasTurnMetadata -> stringResource(R.string.agclio_agy_review_group_count, total, allTurnGroups.size)
            else -> stringResource(R.string.agclio_agy_review_files, total)
        }
    }
    val reducedMotion = AgclioDesign.reducedMotion

    val allListState = rememberLazyListState()
    val turnListState = rememberLazyListState()

    DsFullScreenDialog(onDismissRequest = onDismiss) {
        DsPageFrame(
            modifier = Modifier.imePadding(),
            overlayHeader = true,
            header = {
                Column {
                    DsTopBar(
                        title = stringResource(R.string.agclio_agy_review_title),
                        navigationIcon = DsRoundedIcons.Close,
                        navigationDescription = stringResource(R.string.accounts_ui_close),
                        onNavigateBack = onDismiss,
                    )
                    if (!loading && allEntries.isNotEmpty()) {
                        Column(
                            modifier = Modifier.padding(
                                horizontal = AgclioDesign.spacing.lg,
                                vertical = AgclioDesign.spacing.xs,
                            ),
                            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                        ) {
                            DsSearchField(
                                value = searchQuery,
                                onValueChange = { searchQuery = it },
                                placeholder = stringResource(R.string.agclio_agy_review_search),
                                clearDescription = stringResource(R.string.agclio_agy_review_clear_search),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            if (hasTurnMetadata) {
                                DsSlidingSelector(
                                    options = listOf(
                                        DsSegmentOption(AgyDiffViewMode.ALL, stringResource(R.string.agclio_agy_review_all)),
                                        DsSegmentOption(AgyDiffViewMode.BY_TURN, stringResource(R.string.agclio_agy_review_by_turn)),
                                    ),
                                    selected = activeViewMode,
                                    onSelect = { viewMode = it },
                                    equalWidth = true,
                                    size = DsSlidingSelectorSize.Compact,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                }
            },
        ) {
            val contentPadding = PaddingValues(
                start = AgclioDesign.spacing.lg,
                end = AgclioDesign.spacing.lg,
                top = LocalPageHeaderHeight.current + AgclioDesign.spacing.sm,
                bottom = AgclioDesign.spacing.lg,
            )
            AnimatedContent(
                targetState = activeViewMode,
                modifier = Modifier.fillMaxSize(),
                transitionSpec = {
                    fadeIn(AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion)) togetherWith
                        fadeOut(AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion))
                },
                label = "agyHubDiffViewMode",
            ) { mode ->
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    state = if (mode == AgyDiffViewMode.ALL) allListState else turnListState,
                    contentPadding = contentPadding,
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                ) {
                    subtitle?.let { text -> item(key = "match-count") { DsSectionFooter(text = text) } }
                    if (loading) {
                        item(key = "loading") {
                            DsLoadingRow(label = stringResource(R.string.agclio_agy_review_loading))
                        }
                    }
                    if (failed) {
                        item(key = "failed") {
                            DsHintBanner(
                                text = stringResource(R.string.agclio_agy_review_failed),
                                tone = DsStatusTone.DANGER,
                                actionLabel = stringResource(R.string.agclio_chat_shell_retry),
                                onAction = { retryNonce++ },
                            )
                        }
                    }
                    result?.let { snapshot ->
                        when {
                            snapshot.block.entries.isEmpty() -> item(key = "empty") {
                                DsEmptyState(
                                    icon = DsRoundedIcons.Diff,
                                    title = stringResource(R.string.agclio_agy_review_empty_title),
                                    subtitle = stringResource(R.string.agclio_agy_review_empty_detail),
                                    kind = DsEmptyStateKind.INLINE,
                                )
                            }
                            filteredEntries.isEmpty() -> item(key = "no-match") {
                                DsEmptyState(
                                    icon = DsRoundedIcons.SearchOff,
                                    title = stringResource(R.string.agclio_agy_review_no_match_title),
                                    subtitle = stringResource(R.string.agclio_agy_review_no_match_detail),
                                    kind = DsEmptyStateKind.INLINE,
                                )
                            }
                            mode == AgyDiffViewMode.ALL -> item(key = "all-files") {
                                val displayBlock = if (!filter.isActive) snapshot.block else snapshot.block.copy(
                                    id = "hub-review:$conversationId:filtered:${searchQuery.hashCode()}",
                                    entries = filteredEntries,
                                    summary = "原生会话变更 · ${filteredEntries.size} 个文件",
                                )
                                FileDiffCard(displayBlock, initiallyExpanded = true)
                            }
                            else -> items(filteredTurnGroups, key = { it.id }) { group ->
                                Column(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                                ) {
                                    AgyDiffTurnHeader(group)
                                    FileDiffCard(
                                        block = group.toFileDiffBlock(conversationId),
                                        initiallyExpanded = true,
                                    )
                                }
                            }
                        }
                        if (snapshot.omitted > 0) item(key = "omitted") {
                            DsHintBanner(
                                text = stringResource(R.string.agclio_agy_review_omitted, snapshot.omitted),
                                tone = DsStatusTone.WARNING,
                            )
                        }
                        if (snapshot.unavailable.isNotEmpty()) item(key = "unavailable") {
                            DsHintBanner(
                                text = stringResource(R.string.agclio_agy_review_unavailable, snapshot.unavailable.joinToString("\n")),
                                tone = DsStatusTone.WARNING,
                            )
                        }
                    }
                    item(key = "review-footer") {
                        DsSectionFooter(text = stringResource(R.string.agclio_agy_review_footer))
                    }
                }
            }
        }
    }
}

@Composable
private fun AgyDiffTurnHeader(group: AgyDiffTurnGroup) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AgclioDesign.spacing.xxs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
    ) {
        Text(
            text = group.turnNumber?.let { stringResource(R.string.agclio_agy_review_turn, it) }
                ?: stringResource(R.string.agclio_agy_review_other),
            style = AgclioDesign.typography.rowSubtitle,
            fontWeight = FontWeight.SemiBold,
            color = scheme.onSurface,
            maxLines = 1
        )
        group.promptPreview?.takeIf { it.isNotBlank() }?.let { preview ->
            Text(
                text = preview,
                style = AgclioDesign.typography.rowSubtitle,
                color = scheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
        } ?: Spacer(Modifier.weight(1f))
        Text(
            text = stringResource(R.string.agclio_agy_review_files, group.entries.size),
            style = AgclioDesign.typography.rowSubtitle,
            color = scheme.onSurfaceVariant,
            maxLines = 1
        )
    }
}

internal fun parseAgyDiffSearchFilter(rawQuery: String): AgyDiffSearchFilter {
    val tokens = tokenizeDiffQuery(rawQuery)
    if (tokens.isEmpty()) return AgyDiffSearchFilter()
    val include = mutableListOf<String>()
    val exclude = mutableListOf<String>()
    val content = mutableListOf<String>()
    for (token in tokens) {
        when {
            token.startsWith("-f:", ignoreCase = true) -> {
                val pattern = token.substring(3).trim()
                if (pattern.isNotEmpty()) exclude.add(pattern)
            }
            token.startsWith("f:", ignoreCase = true) -> {
                val pattern = token.substring(2).trim()
                if (pattern.isNotEmpty()) include.add(pattern)
            }
            else -> content.add(token)
        }
    }
    return AgyDiffSearchFilter(
        includePathPatterns = include,
        excludePathPatterns = exclude,
        contentTerms = content
    )
}

private fun tokenizeDiffQuery(query: String): List<String> {
    if (query.isBlank()) return emptyList()
    val tokens = mutableListOf<String>()
    val current = StringBuilder()
    var quote: Char? = null
    for (ch in query) {
        when {
            quote != null -> {
                if (ch == quote) quote = null else current.append(ch)
            }
            ch == '"' || ch == '\'' -> quote = ch
            ch.isWhitespace() -> {
                if (current.isNotEmpty()) {
                    tokens.add(current.toString())
                    current.clear()
                }
            }
            else -> current.append(ch)
        }
    }
    if (current.isNotEmpty()) tokens.add(current.toString())
    return tokens
}

internal fun matchesDiffPathPattern(normalizedPath: String, rawPattern: String): Boolean {
    val pattern = normalizeDiffPath(rawPattern)
    if (pattern.isEmpty()) return true
    if (!pattern.contains('*') && !pattern.contains('?')) {
        return normalizedPath.contains(pattern, ignoreCase = true)
    }
    val regex = buildString {
        for (ch in pattern) {
            when (ch) {
                '*' -> append(".*")
                '?' -> append('.')
                else -> append(Regex.escape(ch.toString()))
            }
        }
    }
    return runCatching { Regex(regex, RegexOption.IGNORE_CASE).containsMatchIn(normalizedPath) }
        .getOrElse { normalizedPath.contains(pattern, ignoreCase = true) }
}

private fun normalizeDiffPath(raw: String): String =
    raw.trim()
        .removePrefix("file://")
        .replace('\\', '/')

internal fun buildAgyDiffTurnGroups(
    entries: List<FileDiffEntry>,
    steps: List<Step>,
): List<AgyDiffTurnGroup> {
    if (entries.isEmpty() || steps.isEmpty()) return emptyList()

    data class TurnAccumulator(
        val turnNumber: Int,
        val promptPreview: String?,
        val touchedPaths: LinkedHashSet<String> = LinkedHashSet(),
    )

    val turns = mutableListOf<TurnAccumulator>()
    var activeTurn: TurnAccumulator? = null

    for (step in steps) {
        val isUserInput = step.type == CortexStepType.CORTEX_STEP_TYPE_USER_INPUT || step.user_input != null
        if (isUserInput) {
            val prompt = extractTurnPromptPreview(step)
            val next = TurnAccumulator(
                turnNumber = turns.size + 1,
                promptPreview = prompt
            )
            turns.add(next)
            activeTurn = next
            continue
        }
        val paths = extractStepTouchedPaths(step)
        if (paths.isNotEmpty()) {
            val bucket = activeTurn ?: TurnAccumulator(turnNumber = 1, promptPreview = null).also {
                turns.add(it)
                activeTurn = it
            }
            bucket.touchedPaths.addAll(paths)
        }
    }

    if (turns.isEmpty()) return emptyList()

    val matchedEntryPaths = HashSet<String>()
    val groups = mutableListOf<AgyDiffTurnGroup>()
    for (turn in turns) {
        if (turn.touchedPaths.isEmpty()) continue
        val turnEntries = entries.filter { entry ->
            val normEntry = normalizeDiffPath(entry.path)
            turn.touchedPaths.any { touched -> pathsReferToSameFile(normEntry, touched) }
        }
        if (turnEntries.isNotEmpty()) {
            turnEntries.forEach { matchedEntryPaths.add(it.path) }
            groups.add(
                AgyDiffTurnGroup(
                    id = "turn-${turn.turnNumber}",
                    turnNumber = turn.turnNumber,
                    title = "第 ${turn.turnNumber} 轮",
                    promptPreview = turn.promptPreview,
                    entries = turnEntries
                )
            )
        }
    }

    if (groups.isEmpty()) return emptyList()

    val unmatched = entries.filter { it.path !in matchedEntryPaths }
    if (unmatched.isNotEmpty()) {
        groups.add(
            AgyDiffTurnGroup(
                id = "turn-other",
                turnNumber = null,
                title = "其他变更",
                promptPreview = null,
                entries = unmatched
            )
        )
    }
    return groups
}

private fun extractTurnPromptPreview(step: Step): String? {
    val input = step.user_input ?: return null
    val raw = input.items.joinToString("") { it.text }.trim()
        .ifBlank { input.query.trim() }
        .ifBlank { input.user_response.trim() }
    if (raw.isBlank()) return null
    val singleLine = raw.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
    return if (singleLine.length <= 64) singleLine else singleLine.take(63) + "…"
}

private fun extractStepTouchedPaths(step: Step): List<String> {
    val rawPaths = mutableListOf<String>()
    step.code_action?.action_spec?.let { spec ->
        listOfNotNull(
            spec.command?.file_,
            spec.create_file?.path,
            spec.delete_file?.path,
            spec.sed?.path
        ).forEach { pathItem ->
            if (pathItem.absolute_uri.isNotBlank()) rawPaths.add(pathItem.absolute_uri)
            if (pathItem.absolute_path_migrate_me_to_uri.isNotBlank()) rawPaths.add(pathItem.absolute_path_migrate_me_to_uri)
        }
    }
    step.write_to_file?.target_file_uri?.takeIf { it.isNotBlank() }?.let(rawPaths::add)
    step.file_change?.absolute_path_uri?.takeIf { it.isNotBlank() }?.let(rawPaths::add)
    step.move?.let { move ->
        if (move.src_absolute_path_uri.isNotBlank()) rawPaths.add(move.src_absolute_path_uri)
        if (move.dst_absolute_path_uri.isNotBlank()) rawPaths.add(move.dst_absolute_path_uri)
    }
    return rawPaths.map(::normalizeDiffPath).filter { it.isNotBlank() }
}

private fun pathsReferToSameFile(a: String, b: String): Boolean {
    if (a.equals(b, ignoreCase = true)) return true
    val cleanA = a.trimStart('/')
    val cleanB = b.trimStart('/')
    if (cleanA.isEmpty() || cleanB.isEmpty()) return false
    return cleanA.equals(cleanB, ignoreCase = true) ||
        cleanA.endsWith("/$cleanB", ignoreCase = true) ||
        cleanB.endsWith("/$cleanA", ignoreCase = true)
}
