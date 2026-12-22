package ai.antigem.ui.components

import android.net.Uri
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
    val previewWorkspaceRequired: Boolean = false,
    val resolveMediaPath: (suspend (path: String) -> String)? = null,
    val forMessage: ((messageId: String) -> FileLinkHandler)? = null,
    /** Capture the current draft destination before taking a preview screenshot. */
    val preparePreviewScreenshotAttachment: (() -> (Uri) -> Boolean)? = null
)

/** Preserve literal spaces, '+', '%' and source-looking suffixes in file names across draft and sent attachments. */
internal fun FileLinkHandler.openAttachmentPath(path: String) {
    val isUri = path.startsWith("file://", true) || path.startsWith("content://", true) ||
        path.startsWith("https://", true) || path.startsWith("http://", true)
    onOpenFile(if (isUri) path else android.net.Uri.encode(path, "/"))
}

object ActiveFileLinkHandlerHolder {
    @Volatile
    var current: FileLinkHandler? = null
}

val LocalFileLinkHandler = staticCompositionLocalOf {
    FileLinkHandler()
}

/** Optional explicit quote action, scoped to the current editable chat. Never sends a message. */
val LocalAgentQuoteHandler = staticCompositionLocalOf<((String) -> Unit)?> { null }
