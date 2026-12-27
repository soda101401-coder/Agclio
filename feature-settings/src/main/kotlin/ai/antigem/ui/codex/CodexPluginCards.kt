package ai.antigem.ui.codex

import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsReadableForeground

import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.settings.AgentCatalogText

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.layout.ContentScale
import coil.compose.AsyncImage
import java.io.File
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun Hint(text: String) {
    Text(text, style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun Progress(action: String) {
    DsLoadingRow(
        when (action) {
                "install" -> stringResource(R.string.claude_settings_screen_installing)
                "uninstall", "remove" -> stringResource(R.string.claude_settings_screen_removing)
                "update" -> stringResource(R.string.claude_settings_screen_updating)
                else -> stringResource(R.string.claude_settings_screen_working)
            }
    )
}

private fun localizedPluginCategory(raw: String, catalogText: AgentCatalogText.Display): String = when {
    catalogText != AgentCatalogText.Display.CHINESE -> raw
    else -> when (raw.trim().lowercase()) {
        "communication" -> "沟通协作"
        "productivity" -> "效率办公"
        "coding", "developer tools", "development" -> "开发工具"
        "design" -> "设计"
        "data", "analytics", "data & analytics" -> "数据分析"
        "finance" -> "财务"
        "marketing" -> "营销"
        "sales" -> "销售"
        "support", "customer support" -> "客服支持"
        "security" -> "安全"
        "utilities" -> "实用工具"
        "education" -> "教育"
        "media" -> "媒体"
        "other" -> "其他"
        else -> catalogText.name(raw)
    }
}

private fun parseHexColor(hex: String?): Color? {
    val clean = hex?.trim()?.removePrefix("#") ?: return null
    if (clean.length != 6 && clean.length != 8) return null
    val value = clean.toLongOrNull(16) ?: return null
    return Color(if (clean.length == 6) (0xFF000000L or value) else value)
}

@Composable
private fun PluginIcon(p: CxPlugin) {
    val dark = isAppInDarkTheme()
    val model: Any? = remember(p.logoUrl, p.logoUrlDark, p.composerIconUrl, p.logoPath, p.logoPathDark, dark) {
        val url = (if (dark) p.logoUrlDark else p.logoUrl)
            ?: (if (dark) p.logoUrl else p.logoUrlDark)
            ?: p.composerIconUrl
        if (!url.isNullOrBlank()) url
        else {
            val local = (if (dark) p.logoPathDark else p.logoPath)
                ?: (if (dark) p.logoPath else p.logoPathDark)
            local?.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isFile }
        }
    }
    val tint = remember(p.brandColor) { parseHexColor(p.brandColor) }
    val bg = tint?.copy(alpha = 0.14f) ?: MaterialTheme.colorScheme.surfaceVariant
    val fg = tint ?: MaterialTheme.colorScheme.onSurfaceVariant
    var loadFailed by remember(model) { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .size(36.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(bg),
        contentAlignment = Alignment.Center
    ) {
        if (model != null && !loadFailed) {
            AsyncImage(
                model = model,
                contentDescription = p.title,
                contentScale = ContentScale.Fit,
                onError = { loadFailed = true },
                modifier = Modifier.size(24.dp).clip(RoundedCornerShape(6.dp))
            )
        } else {
            val initial = p.title.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "P"
            Text(
                text = initial,
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = dsReadableForeground(bg.compositeOver(dsGroupedCardColor()), fg)
            )
        }
    }
}

@Composable
internal fun PluginCard(
    p: CxPlugin,
    op: String?,
    showSwitch: Boolean = false,
    showInstalledBadge: Boolean = true,
    action: @Composable () -> Unit
) {
    val catalogText = AgentCatalogText.current()
    val metaText = listOfNotNull(
        p.version?.let { "v$it" },
        p.category?.let { localizedPluginCategory(it, catalogText) },
        catalogText.name(p.marketplace),
        if (p.installed && !showSwitch) when (p.enabled) {
            true -> stringResource(R.string.agclio_codex_plugins_enabled)
            false -> stringResource(R.string.agclio_codex_plugins_disabled)
            null -> null
        } else null,
        if (p.installPolicy == "NOT_AVAILABLE") stringResource(R.string.agclio_codex_plugins_unavailable) else null,
        when (p.disabledReason) {
            "disabled_by_admin" -> stringResource(R.string.agclio_codex_plugins_admin_disabled)
            "plan_not_eligible" -> p.eligiblePlanTypes.takeIf { it.isNotEmpty() }?.let {
                stringResource(R.string.agclio_codex_plugins_plan_needed, it.joinToString())
            } ?: stringResource(R.string.agclio_codex_plugins_plan_unavailable)
            "required_app_unavailable" -> stringResource(R.string.agclio_codex_plugins_app_unavailable)
            null -> if (p.availability == "DISABLED_BY_ADMIN") stringResource(R.string.agclio_codex_plugins_service_disabled) else null
            else -> p.disabledReason
        }
    ).joinToString(" · ")
    DsGroupedCard(
        contentPadding = PaddingValues(AgclioDesign.spacing.cardPadding),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
            PluginIcon(p)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs)) {
                Text(
                    text = catalogText.name(p.title),
                    style = AgclioDesign.typography.rowTitle,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (metaText.isNotBlank()) {
                    Text(
                        text = metaText,
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            if (op != null) Progress(op)
            else if (p.installed && showInstalledBadge) DsStatusPill(label = stringResource(R.string.claude_settings_screen_installed), tone = DsStatusTone.SUCCESS)
        }
        if (p.description.isNotBlank()) {
            Text(
                text = catalogText.description(p.description),
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (op == null) {
            Row(horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm), verticalAlignment = Alignment.CenterVertically) {
                action()
            }
        }
    }
}
