package ai.antigem.ui.components

import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.memory.MemoryBridgeClient
import ai.antigem.data.preferences.AuthPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn

/** Observe the existing persistence identity, not just the displayed environment name. */
@Composable
fun observedPersistenceStorageScope(): String {
    val context = LocalContext.current
    val scopes = remember(context) {
        val preferences = AuthPreferences.getInstance(context)
        combine(
            RuntimeEnvironments.observeCurrent(context),
            preferences.observeRemoteMode(),
            preferences.agyBridgeHttpUrl,
            preferences.agyHubUrl
        ) { _, _, _, _ -> MemoryBridgeClient.storageScope() }
            .distinctUntilChanged()
            .flowOn(Dispatchers.IO)
    }
    val initial = remember(context) { MemoryBridgeClient.storageScope() }
    return scopes.collectAsState(initial = initial).value
}
