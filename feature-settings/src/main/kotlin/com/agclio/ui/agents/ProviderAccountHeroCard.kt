package com.agclio.ui.agents

import com.agclio.domain.model.AgentKind
import com.agclio.theme.AgclioDesign
import com.agclio.ui.components.AgentBrandLogo
import com.agclio.ui.components.BrandLogoSizes
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.DsStatusPill
import com.agclio.ui.designsystem.DsStatusTone
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Shared top-level account & runtime status hero card for provider settings screens.
 * Renders [AccountAvatar] when signed in (with explicit verified badge control) and
 * falls back to [AgentBrandLogo] when signed out or checking.
 */
@Composable
internal fun ProviderAccountHeroCard(
    agent: AgentKind,
    title: String,
    statusBadge: String? = null,
    statusTone: DsStatusTone,
    cardBg: Color,
    subtitle: String? = null,
    signedIn: Boolean = false,
    showVerifiedBadge: Boolean = signedIn,
    avatarUrl: String? = null,
    avatarEmail: String = "",
    avatarName: String = "",
    lifecycleDot: Boolean = false,
    errorSummary: String? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    DsGroupedCard(
        modifier = modifier,
        containerColor = cardBg,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (signedIn && (avatarEmail.isNotBlank() || avatarName.isNotBlank() || !avatarUrl.isNullOrBlank())) {
                    AccountAvatar(
                        avatarUrl = avatarUrl,
                        email = avatarEmail,
                        displayName = avatarName.ifBlank { title },
                        size = 36.dp,
                        showVerifiedBadge = showVerifiedBadge,
                    )
                } else {
                    AgentBrandLogo(
                        agent = agent,
                        size = BrandLogoSizes.Settings,
                    )
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = title,
                        style = AgclioDesign.typography.rowTitle,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!subtitle.isNullOrBlank()) {
                        Text(
                            text = subtitle,
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (trailing != null) {
                    trailing()
                } else if (!statusBadge.isNullOrBlank()) {
                    DsStatusPill(
                        label = statusBadge,
                        tone = statusTone,
                        lifecycleDot = lifecycleDot,
                    )
                }
            }
            if (!errorSummary.isNullOrBlank()) {
                Text(
                    text = errorSummary,
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (!actionLabel.isNullOrBlank() && onAction != null) {
                DsButton(
                    text = actionLabel,
                    onClick = onAction,
                    kind = DsButtonKind.PRIMARY,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}
