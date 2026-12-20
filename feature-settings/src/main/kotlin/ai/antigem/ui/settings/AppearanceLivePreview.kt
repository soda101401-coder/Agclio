package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.GlassMaterialStyle
import ai.antigem.theme.LocalSettingsGlyphPalette
import ai.antigem.theme.SettingsGlyphTone
import ai.antigem.theme.ThemeManager
import ai.antigem.theme.derivePrismColorScheme
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.dsReadableForeground
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private enum class AppearancePreviewTab {
    CHAT,
    WORKSPACE,
    SETTINGS
}

/**
 * FlClash-inspired interactive miniature Agclio phone mockup that live-previews
 * the active color scheme, OLED pure-black surface, accent seed, color style,
 * glass material treatment, filled list icons, and chat font scale.
 */
@Composable
internal fun AppearanceLivePreview(
    chatFontScale: Float,
    cardBg: Color,
    modifier: Modifier = Modifier
) {
    val isDark = isAppInDarkTheme()
    val manager = ThemeManager
    val baseScheme = remember(isDark, manager.lightId, manager.darkId, manager.customThemes) {
        manager.baseSchemeOf(manager.themeFor(isDark))
    }
    val previewScheme = remember(
        baseScheme,
        isDark,
        manager.customAccentArgb,
        manager.colorStyle,
        manager.pureBlackEnabled
    ) {
        derivePrismColorScheme(
            baseScheme = baseScheme,
            seedArgb = manager.customAccentArgb,
            isDark = isDark,
            style = manager.colorStyle,
            pureBlack = manager.pureBlackEnabled
        )
    }
    val filledIcons = manager.filledPrefixIcons
    var selectedTab by rememberSaveable { mutableStateOf(AppearancePreviewTab.CHAT) }

    DsGroupedCard(
        modifier = modifier.fillMaxWidth(),
        containerColor = cardBg,
        contentPadding = PaddingValues(
            horizontal = AgclioDesign.spacing.md,
            vertical = AgclioDesign.spacing.lg
        ),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
    ) {
        Box(
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = Alignment.Center
        ) {
            MiniPhoneMockup(
                scheme = previewScheme,
                groupedCardColor = cardBg,
                selectedTab = selectedTab,
                onSelectTab = { selectedTab = it },
                material = manager.glassMaterialStyle,
                frostedTransparency = manager.cardTransparency / 100f,
                filledIcons = filledIcons,
                chatFontScale = chatFontScale
            )
        }
        Text(
            text = stringResource(R.string.prism_preview_hint),
            style = AgclioDesign.typography.rowSubtitle,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun MiniPhoneMockup(
    scheme: ColorScheme,
    groupedCardColor: Color,
    selectedTab: AppearancePreviewTab,
    onSelectTab: (AppearancePreviewTab) -> Unit,
    material: GlassMaterialStyle,
    frostedTransparency: Float,
    filledIcons: Boolean,
    chatFontScale: Float
) {
    val isGlass = material == GlassMaterialStyle.LIQUID_GLASS
    val phoneShape = RoundedCornerShape(24.dp)
    val miniCardBg = if (isGlass) {
        scheme.surfaceContainerHigh.copy(alpha = 0.72f)
    } else {
        scheme.surfaceContainerLow
    }
    val miniChromeBg = when (material) {
        GlassMaterialStyle.SOLID -> scheme.surfaceContainerHigh
        GlassMaterialStyle.FROSTED -> scheme.surfaceContainerHigh.copy(alpha = 1f - frostedTransparency)
        GlassMaterialStyle.LIQUID_GLASS -> scheme.surfaceContainerHighest.copy(alpha = 0.78f)
    }
    val tabTitle = when (selectedTab) {
        AppearancePreviewTab.CHAT -> stringResource(R.string.prism_preview_tab_chat)
        AppearancePreviewTab.WORKSPACE -> stringResource(R.string.prism_preview_tab_workspace)
        AppearancePreviewTab.SETTINGS -> stringResource(R.string.prism_preview_tab_settings)
    }

    Box(
        modifier = Modifier
            .width(172.dp)
            .aspectRatio(9f / 16f)
            .clip(phoneShape)
            .background(scheme.background)
            .border(
                width = AgclioDesign.borders.focus,
                color = scheme.outlineVariant.copy(alpha = 0.75f),
                shape = phoneShape
            )
            .padding(horizontal = 8.dp, vertical = 7.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            // Dynamic-island style top pill
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .width(34.dp)
                        .height(4.dp)
                        .clip(CircleShape)
                        .background(scheme.onSurface.copy(alpha = 0.18f))
                )
            }

            // Mini top app bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(miniChromeBg)
                    .then(
                        if (isGlass) {
                            Modifier.border(
                                AgclioDesign.borders.hairline,
                                scheme.outlineVariant.copy(alpha = 0.45f),
                                RoundedCornerShape(10.dp)
                            )
                        } else {
                            Modifier
                        }
                    )
                    .padding(horizontal = 8.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = tabTitle,
                    fontSize = 9.sp,
                    lineHeight = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(scheme.primary)
                )
            }

            // Mini screen body
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                DsMorphingContent(
                    targetState = selectedTab,
                    modifier = Modifier.fillMaxSize(),
                    label = "prism_live_preview_tab"
                ) { tab ->
                    when (tab) {
                        AppearancePreviewTab.CHAT -> MiniChatPage(
                            scheme = scheme,
                            cardColor = miniCardBg,
                            chromeColor = miniChromeBg,
                            isGlass = isGlass,
                            chatFontScale = chatFontScale
                        )
                        AppearancePreviewTab.WORKSPACE -> MiniWorkspacePage(
                            scheme = scheme,
                            cardColor = groupedCardColor,
                            searchColor = miniCardBg,
                            isGlass = isGlass,
                            filledIcons = filledIcons
                        )
                        AppearancePreviewTab.SETTINGS -> MiniSettingsPage(
                            scheme = scheme,
                            cardColor = groupedCardColor,
                            isGlass = isGlass,
                            filledIcons = filledIcons
                        )
                    }
                }
            }

            // Bottom 3-tab floating dock
            MiniBottomTabBar(
                scheme = scheme,
                chromeBg = miniChromeBg,
                isGlass = isGlass,
                selectedTab = selectedTab,
                onSelectTab = onSelectTab
            )
        }
    }
}

