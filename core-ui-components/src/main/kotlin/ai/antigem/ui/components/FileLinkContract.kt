package ai.antigem.ui.components

import androidx.compose.runtime.staticCompositionLocalOf
import ai.antigem.domain.model.FileDiffEntry

data class FileLinkHandler(
    val onOpenFile: (path: String) -> Unit = {},
    val onShowDetails: (path: String) -> Unit = {},
    val onOpenConversation: (conversationId: String) -> Unit = {},
    val onOpenAgentDiff: ((eventId: String, entry: FileDiffEntry) -> Unit)? = null,
    val onOpenWith: ((path: String) -> Unit)? = null,
    val onOpenCommit: ((hash: String) -> Unit)? = null,
    val onOpenFileInDirectory: ((path: String, directory: String) -> Unit)? = null,
    val previewWorkspace: String? = null,
    val resolveMediaPath: (suspend (path: String) -> String)? = null
)

object ActiveFileLinkHandlerHolder {
    @Volatile
    var current: FileLinkHandler? = null
}

val LocalFileLinkHandler = staticCompositionLocalOf {
    FileLinkHandler()
}

/** Optional explicit quote action, scoped to the current editable chat. Never sends a message. */
val LocalAgentQuoteHandler = staticCompositionLocalOf<((String) -> Unit)?> { null }
