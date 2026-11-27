package ai.antigem.ui.components

import ai.antigem.core.resources.R
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri

fun openAgentSignInBrowser(context: Context, url: String): Boolean {
    val uri = Uri.parse(url.trim())
    if ((uri.scheme != "https" && uri.scheme != "http") || uri.host.isNullOrBlank()) {
        AppToastHelper.showToast(context.getString(R.string.agent_sign_in_link_unavailable), ChatToastType.ERROR)
        return false
    }

    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, uri).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        })
        return true
    } catch (_: ActivityNotFoundException) {
        AppToastHelper.showToast(context.getString(R.string.agent_sign_in_browser_unavailable), ChatToastType.ERROR)
    } catch (_: SecurityException) {
        AppToastHelper.showToast(context.getString(R.string.agent_sign_in_browser_unavailable), ChatToastType.ERROR)
    }
    return false
}