@Composable
private fun MiniChatPage(
    scheme: ColorScheme,
    cardColor: Color,
    chromeColor: Color,
    isGlass: Boolean,
    chatFontScale: Float
) {
    val scaledFont = (7.5f * chatFontScale.coerceIn(0.8f, 1.3f)).sp
    val scaledLine = (10f * chatFontScale.coerceIn(0.8f, 1.3f)).sp
    val bubbleText = dsReadableForeground(scheme.primary, scheme.onPrimary)

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            // User bubble
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(scheme.surfaceVariant)
                        .padding(horizontal = 7.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = "Prism UI",
                        fontSize = scaledFont,
                        lineHeight = scaledLine,
                        fontWeight = FontWeight.Medium,
                        color = scheme.onSurface,
                        maxLines = 1
                    )
                }
            }

            // Assistant reply card
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(cardColor)
                    .then(
                        if (isGlass) {
                            Modifier.border(
                                AgclioDesign.borders.hairline,
                                scheme.outlineVariant.copy(alpha = 0.4f),
                                RoundedCornerShape(10.dp)
                            )
                        } else {
                            Modifier
                        }
                    )
                    .padding(7.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(scheme.secondaryContainer)
                            .padding(horizontal = 5.dp, vertical = 1.dp)
                    ) {
                        Text(
                            text = "Agclio",
                            fontSize = 6.5.sp,
                            lineHeight = 8.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = scheme.onSecondaryContainer,
                            maxLines = 1
                        )
                    }
                    Box(
                        modifier = Modifier
                            .width(26.dp)
                            .height(3.dp)
                            .clip(CircleShape)
                            .background(scheme.onSurfaceVariant.copy(alpha = 0.25f))
                    )
                }
                Text(
                    text = "Aa 123",
                    fontSize = scaledFont,
                    lineHeight = scaledLine,
                    color = scheme.onSurface,
                    maxLines = 1
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth(0.85f)
                        .height(4.dp)
                        .clip(CircleShape)
                        .background(scheme.onSurfaceVariant.copy(alpha = 0.26f))
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth(0.58f)
                        .height(4.dp)
                        .clip(CircleShape)
                        .background(scheme.onSurfaceVariant.copy(alpha = 0.18f))
                )
            }
        }

        // Mini floating composer bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(CircleShape)
                .background(chromeColor)
                .border(
                    AgclioDesign.borders.hairline,
                    scheme.outlineVariant.copy(alpha = 0.5f),
                    CircleShape
                )
                .padding(start = 8.dp, end = 3.dp, top = 3.dp, bottom = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Box(
                modifier = Modifier
                    .width(52.dp)
                    .height(4.dp)
                    .clip(CircleShape)
                    .background(scheme.onSurfaceVariant.copy(alpha = 0.3f))
            )
            Box(
                modifier = Modifier
                    .size(14.dp)
                    .clip(CircleShape)
                    .background(scheme.primary),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = DsRoundedIcons.Send,
                    contentDescription = null,
                    tint = bubbleText,
                    modifier = Modifier.size(8.dp)
                )
            }
        }
    }
}

