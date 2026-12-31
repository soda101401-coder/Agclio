package com.agclio.data.agent.team

import com.agclio.domain.model.AgentKind
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DotNativeWorkPolicyTest {
    @Test fun onlyAnExplicitIsolatedDotWorkSessionUsesAutonomousPermissions() {
        for (kind in AgentKind.entries) {
            val request = TeamChildSpawnRequest(
                parentSessionId = "room", rootSessionId = "room", depth = 0,
                profile = TeamMemberProfile("profile", "worker", kind, ""), title = "Video", prompt = "Edit",
                workSurface = TeamWorkSurface.VIDEO,
            )
            assertFalse(request.autonomousDotWork)
            assertTrue(request.copy(inheritedDotWork = true).autonomousDotWork)
            assertFalse(request.copy(inheritedDotWork = true, readOnly = true).autonomousDotWork)
            assertFalse(request.copy(inheritedDotWork = true, dotImMode = true).autonomousDotWork)
            val dot = request.copy(isolatedDotBranch = true)
            assertTrue(dot.autonomousDotWork)
            assertFalse(dot.copy(dotImMode = true).autonomousDotWork)
            assertFalse(dot.copy(readOnly = true).autonomousDotWork)
            assertFalse(dot.copy(readOnly = true, dotImMode = true).autonomousDotWork)
        }
    }
}
