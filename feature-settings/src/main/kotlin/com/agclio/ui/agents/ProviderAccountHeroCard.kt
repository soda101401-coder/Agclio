package com.agclio.ui.agents

import com.agclio.domain.model.AgentKind
import com.agclio.theme.AgclioDesign
import com.agclio.ui.components.AgentBrandLogo
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.DsStatusPill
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

/**
 * Shared top-level account & runtime status hero card for provider settings screens.
 * Renders [AccountAvatar] only for a verified account and
 * falls back to [AgentBrandLogo] when signed out or checking.
 */
@Composable
internal fun ProviderAccountHeroCard(
    agent: AgentKind?,
    brand: String,
    state: ProviderAccountHeroState,
    cardBg: Color,
    detail: String? = null,
    avatarUrl: String? = null,
    avatarEmail: String = "",
    avatarName: String = "",
    errorSummary: String? = null,
    onAction: (() -> Unit)? = null,
    brandIcon: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val identity = providerHeroIdentity(brand, state.signedIn, avatarName, avatarEmail, detail)
    DsGroupedCard(
        modifier = modifier.fillMaxWidth(),
        containerColor = cardBg,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (state.signedIn && (avatarEmail.isNotBlank() || avatarName.isNotBlank() || !avatarUrl.isNullOrBlank())) {
                    AccountAvatar(
                        avatarUrl = avatarUrl,
                        email = avatarEmail,
                        displayName = avatarName.ifBlank { identity.title },
                        size = 36.dp,
                        showVerifiedBadge = true,
                    )
                } else if (brandIcon != null) {
                    brandIcon()
                } else if (agent != null) {
                    AgentBrandLogo(
                        agent = agent,
                        size = 36.dp,
                    )
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = identity.title,
                        style = AgclioDesign.typography.rowTitle,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!identity.subtitle.isNullOrBlank()) {
                        Text(
                            text = identity.subtitle,
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                DsStatusPill(
                    label = stringResource(state.labelRes),
                    tone = state.tone,
                    lifecycleDot = state == ProviderAccountHeroState.SIGNED_IN,
                )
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
            if (state.primaryActionRes != null && onAction != null) {
                DsButton(
                    text = stringResource(state.primaryActionRes),
                    onClick = onAction,
                    kind = DsButtonKind.PRIMARY,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}


/** Compose transport/setup controls and the common account card with one shared spacing rule. */
@Composable
internal fun ProviderSettingsHeroHeader(
    header: (@Composable () -> Unit)?,
    content: @Composable () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
        header?.invoke()
        content()
    }
}
