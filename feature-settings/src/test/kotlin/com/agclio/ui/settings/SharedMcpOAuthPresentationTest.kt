package com.agclio.ui.settings

import com.agclio.data.local.SharedMcpOAuthStatus
import org.junit.Assert.*
import org.junit.Test

class SharedMcpOAuthPresentationTest {
    @Test fun unsupportedSharedHeaderUpdateCannotStartAuthorizationOrRefresh() {
        // Existing snapshot.editable excludes unsupported multi-provider assignments.
        assertFalse(canApplySharedOAuthHeader(false, false, false))
        // Unassigned and supported AGY file updates retain the old action.
        assertTrue(canApplySharedOAuthHeader(true, false, false))
        assertFalse(canApplySharedOAuthHeader(true, true, false))
        assertFalse(canApplySharedOAuthHeader(true, false, true))
    }

    @Test fun localRecordDoesNotClaimNativeAuthorization() {
        assertEquals("App 已授权", sharedMcpOAuthStatusLabel(SharedMcpOAuthStatus.AUTHORIZED, false))
        assertEquals("App 已授权 · 原生授权未确认", sharedMcpOAuthStatusLabel(SharedMcpOAuthStatus.AUTHORIZED, true))
        assertEquals("App 未授权 · 原生授权未确认", sharedMcpOAuthStatusLabel(SharedMcpOAuthStatus.NONE, true))
    }

    @Test fun failedApplyAndExplicitDisconnectRemainDistinctFromAuthorization() {
        assertEquals("App OAuth 授权或刷新未完成", sharedOAuthFailure(false))
        assertEquals("App 授权记录已保存，原生配置同步未确认", sharedOAuthFailure(true))
        assertEquals("App 授权断开未完成", sharedOAuthFailure(false, disconnect = true))
        assertEquals("App 授权记录已移除，原生配置清理未确认", sharedOAuthFailure(true, disconnect = true))
    }
}
