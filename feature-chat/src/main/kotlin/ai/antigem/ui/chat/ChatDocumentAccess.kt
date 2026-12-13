package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.data.files.FileOpener
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.designsystem.DsConfirmDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Never turn an opaque provider URI into a filesystem path or grant access to this app's own provider. */
@Composable
internal fun rememberChatDocumentAccess(isCurrent: () -> Boolean): (Uri?, String) -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var missing by remember { mutableStateOf<String?>(null) }
    fun open(uri: Uri, picked: Boolean) {
        scope.launch {
            if (!isCurrent()) return@launch
            val name = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "文件"
            try {
                val mime = withContext(Dispatchers.IO) {
                    val authority = uri.authority ?: throw SecurityException()
                    val own = context.packageManager.resolveContentProvider(authority.substringAfter('@'), 0)
                        ?.applicationInfo?.uid == Process.myUid()
                    val granted = context.checkUriPermission(uri, Process.myPid(), Process.myUid(),
                        Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED
                    if (uri.scheme != "content" || !canOpenChatDocument(authority, context.packageName, own, granted))
                        throw SecurityException()
                    context.contentResolver.getType(uri) ?: "*/*"
                }
                if (!isCurrent()) return@launch
                FileOpener.view(context, uri, name, forceChooser = true, contentMime = mime)?.let {
                    AppToastHelper.showToast(it, ChatToastType.ERROR)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (!picked) missing = name
                else AppToastHelper.showToast(context.getString(R.string.workspace_file_cannot_read, name), ChatToastType.ERROR)
            }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && isCurrent()) open(uri, picked = true)
    }
    missing?.let { name ->
        DsConfirmDialog(
            title = name,
            message = stringResource(R.string.chat_file_choose_again),
            confirmLabel = stringResource(R.string.chat_file_select_document),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onDismiss = { missing = null },
            onConfirm = {
                missing = null
                try {
                    picker.launch(arrayOf("*/*"))
                } catch (_: android.content.ActivityNotFoundException) {
                    AppToastHelper.showToast(context.getString(R.string.native_file_no_matching_app, name), ChatToastType.ERROR)
                }
            }
        )
    }
    return { uri, name -> if (uri == null) missing = name else open(uri, picked = false) }
}