@Composable
private fun MiniWorkspacePage(
    scheme: ColorScheme,
    cardColor: Color,
    searchColor: Color,
    isGlass: Boolean,
    filledIcons: Boolean
) {
    val items = listOf(
        Triple(DsRoundedIcons.Folder, SettingsGlyphTone.DATA, 0.72f),
        Triple(DsRoundedIcons.Code, SettingsGlyphTone.CONNECTION, 0.58f),
        Triple(DsRoundedIcons.File, SettingsGlyphTone.SETTINGS, 0.66f)
    )
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        // Mini search pill
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(CircleShape)
                .background(searchColor)
                .padding(horizontal = 7.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(
                imageVector = DsRoundedIcons.Search,
                contentDescription = null,
                tint = scheme.onSurfaceVariant,
                modifier = Modifier.size(9.dp)
            )
            Box(
                modifier = Modifier
                    .width(44.dp)
                    .height(3.5.dp)
                    .clip(CircleShape)
                    .background(scheme.onSurfaceVariant.copy(alpha = 0.28f))
            )
        }

        // Grouped file card
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(cardColor)
                .then(
                    if (isGlass) {
                        Modifier.border(
                            AgclioDesign.borders.hairline,
                            scheme.outlineVariant.copy(alpha = 0.4f),
                            RoundedCornerShape(10.dp)
                        )
                    } else {
                        Modifier
                    }
                )
                .padding(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            items.forEach { (icon, tone, widthFraction) ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    MiniGlyphBadge(
                        icon = icon,
                        tone = tone,
                        filled = filledIcons,
                        fallbackTint = scheme.onSurface
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(widthFraction)
                                .height(4.dp)
                                .clip(CircleShape)
                                .background(scheme.onSurface.copy(alpha = 0.72f))
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(widthFraction * 0.65f)
                                .height(3.dp)
                                .clip(CircleShape)
                                .background(scheme.onSurfaceVariant.copy(alpha = 0.3f))
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MiniSettingsPage(
    scheme: ColorScheme,
    cardColor: Color,
    isGlass: Boolean,
    filledIcons: Boolean
) {
    val cardBorderMod = if (isGlass) {
        Modifier.border(
            AgclioDesign.borders.hairline,
            scheme.outlineVariant.copy(alpha = 0.4f),
            RoundedCornerShape(10.dp)
        )
    } else {
        Modifier
    }
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(cardColor)
                .then(cardBorderMod)
                .padding(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            MiniSettingsRowItem(
                icon = DsRoundedIcons.Appearance,
                tone = SettingsGlyphTone.SETTINGS,
                filled = filledIcons,
                scheme = scheme,
                widthFraction = 0.68f,
                showToggle = true
            )
            MiniSettingsRowItem(
                icon = DsRoundedIcons.Network,
                tone = SettingsGlyphTone.CONNECTION,
                filled = filledIcons,
                scheme = scheme,
                widthFraction = 0.56f,
                showToggle = false
            )
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(cardColor)
                .then(cardBorderMod)
                .padding(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            MiniSettingsRowItem(
                icon = DsRoundedIcons.Memory,
                tone = SettingsGlyphTone.DATA,
                filled = filledIcons,
                scheme = scheme,
                widthFraction = 0.62f,
                showToggle = false
            )
            MiniSettingsRowItem(
                icon = DsRoundedIcons.Security,
                tone = SettingsGlyphTone.SYSTEM,
                filled = filledIcons,
                scheme = scheme,
                widthFraction = 0.5f,
                showToggle = false
            )
        }
    }
}

@Composable
private fun MiniSettingsRowItem(
    icon: ImageVector,
    tone: SettingsGlyphTone,
    filled: Boolean,
    scheme: ColorScheme,
    widthFraction: Float,
    showToggle: Boolean
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        MiniGlyphBadge(
            icon = icon,
            tone = tone,
            filled = filled,
            fallbackTint = scheme.onSurface
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(widthFraction)
                .height(4.dp)
                .clip(CircleShape)
                .background(scheme.onSurface.copy(alpha = 0.68f))
        )
        if (showToggle) {
            Box(
                modifier = Modifier
                    .width(18.dp)
                    .height(10.dp)
                    .clip(CircleShape)
                    .background(scheme.primary)
                    .padding(2.dp),
                contentAlignment = Alignment.CenterEnd
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(dsReadableForeground(scheme.primary, scheme.onPrimary))
                )
            }
        } else {
            Spacer(Modifier.width(4.dp))
        }
    }
}

@Composable
private fun MiniGlyphBadge(
    icon: ImageVector,
    tone: SettingsGlyphTone,
    filled: Boolean,
    fallbackTint: Color
) {
    if (filled) {
        val fill = LocalSettingsGlyphPalette.current.of(tone)
        Box(
            modifier = Modifier
                .size(16.dp)
                .clip(RoundedCornerShape(5.dp))
                .background(fill.container),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = fill.content,
                modifier = Modifier.size(10.dp)
            )
        }
    } else {
        Box(
            modifier = Modifier.size(16.dp),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = fallbackTint,
                modifier = Modifier.size(11.dp)
            )
        }
    }
}

