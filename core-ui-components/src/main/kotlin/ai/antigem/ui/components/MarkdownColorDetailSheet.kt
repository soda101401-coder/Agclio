package ai.antigem.ui.components

import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsMetricTileData
import ai.antigem.ui.designsystem.DsMetricTileRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.dsGroupedCardColor
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource

internal data class ColorDetailSelection(
    val rawLabel: String,
    val color: Color,
)

internal val LocalColorDetailOpener = compositionLocalOf<((ColorDetailSelection) -> Unit)?> { null }

@Composable
internal fun ColorDetailSheetHost(content: @Composable () -> Unit) {
    if (LocalColorDetailOpener.current != null) {
        content()
        return
    }
    var activeColorDetail by remember { mutableStateOf<ColorDetailSelection?>(null) }
    CompositionLocalProvider(LocalColorDetailOpener provides { activeColorDetail = it }) {
        content()
    }
    activeColorDetail?.let { selection ->
        ColorDetailBottomSheet(
            selection = selection,
            onDismiss = { activeColorDetail = null },
        )
    }
}

internal fun formatColorHex(color: Color): String {
    val argb = color.toArgb()
    val a = (argb ushr 24) and 0xFF
    val r = (argb ushr 16) and 0xFF
    val g = (argb ushr 8) and 0xFF
    val b = argb and 0xFF
    return if (a < 0xFF) {
        String.format(Locale.US, "#%02X%02X%02X%02X", a, r, g, b)
    } else {
        String.format(Locale.US, "#%02X%02X%02X", r, g, b)
    }
}

internal fun formatColorRgb(color: Color): String {
    val argb = color.toArgb()
    val a = (argb ushr 24) and 0xFF
    val r = (argb ushr 16) and 0xFF
    val g = (argb ushr 8) and 0xFF
    val b = argb and 0xFF
    return if (a < 0xFF) {
        val alphaPct = ((a / 255.0) * 100.0).roundToInt() / 100.0
        String.format(Locale.US, "rgba(%d, %d, %d, %.2f)", r, g, b, alphaPct)
    } else {
        String.format(Locale.US, "rgb(%d, %d, %d)", r, g, b)
    }
}

internal fun formatColorHsl(color: Color): String {
    val argb = color.toArgb()
    val r = ((argb ushr 16) and 0xFF) / 255.0
    val g = ((argb ushr 8) and 0xFF) / 255.0
    val b = (argb and 0xFF) / 255.0
    val maxC = max(r, max(g, b))
    val minC = min(r, min(g, b))
    val l = (maxC + minC) / 2.0
    var h = 0.0
    var s = 0.0
    if (maxC != minC) {
        val d = maxC - minC
        s = if (l > 0.5) d / (2.0 - maxC - minC) else d / (maxC + minC)
        h = when (maxC) {
            r -> (g - b) / d + (if (g < b) 6.0 else 0.0)
            g -> (b - r) / d + 2.0
            else -> (r - g) / d + 4.0
        }
        h /= 6.0
    }
    return String.format(
        Locale.US,
        "hsl(%d, %d%%, %d%%)",
        (h * 360.0).roundToInt(),
        (s * 100.0).roundToInt(),
        (l * 100.0).roundToInt(),
    )
}

private fun relativeLuminance(color: Color): Double {
    val argb = color.toArgb()
    fun linear(channel: Int): Double {
        val s = channel / 255.0
        return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
    }
    val r = linear((argb ushr 16) and 0xFF)
    val g = linear((argb ushr 8) and 0xFF)
    val b = linear(argb and 0xFF)
    return 0.2126 * r + 0.7152 * g + 0.0722 * b
}

internal fun colorContrastRatio(fg: Color, bg: Color): Double {
    val l1 = relativeLuminance(fg)
    val l2 = relativeLuminance(bg)
    val hi = max(l1, l2)
    val lo = min(l1, l2)
    return (hi + 0.05) / (lo + 0.05)
}

internal fun contrastGradeLabel(ratio: Double, lowContrastLabel: String = "Low contrast"): String = when {
    ratio >= 7.0 -> "AAA"
    ratio >= 4.5 -> "AA"
    else -> lowContrastLabel
}

internal fun estimateColorPillWidthSp(label: String, density: Density?): Float {
    val fontScale = (density?.fontScale ?: 1f).coerceIn(0.85f, 1.5f)
    return (label.length * 7.5f + 30f / fontScale).coerceIn(58f, 220f)
}

