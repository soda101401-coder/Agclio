package ai.antigem.ui.chat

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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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

@OptIn(ExperimentalMaterial3Api::class)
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
    var error by remember(conversationId, endpoint, owner.hostGeneration, owner.generation, owner.accountRevision, retryNonce) {
        mutableStateOf<String?>(null)
    }
    var searchQuery by remember(conversationId) { mutableStateOf("") }
    var viewMode by remember(conversationId) { mutableStateOf(AgyDiffViewMode.ALL) }

    LaunchedEffect(conversationId, endpoint, owner.hostGeneration, owner.generation, owner.accountRevision, retryNonce) {
        result = null
        trajectorySteps = emptyList()
        error = null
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
            error = "未能读取原生会话变更。此版本可能不支持该接口。"
        }
    }

    val loading = result == null && error == null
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
            filter.isActive -> "${filteredEntries.size} / $total 个文件"
            activeViewMode == AgyDiffViewMode.BY_TURN && hasTurnMetadata -> "$total 个文件 · ${allTurnGroups.size} 组"
            else -> "$total 个文件"
        }
    }
    val reducedMotion = AgclioDesign.reducedMotion

    DsBottomSheet(onDismiss = onDismiss, skipPartiallyExpanded = true) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .dsSheetHeightCap(0.84f)
                .padding(horizontal = AgclioDesign.spacing.lg)
                .padding(bottom = AgclioDesign.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
        ) {
            DsSheetHeader(
                title = "会话变更审阅",
                subtitle = subtitle
            )
            if (!loading && allEntries.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                    DsSearchField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        placeholder = "搜索改动，支持 f:包含路径 -f:排除路径",
                        clearDescription = "清除筛选",
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (hasTurnMetadata) {
                        DsSlidingSelector(
                            options = listOf(
                                DsSegmentOption(AgyDiffViewMode.ALL, "全部变更"),
                                DsSegmentOption(AgyDiffViewMode.BY_TURN, "按轮次"),
                            ),
                            selected = activeViewMode,
                            onSelect = { viewMode = it },
                            equalWidth = true,
                            size = DsSlidingSelectorSize.Compact,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
            ) {
                if (loading) DsLoadingRow(label = "读取原生变更…")
                error?.let {
                    DsHintBanner(
                        text = it,
                        tone = DsStatusTone.DANGER,
                        actionLabel = "重试",
                        onAction = { retryNonce++ }
                    )
                }
                result?.let { snapshot ->
                    if (snapshot.block.entries.isEmpty()) {
                        DsEmptyState(
                            icon = DsRoundedIcons.Diff,
                            title = "未返回可预览的文件",
                            subtitle = "不代表工作区无变更。",
                            kind = DsEmptyStateKind.INLINE
                        )
                    } else if (filteredEntries.isEmpty()) {
                        DsEmptyState(
                            icon = DsRoundedIcons.SearchOff,
                            title = "没有匹配的变更",
                            subtitle = "可调整关键词或 f:/-f: 路径过滤条件。",
                            kind = DsEmptyStateKind.INLINE
                        )
                    } else {
                        AnimatedContent(
                            targetState = activeViewMode,
                            transitionSpec = {
                                fadeIn(AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion)) togetherWith
                                    fadeOut(AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion))
                            },
                            label = "agyHubDiffViewMode"
                        ) { mode ->
                            when (mode) {
                                AgyDiffViewMode.ALL -> {
                                    val displayBlock = if (!filter.isActive) snapshot.block else snapshot.block.copy(
                                        id = "hub-review:$conversationId:filtered:${searchQuery.hashCode()}",
                                        entries = filteredEntries,
                                        summary = "原生会话变更 · ${filteredEntries.size} 个文件"
                                    )
                                    FileDiffCard(displayBlock, initiallyExpanded = true)
                                }
                                AgyDiffViewMode.BY_TURN -> {
                                    Column(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
                                    ) {
                                        filteredTurnGroups.forEach { group ->
                                            Column(
                                                modifier = Modifier.fillMaxWidth(),
                                                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
                                            ) {
                                                AgyDiffTurnHeader(group)
                                                FileDiffCard(
                                                    block = group.toFileDiffBlock(conversationId),
                                                    initiallyExpanded = true
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (snapshot.omitted > 0) {
                        DsHintBanner(
                            text = "另有 ${snapshot.omitted} 项无法安全预览（内容超限、缺失或重复）。",
                            tone = DsStatusTone.WARNING
                        )
                    }
                    if (snapshot.unavailable.isNotEmpty()) {
                        DsHintBanner(
                            text = "部分文件未由 Hub 提供：\n" + snapshot.unavailable.joinToString("\n"),
                            tone = DsStatusTone.WARNING
                        )
                    }
                }
                DsSectionFooter(text = "来源：当前 Hub 原生轨迹。只读前后内容预览，不代表当前工作区全部改动，也不执行文件恢复。")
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
            text = group.title,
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
            text = "${group.entries.size} 个文件",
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
