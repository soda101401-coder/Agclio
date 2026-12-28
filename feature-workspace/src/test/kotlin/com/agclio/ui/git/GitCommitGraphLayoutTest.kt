package com.agclio.ui.git

import com.agclio.data.daemon.GitCommitLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GitCommitGraphLayoutTest {

    private fun commit(hash: String, parents: List<String> = emptyList(), refs: List<String> = emptyList()) =
        GitCommitLog(
            hash = hash,
            shortHash = hash.take(7),
            author = "dev",
            date = "2026-12-28T10:00:00Z",
            message = "msg-$hash",
            parents = parents,
            refs = refs,
        )

    @Test
    fun linearHistoryStaysOnLaneZeroWithNoIncomingOnTip() {
        val rows = computeGitCommitGraphRows(
            listOf(
                commit("c3", listOf("c2")),
                commit("c2", listOf("c1")),
                commit("c1", emptyList()),
            ),
        )
        assertEquals(3, rows.size)
        assertEquals(0, rows[0].lane)
        assertTrue(rows[0].incomingLanes.isEmpty())
        assertEquals(listOf(0), rows[1].incomingLanes)
        assertTrue(rows[2].outgoingEdges.isEmpty())
    }

    @Test
    fun mergeCommitAllocatesSecondLaneAndConvergesCleanly() {
        val rows = computeGitCommitGraphRows(
            listOf(
                commit("merge", listOf("main1", "feat1")),
                commit("feat1", listOf("base")),
                commit("main1", listOf("base")),
                commit("base", emptyList()),
            ),
        )
        assertEquals(0, rows[0].lane)
        assertEquals(2, rows[0].outgoingEdges.size)
        assertEquals(1, rows[0].outgoingEdges[1].toLane)

        // feat1 sits on lane 1 and hands off to base on lane 1
        assertEquals(1, rows[1].lane)
        // main1 sits on lane 0 and merges into existing base lane 1
        assertEquals(0, rows[2].lane)
        assertEquals(1, rows[2].outgoingEdges.first().toLane)
        // base sits on lane 1 with no remaining outgoing edges
        assertEquals(1, rows[3].lane)
        assertTrue(rows[3].outgoingEdges.isEmpty())
    }

    @Test
    fun parsesRefBadgesWithHeadLocalRemoteAndTag() {
        val badges = parseGitRefBadges(listOf("HEAD -> rust", "origin/rust", "tag: v2.7.0", "origin/HEAD", "feat/x"))
        assertEquals(4, badges.size)
        assertEquals(GitRefBadge("rust", GitRefBadgeKind.HEAD), badges[0])
        assertEquals(GitRefBadge("origin/rust", GitRefBadgeKind.REMOTE), badges[1])
        assertEquals(GitRefBadge("v2.7.0", GitRefBadgeKind.TAG), badges[2])
        assertEquals(GitRefBadge("feat/x", GitRefBadgeKind.LOCAL), badges[3])
    }
}
