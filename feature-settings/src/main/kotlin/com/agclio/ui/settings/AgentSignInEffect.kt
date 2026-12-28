package com.agclio.ui.settings

import com.agclio.data.agent.dsh.DshAccountManager
import com.agclio.ui.components.openAgentSignInBrowser
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun AutoOpenAgentSignIn(attempt: String?, url: String?, enabled: Boolean = true) {
    val context = LocalContext.current
    val state by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    var lastAttempt by rememberSaveable { mutableStateOf<String?>(null) }
    val resumed = state == Lifecycle.State.RESUMED
    LaunchedEffect(attempt, url, enabled, resumed) {
        if (!enabled || !resumed || attempt.isNullOrBlank() || url.isNullOrBlank() || lastAttempt == attempt) {
            return@LaunchedEffect
        }
        lastAttempt = attempt
        openAgentSignInBrowser(context, url)
    }
}

/** Opens a provider-confirmed link once, only in a resumed surface after an explicit DSH login. */
@Composable
fun OpenPendingDshSignIn(manager: DshAccountManager) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val state by lifecycle.currentStateFlow.collectAsState()
    val account by manager.state.collectAsStateWithLifecycle()
    val request = account.browserRequest
    LaunchedEffect(manager, request, state) {
        if (request == null || lifecycle.currentState != Lifecycle.State.RESUMED) return@LaunchedEffect
        manager.takeBrowserUrl(request)?.let { openAgentSignInBrowser(context, it) }
    }
}
