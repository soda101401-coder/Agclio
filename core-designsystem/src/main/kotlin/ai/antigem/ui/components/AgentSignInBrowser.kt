package ai.antigem.ui.components

import ai.antigem.core.resources.R
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri

enum class ExternalWebLinkResult { OPENED, INVALID_URL, BROWSER_UNAVAILABLE }

fun openExternalWebLink(context: Context, url: String): ExternalWebLinkResult {
    val uri = Uri.parse(url.trim())
    if ((uri.scheme != "https" && uri.scheme != "http") || uri.host.isNullOrBlank()) {
        return ExternalWebLinkResult.INVALID_URL
    }
    return try {
        context.startActivity(Intent(Intent.ACTION_VIEW, uri).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        })
        ExternalWebLinkResult.OPENED
    } catch (_: ActivityNotFoundException) {
        ExternalWebLinkResult.BROWSER_UNAVAILABLE
    } catch (_: SecurityException) {
        ExternalWebLinkResult.BROWSER_UNAVAILABLE
    }
}

fun openAgentSignInBrowser(context: Context, url: String): Boolean {
    val message = when (openExternalWebLink(context, url)) {
        ExternalWebLinkResult.OPENED -> return true
        ExternalWebLinkResult.INVALID_URL -> R.string.agent_sign_in_link_unavailable
        ExternalWebLinkResult.BROWSER_UNAVAILABLE -> R.string.agent_sign_in_browser_unavailable
    }
    AppToastHelper.showToast(context.getString(message), ChatToastType.ERROR)
    return false
}
