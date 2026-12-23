package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsClearMaterialBackdrop
import ai.antigem.ui.designsystem.DsProgress
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsTopBar
import ai.antigem.ui.designsystem.DsTopBarActionCapsule
import ai.antigem.ui.designsystem.DsTopBarCapsuleAction
import ai.antigem.ui.designsystem.DsTopBarIconButton
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow

/** The native WebView stays below the header; never sample a backdrop from the previous window. */
@Composable
internal fun AgentWebConsoleHeader(
    title: String,
    baseUrl: String,
    onDismiss: () -> Unit,
    webBack: DsTopBarCapsuleAction?,
    refresh: DsTopBarCapsuleAction,
    loadProgress: Int,
    external: DsTopBarCapsuleAction? = null,
) {
    DsClearMaterialBackdrop {
        DsTopBar(
            title = title,
            navigationIcon = DsRoundedIcons.Close,
            navigationDescription = stringResource(R.string.accounts_ui_cancel),
            onNavigateBack = onDismiss,
            containerColor = MaterialTheme.colorScheme.background,
            applyEdgeMaterial = false,
            centerContent = {
                Column {
                    Text(title, style = AgclioDesign.typography.rowTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        text = baseUrl,
                        style = AgclioDesign.typography.rowSubtitle.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        ) {
            if (webBack == null && external == null) {
                DsTopBarIconButton(refresh.icon, refresh.contentDescription, refresh.onClick, enabled = refresh.enabled)
            } else {
                DsTopBarActionCapsule(actions = listOfNotNull(webBack, refresh, external))
            }
        }
        val height = AgclioDesign.borders.strong
        if (loadProgress in 1..99) {
            DsProgress(loadProgress / 100f, modifier = Modifier.fillMaxWidth(), trackHeight = height)
        } else {
            Spacer(Modifier.height(height))
        }
    }
}
