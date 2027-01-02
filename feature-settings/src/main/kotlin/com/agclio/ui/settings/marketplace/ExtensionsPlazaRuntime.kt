package com.agclio.ui.settings.marketplace

import com.agclio.core.resources.R
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.skills.AgentSkillsClient
import android.content.Context

import com.agclio.data.preferences.AuthPreferences

internal fun checkPlazaOrigin(context: Context, target: AgentSkillsClient.Target) {
    val same = if (target.remoteUrl != null) {
        AuthPreferences.isRemoteEndpoint() && AuthPreferences.currentBridgeHttpUrl.trimEnd('/') == target.remoteUrl
    } else {
        !AuthPreferences.isRemoteEndpoint() && RuntimeEnvironments.current(context).id == target.runtimeId
    }
    check(same) { context.getString(R.string.agclio_codex_plugins_runtime_changed) }
}
