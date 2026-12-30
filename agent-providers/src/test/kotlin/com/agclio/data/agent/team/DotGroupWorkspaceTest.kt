package com.agclio.data.agent.team

import org.junit.Assert.assertEquals
import org.junit.Test

class DotGroupWorkspaceTest {
    private val projects = "/opt/agclio/projects"
    private val isolated = "/opt/agclio/agent-data/profiles/default/team-dot/workspace"

    @Test fun allNewWorkIncludingVideoUsesSharedRootWithoutHiddenDirectory() {
        assertEquals(projects, resolveDotMemberCwd(null, false, projects) {
            error("hidden workspace must not block work")
        })
        assertEquals("/actual/runtime/projects",
            resolveDotMemberCwd(null, false, "/actual/runtime/projects") { error("must not create") })
    }

    @Test fun pureChatKeepsExistingIsolation() {
        assertEquals(isolated, resolveDotMemberCwd(null, true, projects) { isolated })
    }

    @Test fun liveConversationKeepsExactNativeCwdWithoutCreatingAnotherWorkspace() {
        assertEquals("/historical/project", resolveDotMemberCwd("/historical/project", false, projects) {
            error("must not change cached native cwd")
        })
        assertEquals(isolated, resolveDotMemberCwd(isolated, true, projects) { error("must not recreate") })
    }
}
