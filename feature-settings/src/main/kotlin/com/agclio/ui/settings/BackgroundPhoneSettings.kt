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
import com.agclio.data.automation.background.BackgroundPhoneSession
import com.agclio.data.automation.background.BackgroundPhoneSession.State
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

/** User-controlled preview of the actual app-owned secondary display, not a phone-control mode. */
@Composable
internal fun BackgroundPhoneSettings() {
    val context = LocalContext.current
    val jobs = rememberCoroutineScope()
    val session = BackgroundPhoneSession
    val state by session.state.collectAsStateWithLifecycle()
    val active = state is State.Starting || state is State.Ready
    val ready = state as? State.Ready
    val status = when (val current = state) {
        State.Idle -> stringResource(R.string.phone_background_idle)
        State.Starting -> stringResource(R.string.phone_background_starting)
        is State.Ready -> stringResource(
            R.string.phone_background_ready,
            current.scope.displayId, current.scope.width, current.scope.height
        )
        is State.Failed -> stringResource(R.string.phone_background_failed)
    }

    DsSettingsGroup(if (ready == null) 1 else 2) { index ->
        if (index == 0) {
            DsSettingsRow(
                title = stringResource(R.string.phone_background_title),
                subtitle = status,
                icon = DsRoundedIcons.Monitor,
                trailing = { DsSwitch(checked = active, onCheckedChange = null) },
                onClick = {
                    jobs.launch {
                        when (session.state.value) {
                            State.Starting, is State.Ready -> session.stop()
                            State.Idle, is State.Failed -> session.start(context.applicationContext)
                        }
                    }
                }
            )
        } else if (ready != null) {
            BackgroundPhonePreview(ready.scope)
        }
    }
    (state as? State.Failed)?.let {
        DsHintBanner(text = it.message, icon = DsRoundedIcons.Error, tone = DsStatusTone.DANGER)
    }
    SettingsSectionFooter(stringResource(R.string.phone_background_note))
}

@Composable
private fun BackgroundPhonePreview(scope: BackgroundPhoneSession.Scope) {
    val frame by BackgroundPhoneSession.preview.collectAsStateWithLifecycle()
    val bitmap = frame?.takeIf { it.scope == scope }?.bitmap
    val ratio = scope.width.toFloat() / scope.height.toFloat()
    val padding = AgclioDesign.spacing.lg
    Box(
        modifier = Modifier.fillMaxWidth().padding(padding).aspectRatio(ratio)
            .clip(DsSquircleShape(AgclioDesign.radii.concentric(AgclioDesign.radii.cardGroup, padding))),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap == null) {
            DsLoadingRow(stringResource(R.string.phone_background_waiting_frame))
        } else {
            val image = remember(bitmap) { bitmap.asImageBitmap() }
            Image(
                bitmap = image,
                contentDescription = stringResource(R.string.phone_background_preview),
                modifier = Modifier.fillMaxWidth(),
                contentScale = ContentScale.Fit,
            )
        }
    }
}