internal fun appendColorSwatchPill(
    builder: AnnotatedString.Builder,
    codeContent: String,
    parsedColor: Color,
    isDark: Boolean,
    muted: Boolean,
    density: Density?,
    inlineContentMap: MutableMap<String, InlineTextContent>,
) {
    val label = codeContent.trim()
    if (label.isEmpty()) return
    val pillId = "color_swatch_${inlineContentMap.size}"
    val widthSp = estimateColorPillWidthSp(label, density)
    builder.appendInlineContent(pillId, alternateText = label)
    inlineContentMap[pillId] = InlineTextContent(
        placeholder = Placeholder(
            width = widthSp.sp,
            height = 21.sp,
            placeholderVerticalAlign = PlaceholderVerticalAlign.TextCenter,
        )
    ) {
        val openDetail = LocalColorDetailOpener.current
        val scheme = MaterialTheme.colorScheme
        val pillShape = RoundedCornerShape(50)
        val bg = scheme.onSurface.copy(alpha = if (isDark) 0.085f else 0.055f)
        val fg = if (muted) scheme.onSurface.copy(alpha = 0.72f) else scheme.onSurface
        val ringColor = if (isDark) Color.White.copy(alpha = 0.36f) else Color.Black.copy(alpha = 0.22f)
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) {
            Row(
                modifier = Modifier
                    .clip(pillShape)
                    .background(bg)
                    .then(
                        if (openDetail != null) {
                            Modifier.clickable(role = Role.Button) {
                                openDetail(ColorDetailSelection(rawLabel = label, color = parsedColor))
                            }
                        } else {
                            Modifier
                        }
                    )
                    .padding(start = 5.dp, end = 7.dp, top = 2.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(11.dp)
                        .clip(CircleShape)
                        .background(parsedColor)
                        .border(AgclioDesign.borders.hairline, ringColor, CircleShape)
                )
                Text(
                    text = label,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Medium,
                    fontSize = 12.sp,
                    lineHeight = 14.sp,
                    color = fg,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
internal fun ColorDetailBottomSheet(
    selection: ColorDetailSelection,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val hex = formatColorHex(selection.color)
    val rgb = formatColorRgb(selection.color)
    val hsl = formatColorHsl(selection.color)
    val whiteRatio = colorContrastRatio(selection.color, Color.White)
    val darkRatio = colorContrastRatio(selection.color, Color(0xFF141416))

    fun copyValue(label: String, value: String) {
        copyPlainTextToClipboard(context, label, value, context.getString(R.string.markdown_color_copied, value), ChatToastType.INFO)
    }

    DsBottomSheet(
        onDismiss = onDismiss,
        title = hex,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
                .padding(bottom = AgclioDesign.spacing.xl),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            DsGroupedCard(contentPadding = PaddingValues(12.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(92.dp)
                        .clip(RoundedCornerShape(14.dp)),
                ) {
                    ColorContrastPreviewHalf(
                        swatchColor = selection.color,
                        backdropColor = Color.White,
                        captionColor = Color(0xFF5A5B63),
                        caption = stringResource(R.string.markdown_color_light_bg_preview),
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                    )
                    ColorContrastPreviewHalf(
                        swatchColor = selection.color,
                        backdropColor = Color(0xFF141416),
                        captionColor = Color(0xFF9B9CA6),
                        caption = stringResource(R.string.markdown_color_dark_bg_preview),
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                    )
                }
            }

            DsGroupedCard {
                ColorValueCopyRow(label = "HEX", value = hex, accent = scheme.primary) {
                    copyValue("HEX", hex)
                }
                DsInsetDivider(startIndent = 16.dp)
                ColorValueCopyRow(label = "RGB", value = rgb, accent = scheme.primary) {
                    copyValue("RGB", rgb)
                }
                DsInsetDivider(startIndent = 16.dp)
                ColorValueCopyRow(label = "HSL", value = hsl, accent = scheme.primary) {
                    copyValue("HSL", hsl)
                }
            }

            val lowContrastLabel = stringResource(R.string.markdown_color_low_contrast)
            DsMetricTileRow(
                items = listOf(
                    DsMetricTileData(
                        label = stringResource(R.string.markdown_color_contrast_on_light),
                        value = String.format(Locale.US, "%.2f:1", whiteRatio),
                        caption = contrastGradeLabel(whiteRatio, lowContrastLabel),
                        tone = if (whiteRatio >= 4.5) DsStatusTone.SUCCESS else DsStatusTone.NEUTRAL,
                    ),
                    DsMetricTileData(
                        label = stringResource(R.string.markdown_color_contrast_on_dark),
                        value = String.format(Locale.US, "%.2f:1", darkRatio),
                        caption = contrastGradeLabel(darkRatio, lowContrastLabel),
                        tone = if (darkRatio >= 4.5) DsStatusTone.SUCCESS else DsStatusTone.NEUTRAL,
                    ),
                ),
                containerColor = dsGroupedCardColor(),
            )
        }
    }
}

@Composable
private fun ColorContrastPreviewHalf(
    swatchColor: Color,
    backdropColor: Color,
    captionColor: Color,
    caption: String,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.background(backdropColor),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically),
    ) {
        Box(
            modifier = Modifier
                .size(width = 68.dp, height = 40.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(swatchColor)
                .border(
                    AgclioDesign.borders.hairline,
                    Color.Gray.copy(alpha = if (isAppInDarkTheme()) 0.34f else 0.24f),
                    RoundedCornerShape(12.dp),
                )
        )
        Text(
            text = caption,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            color = captionColor,
            maxLines = 1,
        )
    }
}

@Composable
private fun ColorValueCopyRow(
    label: String,
    value: String,
    accent: Color,
    onCopy: () -> Unit,
) {
    DsSettingsRow(
        title = label,
        trailing = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = value,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Icon(
                    imageVector = DsRoundedIcons.Copy,
                    contentDescription = stringResource(R.string.copy_text),
                    tint = accent,
                    modifier = Modifier.size(16.dp),
                )
            }
        },
        onClick = onCopy,
    )
}
