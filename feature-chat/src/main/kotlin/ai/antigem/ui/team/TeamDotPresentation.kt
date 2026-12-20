package ai.antigem.ui.team

import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.LocalAppComponentSizes
import ai.antigem.theme.LocalAppTypographyTokens
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private fun TextStyle.dotScale() = copy(fontSize = fontSize * 1.04f, lineHeight = lineHeight * 1.04f)

@Composable
internal fun TeamDotScreen(
    controller: TeamDotController,
    onBackToChat: () -> Unit,
    onStartVoiceCall: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val material = MaterialTheme.typography
    val tokens = AgclioDesign.typography
    val sizes = AgclioDesign.sizes
    val dotMaterial = remember(material) {
        material.copy(
            titleLarge = material.titleLarge.dotScale(),
            titleMedium = material.titleMedium.dotScale(),
            titleSmall = material.titleSmall.dotScale(),
            bodyLarge = material.bodyLarge.dotScale(),
            bodyMedium = material.bodyMedium.dotScale(),
            bodySmall = material.bodySmall.dotScale(),
            labelLarge = material.labelLarge.dotScale(),
            labelMedium = material.labelMedium.dotScale(),
            labelSmall = material.labelSmall.dotScale(),
        )
    }
    val dotTokens = remember(tokens) {
        tokens.copy(
            sectionTitle = tokens.sectionTitle.dotScale(),
            pageTitle = tokens.pageTitle.dotScale(),
            rowTitle = tokens.rowTitle.dotScale(),
            rowSubtitle = tokens.rowSubtitle.dotScale(),
        )
    }
    val dotSizes = remember(sizes) {
        sizes.copy(
            settingsRowMinHeight = sizes.settingsRowMinHeight + 2.dp,
            topBarCircleButton = sizes.topBarCircleButton + 1.dp,
            composerActionButton = sizes.composerActionButton + 1.dp,
        )
    }
    CompositionLocalProvider(
        LocalAppTypographyTokens provides dotTokens,
        LocalAppComponentSizes provides dotSizes,
    ) {
        MaterialTheme(typography = dotMaterial) {
            TeamDotConversation(controller, onBackToChat, onStartVoiceCall, modifier)
        }
    }
}

@Composable
internal fun teamDotMessageTextStyle(): TextStyle =
    MaterialTheme.typography.bodyLarge.copy(lineHeight = 24.sp)
