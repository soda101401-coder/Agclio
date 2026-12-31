package com.agclio.data.local

import android.content.Context
import com.agclio.data.preferences.AuthPreferences
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/** Both Android device sockets belong to the same UI attachment of the native
 * Bridge. Re-observe real owner/status receipts, including recovery of the
 * same service-owned Bridge after an unconfirmed stop or Binder disconnect. */
internal fun observeDeviceHostProfile(context: Context, session: RustLocalBridge.Session): Flow<String?> {
    val prefs = AuthPreferences.getInstance(context)
    return deviceHostProfileFlow(
        AgentPersistentStorage.observeActiveProfile(context),
        LocalServerManager.rustHostStatus,
        RuntimeHostClient.bridgeOwner,
        prefs.observeRemoteMode(),
        prefs.observeBridgeEndpoints(),
    ) {
        LocalServerManager.isCurrentRustHost(session) &&
            !AuthPreferences.currentRemoteMode && !AuthPreferences.isRemoteEndpoint()
    }
}

internal fun deviceHostProfileFlow(
    profile: Flow<String?>,
    hostStatus: Flow<LocalServerStatus>,
    nativeOwner: Flow<*>,
    remoteMode: Flow<Boolean>,
    endpoints: Flow<*>,
    ownsHost: () -> Boolean,
): Flow<String?> = combine(profile, hostStatus, nativeOwner, remoteMode, endpoints) { active, _, _, _, _ ->
    active?.takeIf { ownsHost() }
}.distinctUntilChanged()

/** Only the phone UI needs accessibility. Browser sockets use the host profile directly. */
internal fun phoneDeviceHostProfile(profile: Flow<String?>, accessibilityReady: Flow<Boolean>): Flow<String?> =
    combine(profile, accessibilityReady) { active, ready -> active?.takeIf { ready } }.distinctUntilChanged()
