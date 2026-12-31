package com.agclio.ui.chat

import com.agclio.core.resources.R
import com.agclio.data.agent.AgentControl
import com.agclio.data.agent.AgentControlCategory
import com.agclio.data.agent.AgentControlTransition
import com.agclio.data.agent.AgentControlWriteState
import com.agclio.ui.components.AgentControlText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** Shortcut panel and the full session settings page display the same observed and pending values. */
@Composable
internal fun liveComposerControlGroups(
    viewModel: ChatViewModel,
    surface: ComposerControlSurface,
    options: List<AgentControl>,
    acpSessionKey: String? = null,
    localize: ((AgentControl) -> AgentControl)? = null,
): List<ComposerOptionGroup> {
    val context = LocalContext.current
    val pending by viewModel.composerControlMutations.collectAsStateWithLifecycle()
    DisposableEffect(surface) {
        viewModel.attachControlSurface(surface)
        onDispose { viewModel.detachControlSurface(surface) }
    }
    LaunchedEffect(surface, options, pending) { viewModel.observeComposerControls(surface, options) }
    val lastOptions = remember(surface) { linkedMapOf<String, AgentControl>() }
    SideEffect { options.forEach { lastOptions[it.id] = it } }
    val liveOptions = options.associateBy { it.id }
    val waiting = lastOptions.values.filter { old ->
        old.id !in liveOptions && options.none {
            old.semantic != AgentControlCategory.OTHER && it.semantic == old.semantic && it.scope == old.scope
        } && pending[ComposerControlKey(surface, old.id)]?.inFlight != null
    }
    val display = if (waiting.isEmpty()) options else {
        val retained = waiting.associateBy { it.id }
        lastOptions.keys.mapNotNull { liveOptions[it] ?: retained[it] } + options.filter { it.id !in lastOptions }
    }
    val offered = display.associate { it.id to viewModel.captureControlBinding(surface, it) }
    return projectComposerControlGroups(display, localize ?: { AgentControlText.localize(context, it) }, acpSessionKey,
        pendingOf = { option -> pending[ComposerControlKey(surface, option.id)]?.takeIf {
            it.request.binding == offered[option.id]
        } }) { option, choice ->
        offered[option.id]?.let { viewModel.selectComposerControl(surface, option, choice, it) }
    }
}

@Composable
internal fun composerControlStatus(transition: AgentControlTransition?, options: List<ComposerControlOption>): String? {
    val target = transition?.targetId?.let { id -> options.firstOrNull { it.id == id }?.label }
    return when (val state = transition?.state) {
        AgentControlWriteState.AwaitingNative -> stringResource(R.string.composer_confirming)
        AgentControlWriteState.Unconfirmed -> stringResource(R.string.composer_control_unconfirmed)
        AgentControlWriteState.PreparedForNextTurn -> target?.let {
            stringResource(R.string.composer_control_next_value, it)
        } ?: stringResource(R.string.composer_applies_on_send)
        is AgentControlWriteState.Rejected -> when (state.reason) {
            "Codex binding changed before stop",
            "Codex binding changed; reconnect before retrying",
            "Reopen the Codex session before dispatching",
            "Codex session controls changed before preparation" -> stringResource(R.string.composer_codex_service)
            else -> state.reason ?: stringResource(R.string.composer_control_rejected)
        }
        AgentControlWriteState.Accepted, null -> null
    }
}
