package com.agclio.ui.designsystem

import com.agclio.theme.AgclioDesign
import com.agclio.ui.components.bouncyVerticalScroll
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role

/**
 * Unified scrollable container for secondary settings pages with overlay-header top inset
 * and consistent horizontal/section rhythm.
 */
@Composable
fun DsSettingsSubPage(
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState(),
    horizontalPadding: Dp = AgclioDesign.spacing.screenHorizontal,
    sectionSpacing: Dp = AgclioDesign.spacing.xl,
    bottomPadding: Dp = AgclioDesign.spacing.xxl,
    content: @Composable ColumnScope.() -> Unit
) {
    DsSpacedColumn(
        modifier = modifier
            .fillMaxSize()
            .bouncyVerticalScroll(scrollState)
            .navigationBarsPadding()
            .padding(
                top = LocalPageHeaderHeight.current + AgclioDesign.spacing.sm,
                bottom = bottomPadding,
                start = horizontalPadding,
                end = horizontalPadding
            ),
        verticalSpacing = sectionSpacing,
        content = content
    )
}

/** Single visual option row inside [DsPreviewChoiceGroup]. */
@Immutable
data class DsPreviewChoice<T>(
    val value: T,
    val label: String,
    val subtitle: String? = null,
    val preview: @Composable () -> Unit
)

/**
 * Grouped single-choice list with a leading visual preview thumbnail and trailing checkmark.
 */
@Composable
fun <T> DsPreviewChoiceGroup(
    title: String,
    choices: List<DsPreviewChoice<T>>,
    selected: T,
    onSelect: (T) -> Unit,
    cardBg: Color,
    modifier: Modifier = Modifier,
    action: (@Composable () -> Unit)? = null
) {
    if (choices.isEmpty()) return
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
    ) {
        DsSectionHeader(title = title, trailingAction = action)
        DsSettingsGroup(
            count = choices.size,
            modifier = Modifier.selectableGroup(),
            containerColor = cardBg,
            dividerStartIndent = 74.dp
        ) { index ->
            val choice = choices[index]
            val isSelected = choice.value == selected
            DsSettingsRow(
                title = choice.label,
                modifier = Modifier.semantics {
                    role = Role.RadioButton
                    this.selected = isSelected
                },
                subtitle = choice.subtitle,
                subtitleMaxLines = 1,
                leading = choice.preview,
                trailing = {
                    if (isSelected) {
                        Icon(
                            imageVector = Icons.Rounded.Check,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp)
                        )
                    } else {
                        Spacer(Modifier.size(20.dp))
                    }
                },
                showChevron = false,
                onClick = { onSelect(choice.value) }
            )
        }
    }
}

/**
 * Compact 44dp × 30dp mini phone screen thumbnail with optional split light/dark preview
 * (for "Follow System" mode) and subtle glass highlight pill when [glassStyle] is true.
 */
@Composable
fun DsMiniScreenThumb(
    surfaceColor: Color,
    cardColor: Color,
    accentColor: Color,
    modifier: Modifier = Modifier,
    glassStyle: Boolean = false,
    splitDarkSurface: Color? = null,
    splitDarkCard: Color? = null,
    splitDarkAccent: Color? = null,
    deepChroma: Boolean = false
) {
    val thumbShape = RoundedCornerShape(9.dp)
    val borderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)

    Box(
        modifier = modifier
            .size(width = 44.dp, height = 30.dp)
            .clip(thumbShape)
            .then(
                if (deepChroma && splitDarkSurface == null) {
                    Modifier.dsDeepChromaSurfaceBackdrop()
                } else {
                    Modifier.background(surfaceColor)
                }
            )
            .border(AgclioDesign.borders.hairline, borderColor, thumbShape)
    ) {
        if (splitDarkSurface != null) {
            Row(modifier = Modifier.fillMaxSize()) {
                MiniThumbHalf(
                    surfaceColor = surfaceColor,
                    cardColor = cardColor,
                    accentColor = accentColor,
                    modifier = Modifier.weight(1f).fillMaxHeight()
                )
                MiniThumbHalf(
                    surfaceColor = splitDarkSurface,
                    cardColor = splitDarkCard ?: cardColor,
                    accentColor = splitDarkAccent ?: accentColor,
                    modifier = Modifier.weight(1f).fillMaxHeight()
                )
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(4.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Box(
                    modifier = Modifier
                        .width(14.dp)
                        .height(3.dp)
                        .clip(CircleShape)
                        .background(accentColor)
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .clip(RoundedCornerShape(4.dp))
                        .background(cardColor)
                        .padding(horizontal = 4.dp, vertical = 3.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .width(18.dp)
                            .height(2.5.dp)
                            .clip(CircleShape)
                            .background(accentColor.copy(alpha = 0.35f))
                    )
                }
            }
        }

        if (glassStyle) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                cardColor.copy(alpha = 0.30f),
                                surfaceColor.copy(alpha = 0f)
                            )
                        )
                    )
            )
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 3.dp)
                    .width(24.dp)
                    .height(6.dp)
                    .clip(CircleShape)
                    .background(cardColor.copy(alpha = 0.72f))
                    .border(
                        width = AgclioDesign.borders.hairline,
                        color = accentColor.copy(alpha = 0.45f),
                        shape = CircleShape
                    )
            )
        }
    }
}

@Composable
private fun MiniThumbHalf(
    surfaceColor: Color,
    cardColor: Color,
    accentColor: Color,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .background(surfaceColor)
            .padding(horizontal = 3.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Box(
            modifier = Modifier
                .width(8.dp)
                .height(3.dp)
                .clip(CircleShape)
                .background(accentColor)
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(RoundedCornerShape(3.dp))
                .background(cardColor)
        )
    }
}
