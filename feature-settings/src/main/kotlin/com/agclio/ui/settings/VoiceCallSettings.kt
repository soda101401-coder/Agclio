package com.agclio.ui.settings

import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.agclio.core.resources.R
import com.agclio.core.voice.*
import com.agclio.data.agent.acp.AcpPreferences
import com.agclio.data.local.AgentPersistentStorage
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.remote.AgyHubClient
import com.agclio.data.session.ProviderId
import com.agclio.data.session.RustBridgeControlStore
import com.agclio.domain.model.AgentKind
import com.agclio.ui.agents.AgentStatusEntry
import com.agclio.ui.agents.ProviderAccountHeroState
import com.agclio.ui.agents.projectProviderAccountHero
import com.agclio.ui.designsystem.*
import kotlinx.coroutines.flow.StateFlow

internal data class NativeVoiceStatus(
    val agent: AgentKind,
    val account: ProviderAccountHeroState,
    val nativeRoute: Boolean,
    val recognitionAccount: ProviderAccountHeroState? = null,
)

@Composable
internal fun rememberNativeVoiceStatus(
    enabledAgents: Set<AgentKind>,
    agyAuthInfo: StateFlow<AgyHubClient.AgyAuthInfo>,
    agyStatus: AgentStatusEntry?,
    agyUseAcp: Boolean,
): List<NativeVoiceStatus> {
    val context = LocalContext.current
    val runtime by remember(context) { RuntimeEnvironments.observeCurrent(context) }
        .collectAsStateWithLifecycle(initialValue = RuntimeEnvironments.current(context))
    val profile by remember(context) { AgentPersistentStorage.observeActiveProfile(context) }
        .collectAsStateWithLifecycle(initialValue = AgentPersistentStorage.activeProfileOrNull(context))
    val remoteMode by remember(context) { AuthPreferences.getInstance(context).observeRemoteMode() }
        .collectAsStateWithLifecycle(initialValue = AuthPreferences.currentRemoteMode)
    val remote = AuthPreferences.isRemoteEndpoint(remoteMode, AuthPreferences.currentBridgeHttpUrl, AuthPreferences.currentHubUrl)
    val store = RustBridgeControlStore
    val catalog by store.scopedAuthCatalog.collectAsStateWithLifecycle()
    val hubAuth by agyAuthInfo.collectAsStateWithLifecycle()
    val providers = enabledNativeVoiceProviders(enabledAgents)
    val codexNative = AcpPreferences.get(context).selection(AgentKind.CODEX).isBlank()
    // Passive, scoped native account read. probe=false never starts a CLI/Hub.
    LaunchedEffect(runtime.id, profile, remote, providers, agyUseAcp) {
        if (providers.isEmpty()) return@LaunchedEffect
        if (remote) store.refreshAuthStatuses()
        else if (profile != null) providers.forEach { provider ->
            store.readScopedAuthStatus(if (provider == AgentKind.AGY) ProviderId.AGY else ProviderId.CODEX,
                runtime.id, profile, probe = false)
        }
    }
    return providers.map { provider ->
        val id = if (provider == AgentKind.AGY) ProviderId.AGY else ProviderId.CODEX
        val row = if (remote || profile != null) store.currentAuthRow(
            catalog, id, profile.takeUnless { remote }, runtime.id.takeUnless { remote },
        ) else null
        val hub = provider == AgentKind.AGY && !agyUseAcp
        // Explicit AGY recognition can use the independent Hub even from an ACP chat.
        // Never present the ACP account as proof that its separate Hub is signed in.
        val hubEntry = agyStatus.takeIf { hub }
        val hubReady = hubEntry?.isReady == true ||
            (hubAuth.status == AgyHubClient.AgyAuthStatus.AUTHENTICATED &&
                hubAuth.isLoggedIn && hubEntry?.isSignedOut != true)
        val recognitionAccount = if (provider == AgentKind.AGY) projectAgyAccountHero(
            row?.phase.takeIf { hub },
            hubReady,
            hubEntry?.isSignedOut == true || hubAuth.status == AgyHubClient.AgyAuthStatus.UNAUTHENTICATED,
            hubEntry?.pending == true || hubAuth.status == AgyHubClient.AgyAuthStatus.CHECKING,
            hubEntry?.needsInstall == true,
        ) else null
        val account = if (hub) checkNotNull(recognitionAccount) else projectProviderAccountHero(row?.phase)
        NativeVoiceStatus(provider, account, !remote && (if (provider == AgentKind.CODEX) codexNative else !agyUseAcp), recognitionAccount)
    }
}

