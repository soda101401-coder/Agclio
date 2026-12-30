package com.agclio.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WorkspaceGitTargetTest {
    @Test fun localWorkbenchUsesSelectedRepoRatherThanCommonChatCwd() {
        assertEquals("/opt/agclio/projects/Development/demo",
            workspaceGitTargetPath(false, false, "/opt/agclio/projects/Development/demo", "file:///opt/agclio/projects"))
        assertNull(workspaceGitTargetPath(false, false, null, "file:///opt/agclio/projects"))
    }

    @Test fun remoteRetainsNativeWorkspaceAndCloudHasNoGitTarget() {
        assertEquals("/remote/repo", workspaceGitTargetPath(true, false, "/local/project", "file:///remote/repo"))
        assertNull(workspaceGitTargetPath(false, true, "/local/project", "/native"))
    }
}
