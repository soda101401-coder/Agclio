package com.agclio

import androidx.lifecycle.lifecycleScope
import com.agclio.core.resources.R
import kotlinx.coroutines.launch

/** "Open in code editor" from the share dialog. */
internal fun MainActivity.openIncomingInEditor(
    item: com.agclio.data.files.IncomingItem,
    chatViewModel: com.agclio.ui.chat.ChatViewModel
) {
    val uri = item.uri
    val incomingText = item.text
    when {
        incomingText != null -> {
            com.agclio.data.daemon.IdeDaemonManager.openOrSelectTab(
                path = "shared-text:${System.currentTimeMillis()}/${item.name}",
                name = item.name,
                content = incomingText,
                isExternal = true
            )
            chatViewModel.requestViewMode("IDE")
        }
        // the IDE's image viewer reads a file path: keep a private copy for it
        item.kind == com.agclio.data.files.FileKind.IMAGE && uri != null -> lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            var preview: java.io.File? = null
            var opened = false
            try {
                val file = copySharedImageForPreview(cacheDir, item.name) { contentResolver.openInputStream(uri) }
                preview = file
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    com.agclio.data.daemon.IdeDaemonManager.openOrSelectTab(
                        path = file.absolutePath,
                        name = item.name,
                        content = "",
                        isReadOnly = true,
                        isExternal = true
                    )
                    opened = true
                    chatViewModel.requestViewMode("IDE")
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    com.agclio.ui.components.AppToastHelper.showToast(
                        getString(R.string.native_could_not_open, item.name),
                        com.agclio.ui.components.ChatToastType.ERROR
                    )
                }
            } finally {
                if (!opened) preview?.delete()
            }
        }
        uri != null -> chatViewModel.openFileInIdeDirectly(this, uri)
    }
}
