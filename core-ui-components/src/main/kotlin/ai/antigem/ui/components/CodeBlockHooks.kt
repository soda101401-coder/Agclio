package ai.antigem.ui.components

import androidx.compose.runtime.Composable

/** Host-registered Composable hooks for app-level screens/dialogs wired in AgclioApplication. */
object CodeBlockHooks {
    @Volatile
    var commandRunDialog: (@Composable (command: String, onDismiss: () -> Unit) -> Unit)? = null
}
