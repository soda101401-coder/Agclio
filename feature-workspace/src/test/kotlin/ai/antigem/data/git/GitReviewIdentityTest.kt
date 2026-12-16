package ai.antigem.data.git

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GitReviewIdentityTest {
    private val base = "a".repeat(40)

    @Test fun onlyFullObjectIdsAreAcceptedAndRoundTripThroughReviewPath() {
        val path = GitReviewIdentity.sibling("/opt/agclio/projects/Repo X", base, "0123456789ab")
        assertEquals(base, GitReviewIdentity.base(path))
        assertTrue(path.startsWith("/opt/agclio/projects/"))
        assertFalse(GitReviewIdentity.validOid("deadbee"))
        assertNull(GitReviewIdentity.base("/opt/agclio/projects/Repo X-agclio-review-deadbee-0123456789ab"))
        assertTrue(GitReviewIdentity.validOid("b".repeat(64)))
    }

    @Test fun detachedRegistrationMustMatchExactlyAndCannotBelongToTheBranchEntry() {
        val root = "/opt/agclio/projects/Repo X"
        val review = GitReviewIdentity.sibling(root, base, "0123456789ab")
        val branch = "worktree $root\u0000HEAD $base\u0000branch refs/heads/main\u0000\u0000"
        val registered = branch + "worktree $review\u0000HEAD $base\u0000detached\u0000\u0000"
        assertTrue(GitReviewIdentity.registeredDetached(registered, review))
        assertFalse(GitReviewIdentity.registeredDetached(registered, root))
        assertFalse(GitReviewIdentity.registeredDetached(registered, "$review-other"))
    }
}