@Composable
private fun MiniBottomTabBar(
    scheme: ColorScheme,
    chromeBg: Color,
    isGlass: Boolean,
    selectedTab: AppearancePreviewTab,
    onSelectTab: (AppearancePreviewTab) -> Unit
) {
    val tabs = listOf(
        Triple(AppearancePreviewTab.CHAT, DsRoundedIcons.Chat, stringResource(R.string.prism_preview_tab_chat)),
        Triple(AppearancePreviewTab.WORKSPACE, DsRoundedIcons.Folder, stringResource(R.string.prism_preview_tab_workspace)),
        Triple(AppearancePreviewTab.SETTINGS, DsRoundedIcons.Settings, stringResource(R.string.prism_preview_tab_settings))
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(CircleShape)
            .background(chromeBg)
            .then(
                if (isGlass) {
                    Modifier.border(
                        AgclioDesign.borders.hairline,
                        scheme.outlineVariant.copy(alpha = 0.5f),
                        CircleShape
                    )
                } else {
                    Modifier
                }
            )
            .padding(2.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        tabs.forEach { (tab, icon, label) ->
            val active = tab == selectedTab
            val pillBg = if (active) scheme.primaryContainer else Color.Transparent
            val tint = if (active) scheme.onPrimaryContainer else scheme.onSurfaceVariant
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clip(CircleShape)
                    .background(pillBg)
                    .clickable { onSelectTab(tab) }
                    .padding(vertical = 3.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(1.dp)
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = label,
                    tint = tint,
                    modifier = Modifier.size(10.dp)
                )
                Text(
                    text = label,
                    fontSize = 6.5.sp,
                    lineHeight = 8.sp,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                    color = tint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}
