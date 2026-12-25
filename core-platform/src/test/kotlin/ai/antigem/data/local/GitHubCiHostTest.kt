package ai.antigem.data.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GitHubCiHostTest {
    @Test fun githubAccountEnvironmentIsPinnedAndAmbientTokensCleared() {
        val dir = "/opt/agclio/agent-data/profiles/work/xdg/config/gh"
        val env = GitHubCiHost.readEnvironment(dir)
        assertEquals(dir, env["GH_CONFIG_DIR"])
        for (token in listOf("GH_TOKEN", "GITHUB_TOKEN", "GH_ENTERPRISE_TOKEN", "GITHUB_ENTERPRISE_TOKEN")) {
            assertEquals("", env[token])
        }
        assertEquals("1", env["GH_PROMPT_DISABLED"])
    }

    @Test fun checkListPageIsExactAndReadOnly() {
        val list = "repos/owner/repo/commits/" + "a".repeat(40) + "/check-runs?per_page=20&page=1&filter=latest"
        assertTrue(GitHubCiHost.allowedEndpoint(list, false))
        assertFalse(GitHubCiHost.allowedEndpoint(list, true))
        assertFalse(GitHubCiHost.allowedEndpoint(list + "&url=evil", false))
        assertFalse(GitHubCiHost.allowedEndpoint(list.replace("page=1", "page=4"), false))
        assertFalse(GitHubCiHost.allowedEndpoint(list.replace("per_page=20", "per_page=100"), false))
    }

    @Test fun onlyFixedGithubReadEndpointsAreAllowed() {
        assertTrue(GitHubCiHost.allowedEndpoint("repos/owner/repo-name/pulls/10", false))
        assertTrue(GitHubCiHost.allowedEndpoint("repos/owner/repo/check-runs/42", false))
        assertTrue(GitHubCiHost.allowedEndpoint("repos/owner/repo/actions/jobs/11", false))
        assertTrue(GitHubCiHost.allowedEndpoint("repos/owner/repo/actions/jobs/11/logs", true))
        assertFalse(GitHubCiHost.allowedEndpoint("repos/owner/repo/actions/jobs/11/logs", false))
        assertFalse(GitHubCiHost.allowedEndpoint("repos/owner/repo/pulls/10", true))
        for (path in listOf(
            "https://evil.invalid/repos/owner/repo/pulls/1",
            "repos/../repo/pulls/1", "repos/owner/../pulls/1",
            "repos/owner/repo/pulls/1?access_token=x",
            "repos/owner/repo/actions/jobs/11/logs?url=evil",
            "repos/owner/repo/actions/jobs/9223372036854775808",
            "repos/owner/repo/check-runs/0",
            "repos/owner/repo/issues/1",
            "repos/owner/repo%2Fother/pulls/1"
        )) {
            assertFalse(path, GitHubCiHost.allowedEndpoint(path, false))
            assertFalse(path, GitHubCiHost.allowedEndpoint(path, true))
        }
    }
}
