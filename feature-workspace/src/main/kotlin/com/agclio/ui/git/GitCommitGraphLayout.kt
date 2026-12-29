package com.agclio.ui.git

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.agclio.data.daemon.GitCommitLog
import com.agclio.theme.AppColors
import com.agclio.ui.designsystem.dsSheetContainerColor

internal data class GitLaneEdge(
    val fromLane: Int,
    val toLane: Int,
    val colorIndex: Int,
)

internal data class GitCommitGraphRow(
    val commit: GitCommitLog,
    val lane: Int,
    val incomingLanes: List<Int>,
    val mergeInFromLanes: List<Int>,
    val outgoingEdges: List<GitLaneEdge>,
    val laneCount: Int,
)

internal enum class GitRefBadgeKind { HEAD, LOCAL, REMOTE, TAG }

internal data class GitRefBadge(
    val label: String,
    val kind: GitRefBadgeKind,
)

internal fun parseGitRefBadges(refs: List<String>): List<GitRefBadge> {
    if (refs.isEmpty()) return emptyList()
    val badges = mutableListOf<GitRefBadge>()
    for (raw in refs) {
        val token = raw.trim()
        if (token.isEmpty()) continue
        when {
            token.startsWith("HEAD -> ") -> {
                badges.add(GitRefBadge(token.removePrefix("HEAD -> ").trim().removePrefix("refs/heads/"), GitRefBadgeKind.HEAD))
            }
            token == "HEAD" -> {
                badges.add(GitRefBadge("HEAD", GitRefBadgeKind.HEAD))
            }
            token.startsWith("tag: ") -> {
                badges.add(GitRefBadge(token.removePrefix("tag: ").trim().removePrefix("refs/tags/"), GitRefBadgeKind.TAG))
            }
            token.startsWith("refs/heads/") -> {
                badges.add(GitRefBadge(token.removePrefix("refs/heads/"), GitRefBadgeKind.LOCAL))
            }
            token.startsWith("refs/remotes/") -> {
                val label = token.removePrefix("refs/remotes/")
                if (label.substringAfter('/') != "HEAD") {
                    badges.add(GitRefBadge(label, GitRefBadgeKind.REMOTE))
                }
            }
            token.startsWith("refs/") -> {
                badges.add(GitRefBadge(token.removePrefix("refs/"), GitRefBadgeKind.LOCAL))
            }
            // Older bridges returned ambiguous short decorations. Retain their display convention.
            token.endsWith("/HEAD") -> Unit
            token.contains('/') -> {
                badges.add(GitRefBadge(token, GitRefBadgeKind.REMOTE))
            }
            else -> {
                badges.add(GitRefBadge(token, GitRefBadgeKind.LOCAL))
            }
        }
    }
    return badges
}

/**
 * Pure topological lane assignment for a commit list ordered newest-first (`git log --topo-order`).
 */
internal fun computeGitCommitGraphRows(commits: List<GitCommitLog>): List<GitCommitGraphRow> {
    val activeLanes = mutableListOf<String?>()
    return commits.map { commit ->
        val incoming = activeLanes.mapIndexedNotNull { index, expected -> if (expected != null) index else null }
        var lane = activeLanes.indexOf(commit.hash)
        if (lane == -1) {
            lane = activeLanes.indexOf(null)
            if (lane == -1) {
                lane = activeLanes.size
                activeLanes.add(commit.hash)
            } else {
                activeLanes[lane] = commit.hash
            }
        }

        val mergeInFrom = mutableListOf<Int>()
        for (i in activeLanes.indices) {
            if (i != lane && activeLanes[i] == commit.hash) {
                mergeInFrom.add(i)
                activeLanes[i] = null
            }
        }

        val outEdges = mutableListOf<GitLaneEdge>()
        if (commit.parents.isEmpty()) {
            activeLanes[lane] = null
        } else {
            val firstParent = commit.parents.first()
            val existingFirst = activeLanes.indexOf(firstParent)
            if (existingFirst != -1 && existingFirst != lane) {
                outEdges.add(GitLaneEdge(fromLane = lane, toLane = existingFirst, colorIndex = lane))
                activeLanes[lane] = null
            } else {
                activeLanes[lane] = firstParent
                outEdges.add(GitLaneEdge(fromLane = lane, toLane = lane, colorIndex = lane))
            }
            for (parentIdx in 1 until commit.parents.size) {
                val parentHash = commit.parents[parentIdx]
                var targetLane = activeLanes.indexOf(parentHash)
                if (targetLane == -1) {
                    targetLane = activeLanes.indexOf(null)
                    if (targetLane == -1) {
                        targetLane = activeLanes.size
                        activeLanes.add(parentHash)
                    } else {
                        activeLanes[targetLane] = parentHash
                    }
                }
                outEdges.add(GitLaneEdge(fromLane = lane, toLane = targetLane, colorIndex = targetLane))
            }
        }

        while (activeLanes.isNotEmpty() && activeLanes.last() == null) {
            activeLanes.removeAt(activeLanes.lastIndex)
        }
        val outgoingMax = activeLanes.indices.lastOrNull { activeLanes[it] != null } ?: 0
        val maxLane = listOfNotNull(
            lane,
            incoming.maxOrNull(),
            mergeInFrom.maxOrNull(),
            outEdges.maxOfOrNull { maxOf(it.fromLane, it.toLane) },
            outgoingMax,
        ).maxOrNull() ?: 0

        GitCommitGraphRow(
            commit = commit,
            lane = lane,
            incomingLanes = incoming,
            mergeInFromLanes = mergeInFrom,
            outgoingEdges = outEdges,
            laneCount = (maxLane + 1).coerceAtLeast(1),
        )
    }
}

