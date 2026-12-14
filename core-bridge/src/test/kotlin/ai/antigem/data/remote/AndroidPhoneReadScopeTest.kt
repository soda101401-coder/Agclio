package ai.antigem.data.remote

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidPhoneReadScopeTest {
    @Test fun anApprovalOnlyAppliesToItsCurrentThread() {
        var active = true
        val scope = AndroidPhoneReadScope.reserve(1L, { 1L }) { active }
        try {
            assertFalse(AndroidPhoneReadScope.allows(scope.token, "thread-a"))
            scope.bind("thread-a")
            assertTrue(AndroidPhoneReadScope.hasActiveScope("thread-a"))
            assertTrue(AndroidPhoneReadScope.allows(scope.token, "thread-a"))
            assertFalse(AndroidPhoneReadScope.allows(scope.token, "thread-b"))
            assertFalse(AndroidPhoneReadScope.allows(scope.token, null))
            active = false
            assertFalse(AndroidPhoneReadScope.hasActiveScope("thread-a"))
            assertFalse(AndroidPhoneReadScope.allows(scope.token, "thread-a"))
        } finally {
            scope.discard()
        }
        active = true
        assertFalse(AndroidPhoneReadScope.allows(scope.token, "thread-a"))
    }

    @Test fun modesRevokeOldScopesEvenIfAutomaticIsReenabled() {
        var generation: Long? = 1L
        val old = AndroidPhoneReadScope.reserve(1L, { generation }) { true }
        try {
            old.bind("thread-a")
            assertTrue(AndroidPhoneReadScope.allows(old.token, "thread-a"))
            generation = null
            assertFalse(AndroidPhoneReadScope.allows(old.token, "thread-a"))
            generation = 2L
            assertFalse(AndroidPhoneReadScope.allows(old.token, "thread-a"))
            assertFalse(AndroidPhoneReadScope.hasActiveScope("thread-a"))
        } finally {
            old.discard()
        }
    }
}
