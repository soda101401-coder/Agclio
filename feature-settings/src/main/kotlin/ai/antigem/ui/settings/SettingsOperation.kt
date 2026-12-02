package ai.antigem.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember

/** One page-local UI operation at a time. Native data and errors remain owned by each page. */
internal class SettingsOperation {
    private val running = mutableStateOf(false)
    val busy: State<Boolean> = running

    suspend fun run(action: suspend () -> Unit) {
        if (running.value) return
        running.value = true
        try {
            action()
        } finally {
            running.value = false
        }
    }
}

@Composable
internal fun rememberSettingsOperation(vararg keys: Any?): SettingsOperation =
    remember(*keys) { SettingsOperation() }
