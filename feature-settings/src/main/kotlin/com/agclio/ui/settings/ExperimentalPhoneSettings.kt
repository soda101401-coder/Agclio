package com.agclio.ui.settings

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.agclio.core.resources.R
import com.agclio.data.automation.background.ExperimentalPhoneSession
import com.agclio.data.automation.background.ExperimentalPhoneSession.State
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsSquircleShape
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsSwitch
import kotlinx.coroutines.launch

/** A user-enabled experimental secondary display, separate from the existing private-screen test. */
@Composable
internal fun ExperimentalPhoneSettings() {
    val context = LocalContext.current.applicationContext
    val jobs = rememberCoroutineScope()
    val session = ExperimentalPhoneSession
    val enabled by session.enabledState.collectAsStateWithLifecycle()
    val state by session.state.collectAsStateWithLifecycle()
    val ready = state as? State.Ready
    val status = when (val actual = state) {
        State.Idle -> stringResource(
            if (enabled) R.string.phone_experiment_idle_enabled else R.string.phone_experiment_disabled,
        )
        State.Starting -> stringResource(R.string.phone_experiment_starting)
        is State.Failed -> stringResource(R.string.phone_experiment_failed)
        is State.Ready -> {
            val screen = stringResource(
                if (actual.scope.independent) R.string.phone_experiment_ready else R.string.phone_experiment_limited,
                actual.scope.displayId, actual.scope.width, actual.scope.height,
            )
            if (actual.scope.targetPackage.isBlank()) screen
            else stringResource(R.string.phone_experiment_target, screen, actual.scope.targetPackage)
        }
    }

    DsSettingsGroup(if (ready == null) 1 else 2) { index ->
        if (index == 0) {
            DsSettingsRow(
                title = stringResource(R.string.phone_experiment_title),
                subtitle = status,
                icon = DsRoundedIcons.Monitor,
                trailing = { DsSwitch(checked = enabled, onCheckedChange = null) },
                onClick = {
                    // One explicit user action selects the execution mode, not a target app.
                    // Existing phone tools initiate the actual requested Android operation.
                    jobs.launch {
                        if (session.enabled) session.exit()
                        else session.start(context)
                    }
                },
            )
        } else if (ready != null) {
            ExperimentalPhonePreview(ready.scope)
        }
    }
    (state as? State.Failed)?.let {
        DsHintBanner(text = it.message, icon = DsRoundedIcons.Error, tone = DsStatusTone.DANGER)
    }
    SettingsSectionFooter(stringResource(R.string.phone_experiment_note))
}

@Composable
private fun ExperimentalPhonePreview(scope: ExperimentalPhoneSession.Scope) {
    val frame by ExperimentalPhoneSession.preview.collectAsStateWithLifecycle()
    val bitmap = frame?.takeIf { it.scope == scope }?.bitmap
    if (scope.width <= 0 || scope.height <= 0) return
    val padding = AgclioDesign.spacing.lg
    Box(
        modifier = Modifier.fillMaxWidth().padding(padding).aspectRatio(scope.width.toFloat() / scope.height.toFloat())
            .clip(DsSquircleShape(AgclioDesign.radii.concentric(AgclioDesign.radii.cardGroup, padding))),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap == null) {
            DsLoadingRow(stringResource(R.string.phone_background_waiting_frame))
        } else {
            val image = remember(bitmap) { bitmap.asImageBitmap() }
            Image(
                bitmap = image,
                contentDescription = stringResource(R.string.phone_experiment_preview),
                modifier = Modifier.fillMaxWidth(),
                contentScale = ContentScale.Fit,
            )
        }
    }
}
