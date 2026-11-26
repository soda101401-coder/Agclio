package ai.antigem.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/** Host-registered Composable hooks for app-level screens/dialogs wired in AntiGemApplication. */
object CodeBlockHooks {
    @Volatile
    var commandRunDialog: (@Composable (command: String, onDismiss: () -> Unit) -> Unit)? = null

    @Volatile
    var changelogScreen: (@Composable (cardBg: Color, cardBorder: BorderStroke) -> Unit)? = null

    @Volatile
    var whatsNewCard: (@Composable (cardBg: Color, cardBorder: BorderStroke, onClick: () -> Unit) -> Unit)? = null
}
