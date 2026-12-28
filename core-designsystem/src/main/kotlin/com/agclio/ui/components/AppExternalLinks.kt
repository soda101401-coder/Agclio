package com.agclio.ui.components

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri

/** Opens an external URL in the user's browser/handler, safely adding NEW_TASK for non-Activity contexts. */
fun openExternalUrl(context: Context, url: String): Result<Unit> {
    val trimmed = url.trim()
    if (trimmed.isEmpty()) return Result.failure(IllegalArgumentException("URL is blank"))
    return runCatching {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(trimmed)).apply {
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}
