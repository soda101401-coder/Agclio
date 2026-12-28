package com.agclio.data.automation

import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import com.agclio.data.adb.mayReuseOtherTask
import org.json.JSONObject

internal fun phoneActivityIntent(args: JSONObject): Intent {
    val intent = Intent(args.optString("action").ifBlank { Intent.ACTION_VIEW })
    args.optString("uri").ifBlank { null }?.let { intent.data = Uri.parse(it) }
    args.optString("package").ifBlank { null }?.let { intent.setPackage(it) }
    require(intent.action != Intent.ACTION_VIEW || intent.data != null) { "ACTION_VIEW needs a uri." }
    return intent
}

/** Resolve as the app. Pin the actual handler, not a system chooser or an arbitrary component. */
internal fun resolveDisplayPage(pm: PackageManager, args: JSONObject): Intent {
    val intent = phoneActivityIntent(args)
    val flags = PackageManager.MATCH_DEFAULT_ONLY
    val info = pm.resolveActivity(intent, flags)?.activityInfo
        ?: error("No app can open this page.")
    require(info.exported && pm.queryIntentActivities(intent, flags).any {
        it.activityInfo.packageName == info.packageName && it.activityInfo.name == info.name
    }) { "Specify the package that handles this page." }
    require(!mayReuseOtherTask(info.launchMode, info.documentLaunchMode)) {
        "This page may reuse another display's task. Open the app and navigate within it."
    }
    return intent.setComponent(ComponentName(info.packageName, info.name))
}