@Composable
internal fun GitCommitLaneCanvas(
    row: GitCommitGraphRow,
    isHead: Boolean,
    rowHeight: Dp = 56.dp,
    modifier: Modifier = Modifier,
) {
    val palette: List<Color> = listOf(
        MaterialTheme.colorScheme.primary,
        AppColors.current.success,
        AppColors.current.warning,
        AppColors.current.info,
        AppColors.current.danger,
        MaterialTheme.colorScheme.tertiary,
    )
    val surfaceHalo = dsSheetContainerColor()
    val laneSpacingDp = 14.dp
    val padHorizontalDp = 12.dp
    val canvasWidth = (padHorizontalDp * 2 + laneSpacingDp * (row.laneCount - 1).coerceAtLeast(1)).coerceAtLeast(28.dp)

    Canvas(
        modifier = modifier
            .width(canvasWidth)
            .height(rowHeight),
    ) {
        val spacing = laneSpacingDp.toPx()
        val padX = padHorizontalDp.toPx()
        val cy = size.height / 2f
        val cx = padX + row.lane * spacing
        val strokeWidth = 1.8.dp.toPx()
        val nodeColor = palette[row.lane % palette.size]

        // Pass-through vertical lanes
        for (l in row.incomingLanes) {
            if (l != row.lane && l !in row.mergeInFromLanes) {
                val x = padX + l * spacing
                val c = palette[l % palette.size].copy(alpha = 0.65f)
                drawLine(c, Offset(x, 0f), Offset(x, size.height), strokeWidth = strokeWidth, cap = StrokeCap.Round)
            }
        }

        // Incoming vertical segment into current node
        if (row.lane in row.incomingLanes) {
            drawLine(nodeColor, Offset(cx, 0f), Offset(cx, cy), strokeWidth = strokeWidth, cap = StrokeCap.Round)
        }

        // Converging duplicate lanes into current node
        for (fromLane in row.mergeInFromLanes) {
            val fx = padX + fromLane * spacing
            val fc = palette[fromLane % palette.size]
            val path = Path().apply {
                moveTo(fx, 0f)
                cubicTo(fx, cy * 0.65f, cx, cy * 0.45f, cx, cy)
            }
            drawPath(path, fc, style = Stroke(width = strokeWidth, cap = StrokeCap.Round))
        }

        // Outgoing edges to parent commits
        for (edge in row.outgoingEdges) {
            val tx = padX + edge.toLane * spacing
            val ec = palette[edge.colorIndex % palette.size]
            if (edge.fromLane == edge.toLane) {
                drawLine(ec, Offset(cx, cy), Offset(tx, size.height), strokeWidth = strokeWidth, cap = StrokeCap.Round)
            } else {
                val path = Path().apply {
                    moveTo(cx, cy)
                    cubicTo(cx, cy + (size.height - cy) * 0.55f, tx, cy + (size.height - cy) * 0.35f, tx, size.height)
                }
                drawPath(path, ec, style = Stroke(width = strokeWidth, cap = StrokeCap.Round))
            }
        }

        // Commit dot (with soft halo for HEAD)
        if (isHead) {
            drawCircle(nodeColor.copy(alpha = 0.22f), radius = 6.dp.toPx(), center = Offset(cx, cy))
            drawCircle(surfaceHalo, radius = 4.6.dp.toPx(), center = Offset(cx, cy))
            drawCircle(nodeColor, radius = 3.5.dp.toPx(), center = Offset(cx, cy))
        } else {
            drawCircle(surfaceHalo, radius = 4.2.dp.toPx(), center = Offset(cx, cy))
            drawCircle(nodeColor, radius = 3.2.dp.toPx(), center = Offset(cx, cy))
        }
    }
}
