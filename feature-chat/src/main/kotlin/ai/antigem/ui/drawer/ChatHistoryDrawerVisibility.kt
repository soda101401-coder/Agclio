package ai.antigem.ui.drawer

import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import kotlin.math.abs

/** Reset presentation state at actual closure, not while the predictive / drag offset is visible. */
@Composable
internal fun rememberHistoryDrawerVisible(
    drawerState: DrawerState,
    openRequested: Boolean,
    sheetWidthPx: Int,
): State<Boolean> {
    val currentRequest by rememberUpdatedState(openRequested)
    val currentWidth by rememberUpdatedState(sheetWidthPx)
    return remember(drawerState) {
        derivedStateOf {
            val offset = drawerState.currentOffset
            currentRequest || drawerState.isOpen || drawerState.targetValue == DrawerValue.Open ||
                (currentWidth > 0 && offset.isFinite() && abs(offset) < currentWidth - 0.5f)
        }
    }
}

/** Claude-specific chat actions for the sidebar (Claude chats are loaded and renamed through the bridge). */
class ClaudeDrawerActions(
    val loadMessages: suspend (String) -> List<ai.antigem.domain.model.ChatMessage>,
    val rename: (String, String) -> Unit,
    /** Stops the chat's process (when idle) so its next message starts one with the current provider settings; the callback gets a message. */
    val restart: (String, (String) -> Unit) -> Unit,
    /** Archives (true) or unarchives (false) a chat of any agent. */
    val archive: (String, Boolean) -> Unit = { _, _ -> },
    val exportOpenCode: (suspend (String, Boolean) -> Result<String>)? = null,
    val moveOpenCode: ((String) -> Unit)? = null,
    val markUnread: ((String) -> Unit)? = null
)
