package ai.antigem.ui.components

import ai.antigem.data.checkpoint.ProjectCheckpoints
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.memory.MemoryBridgeClient
import ai.antigem.data.preferences.AuthPreferences
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn

@Composable
fun observedPersistenceStorageScope(): String = observedStorageScope(MemoryBridgeClient::storageScope)

/** Checkpoints belong to the selected runtime and HOME, not the shared memory profile. */
@Composable
fun observedCheckpointStorageScope(): String = observedStorageScope { ProjectCheckpoints.storageScope() }

@Composable
private fun observedStorageScope(resolve: () -> String): String {
    val context = LocalContext.current
    val scopes = remember(context, resolve) {
        val preferences = AuthPreferences.getInstance(context)
        combine(
            RuntimeEnvironments.observeCurrent(context),
            preferences.observeRemoteMode(),
            preferences.agyBridgeHttpUrl,
            preferences.agyHubUrl
        ) { _, _, _, _ -> resolve() }
            .distinctUntilChanged()
            .flowOn(Dispatchers.IO)
    }
    val initial = remember(context, resolve) { resolve() }
    return scopes.collectAsStateWithLifecycle(initialValue = initial).value
}
