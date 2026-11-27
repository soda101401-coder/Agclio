package ai.antigem.ui.components

import androidx.compose.runtime.staticCompositionLocalOf
import ai.antigem.domain.model.FileDiffEntry

data class FileLinkHandler(
    val onOpenFile: (path: String) -> Unit = {},
    val onShowDetails: (path: String) -> Unit = {},
    val onOpenConversation: (conversationId: String) -> Unit = {},
    val onOpenAgentDiff: ((eventId: String, entry: FileDiffEntry) -> Unit)? = null,
    val onOpenWith: ((path: String) -> Unit)? = null
)

object ActiveFileLinkHandlerHolder {
    @Volatile
    var current: FileLinkHandler? = null
}

val LocalFileLinkHandler = staticCompositionLocalOf {
    FileLinkHandler()
}
