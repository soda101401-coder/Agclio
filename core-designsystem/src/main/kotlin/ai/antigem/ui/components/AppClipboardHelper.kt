package ai.antigem.ui.components

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle

/** Copies plain text to the system clipboard null-safely and optionally displays a toast. */
fun copyPlainTextToClipboard(
    context: Context,
    label: String,
    text: String,
    toastMessage: String? = null,
    toastType: ChatToastType = ChatToastType.SUCCESS,
    sensitive: Boolean = false,
): Boolean {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
    val copied = runCatching {
        val clip = ClipData.newPlainText(label, text)
        if (sensitive) {
            clip.description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        clipboard.setPrimaryClip(clip)
        true
    }.getOrDefault(false)
    if (copied && !toastMessage.isNullOrBlank()) {
        AppToastHelper.showToast(toastMessage, toastType)
    }
    return copied
}
