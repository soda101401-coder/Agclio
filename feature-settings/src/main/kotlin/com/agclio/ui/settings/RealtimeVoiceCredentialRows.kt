package com.agclio.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.agclio.core.resources.R
import com.agclio.core.voice.VoiceModeEngine
import com.agclio.core.voice.VoicePreferences
import com.agclio.core.voice.VoiceSettings
import com.agclio.theme.AgclioDesign
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.components.ChatToastType
import com.agclio.ui.designsystem.DsInsetDivider
import com.agclio.ui.designsystem.DsInputDialog
import com.agclio.ui.designsystem.DsSettingsRow

/** Independent realtime calls use their own endpoint-bound credentials, never STT/TTS keys. */
@Composable
internal fun RealtimeVoiceCredentialRows(engine: VoiceModeEngine, settings: VoiceSettings) {
    val slot = engine.realtimeCredentialSlot ?: return
    val context = LocalContext.current
    val endpoint = settings.endpointFor(slot)
    val title = stringResource(
        if (engine == VoiceModeEngine.OPENAI_REALTIME) R.string.voice_realtime_openai_api_key
        else R.string.voice_realtime_gemini_api_key,
    )
    val required = stringResource(R.string.voice_realtime_key_required)
    val failure = stringResource(R.string.voice_realtime_key_save_failed)
    var configured by remember(context, slot, endpoint) { mutableStateOf((VoicePreferences.getApiKeyForEndpoint(context, slot, endpoint)?.isNotBlank() == true)) }
    var editing by remember(slot, endpoint) { mutableStateOf(false) }

    fun save(value: String) {
        val clean = value.trim()
        val saved = runCatching {
            VoicePreferences.setApiKeyForEndpoint(context, slot, endpoint, clean) &&
                (VoicePreferences.getApiKeyForEndpoint(context, slot, endpoint)?.isNotBlank() == true) == clean.isNotEmpty()
        }.getOrDefault(false)
        configured = (VoicePreferences.getApiKeyForEndpoint(context, slot, endpoint)?.isNotBlank() == true)
        if (saved) {
            editing = false
        } else {
            AppToastHelper.showToast(failure, ChatToastType.ERROR)
        }
    }

    Column {
        DsSettingsRow(
            title = title,
            trailingText = if (configured) "••••••••" else stringResource(R.string.memory_manage_not_configured),
            showChevron = true,
            onClick = { editing = true },
        )
        if (configured) {
            DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
            DsSettingsRow(
                title = stringResource(R.string.voice_ext_clear_key),
                destructive = true,
                onClick = { save("") },
            )
        }
    }
    if (editing) {
        DsInputDialog(
            title = title,
            initialValue = "",
            confirmLabel = stringResource(android.R.string.ok),
            dismissLabel = stringResource(android.R.string.cancel),
            placeholder = stringResource(R.string.voice_ext_api_key_placeholder),
            secret = true,
            validator = { if (it.isBlank()) required else null },
            onDismiss = { editing = false },
            onConfirm = ::save,
        )
    }
}
