package com.agclio.ui.webpreview

import android.content.Context
import android.view.ViewGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.createComposeRule
import com.agclio.data.local.RuntimeBridgeHooks.BrowserSessionOwner
import com.agclio.ui.components.AgentBrowserHostBridge
import com.agclio.ui.components.NativeBrowserSessions
import com.agclio.ui.components.OwnedAgentBrowserInlinePreviewHost
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class NativeBrowserOwnershipTest {
    @get:Rule val compose = createComposeRule()

    @Test fun nativeBrowserTabsRemainOwnedAcrossRendererSurfaceRemount() {
        var hiddenOwnerChecks = 0
        lateinit var activityContext: Context
        lateinit var root: ViewGroup
        compose.setContent {
            activityContext = LocalContext.current
            root = LocalView.current.rootView.requireViewById(android.R.id.content)
            Box(Modifier.fillMaxSize()) {
                AgentBrowserHostBridge()
                OwnedAgentBrowserInlinePreviewHost(
                    visible = false,
                    ownerMatches = { hiddenOwnerChecks++; false },
                )
            }
        }
        val a = BrowserSessionOwner("android-test", "codex", "runtime", "native-a", "generation")
        val b = a.copy(conversationId = "native-b")
        fun tabCall(owner: BrowserSessionOwner, action: String, tab: String? = null): JSONObject = runBlocking {
            val result = NativeBrowserSessions.execute(owner, "native-test-turn", "web_preview_tabs",
                JSONObject().put("action", action).also { if (tab != null) it.put("tab_id", tab) })
            assertFalse(result.toString(), result.optBoolean("isError"))
            JSONObject(result.getJSONArray("content").getJSONObject(0).getString("text"))
        }
        val aTab = tabCall(a, "new").getString("tabId")
        val bTab = tabCall(b, "new").getString("tabId")
        try {
            val originalA = NativeBrowserSessions.entries.value.single { it.owner == a }
            val originalB = NativeBrowserSessions.entries.value.single { it.owner == b }
            assertNotSame(originalA.host, originalB.host)
            // A detached and reattached Activity rendering surface must not create a new tab or host.
            compose.runOnIdle {
                assertEquals(0, hiddenOwnerChecks)
                NativeBrowserSessions.detachActivity(root)
                NativeBrowserSessions.attachActivity(activityContext, root)
            }
            assertSame(originalA, NativeBrowserSessions.entries.value.single { it.owner == a })
            assertSame(originalB, NativeBrowserSessions.entries.value.single { it.owner == b })
            assertEquals(aTab, tabCall(a, "list").getString("activeTabId"))
            assertEquals(bTab, tabCall(b, "list").getString("activeTabId"))
            tabCall(b, "close", bTab)
            assertEquals(aTab, tabCall(a, "list").getString("activeTabId"))
        } finally {
            tabCall(a, "close", aTab)
            val remainingB = tabCall(b, "list").getJSONArray("tabs")
            if (remainingB.length() > 0) tabCall(b, "close", bTab)
            compose.runOnIdle {
                NativeBrowserSessions.entries.value.filter { it.owner == a || it.owner == b }.forEach { entry ->
                    entry.session.dismissLivePreview(entry.host)
                }
            }
        }
    }
}