@Composable
internal fun VoiceCallSettings(settings: VoiceSettings, cardBg: Color, native: List<NativeVoiceStatus>) {
    val context = LocalContext.current
    val method = settings.voiceModeEngine.callMethod
    val follows = method == VoiceModeEngine.AUTO
    val selectedRealtime = method.realtimeCredentialSlot != null
    val rows = buildList<Pair<String, @Composable () -> Unit>> {
        add("method" to {
            DsAnchoredChoiceRow(
                title = stringResource(R.string.voice_settings_call_method),
                options = listOf(
                    VoiceModeEngine.AUTO to R.string.voice_call_follow_model,
                    VoiceModeEngine.AGENT_CASCADED to R.string.voice_call_normal_model,
                    VoiceModeEngine.OPENAI_REALTIME to R.string.voice_call_openai,
                    VoiceModeEngine.GEMINI_LIVE to R.string.voice_call_gemini,
                ).map { DsSegmentOption(it.first, stringResource(it.second)) },
                selected = method,
                onSelect = { selected -> VoicePreferences.update(context) { it.selectCallMethod(selected) } },
            )
        })
        if (follows) {
            for (status in native) add("native-${status.agent}" to {
                val title = stringResource(if (status.agent == AgentKind.AGY) R.string.voice_native_agy else R.string.voice_native_codex)
                DsSettingsRow(
                    title = title,
                    trailingText = stringResource(status.account.labelRes),
                    subtitle = if (!status.nativeRoute) stringResource(R.string.voice_call_current_route_normal) else null,
                )
            })
            if (native.any { it.agent == AgentKind.AGY && it.nativeRoute && it.account.signedIn }) {
                add("agy-voice" to {
                    DsAnchoredChoiceRow(
                        title = stringResource(R.string.voice_settings_agy_voice_label),
                        options = VoiceSettings.AGY_OFFICIAL_VOICES.map { DsSegmentOption(it, it) },
                        selected = AgyVoiceClient.sanitizeVoiceName(settings.agyVoiceName),
                        onSelect = { voice -> VoicePreferences.update(context) { it.selectAgyCallVoice(voice) } },
                    )
                })
            }
        }
        if (selectedRealtime) {
            add("key" to { RealtimeVoiceCredentialRows(method, settings) })
            add("voice" to {
                val openAi = method == VoiceModeEngine.OPENAI_REALTIME
                DsAnchoredChoiceRow(
                    title = stringResource(R.string.voice_upgrade_pick_voice_title),
                    options = (if (openAi) VoiceSettings.OPENAI_REALTIME_VOICES else VoiceSettings.GEMINI_LIVE_VOICES)
                        .map { DsSegmentOption(it, it) },
                    selected = if (openAi) settings.realtimeVoice else settings.geminiLiveVoice,
                    onSelect = { voice -> VoicePreferences.update(context) {
                        if (openAi) it.copy(realtimeVoice = voice) else it.copy(geminiLiveVoice = voice)
                    } },
                )
            })
        }
        add("echo" to { VoiceToggle(R.string.voice_settings_hardware_aec, settings.hardwareAecEnabled) { value ->
            VoicePreferences.update(context) { it.copy(hardwareAecEnabled = value) }
        } })
        if (selectedRealtime || (follows && native.any { it.agent == AgentKind.AGY && it.nativeRoute })) {
            add("interrupt" to { VoiceToggle(R.string.voice_settings_barge_in, settings.bargeInEnabled) { value ->
                VoicePreferences.update(context) { it.copy(bargeInEnabled = value) }
            } })
        }
        // Ordinary calls (including DOT) keep these preferences even when developer calls use an external service.
        add("send" to { VoiceToggle(R.string.voice_call_normal_auto_send, settings.autoSendOnSilence) { value ->
            VoicePreferences.update(context) { it.copy(autoSendOnSilence = value) }
        } })
        add("brief" to { VoiceToggle(R.string.voice_call_normal_brief, settings.voiceConcisePromptEnabled) { value ->
            VoicePreferences.update(context) { it.copy(voiceConcisePromptEnabled = value) }
        } })
        add("thinking" to {
            DsAnchoredChoiceRow(
                title = stringResource(R.string.voice_call_normal_thinking),
                options = listOf(
                    DsSegmentOption(VoiceCallThinkingTier.OFF, stringResource(R.string.voice_call_thinking_tier_off)),
                    DsSegmentOption(VoiceCallThinkingTier.LOW, stringResource(R.string.voice_call_thinking_tier_low)),
                ),
                selected = if (settings.voiceCallThinkingTier == VoiceCallThinkingTier.OFF) VoiceCallThinkingTier.OFF
                    else VoiceCallThinkingTier.LOW,
                onSelect = { tier -> VoicePreferences.update(context) {
                    if (tier == VoiceCallThinkingTier.LOW && it.voiceCallThinkingTier == VoiceCallThinkingTier.MEDIUM) it
                    else it.copy(voiceCallThinkingTier = tier)
                } },
            )
        })
        add("live" to { VoiceToggle(R.string.voice_upgrade_live_island_title, settings.liveIslandEnabled) { value ->
            VoicePreferences.update(context) { it.copy(liveIslandEnabled = value) }
        } })
    }
    DsSettingsGroup(rows.size, containerColor = cardBg, itemKey = { rows[it].first }) { rows[it].second() }
    DsSectionFooter(stringResource(R.string.voice_call_dots_note))
}
