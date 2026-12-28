package ai.antigem.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context

/** Copies plain text to the system clipboard null-safely and optionally displays a toast. */
fun copyPlainTextToClipboard(
    context: Context,
    label: String,
    text: String,
    toastMessage: String? = null,
    toastType: ChatToastType = ChatToastType.SUCCESS,
): Boolean {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
    val copied = runCatching {
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
        true
    }.getOrDefault(false)
    if (copied && !toastMessage.isNullOrBlank()) {
        AppToastHelper.showToast(toastMessage, toastType)
    }
    return copied
}
