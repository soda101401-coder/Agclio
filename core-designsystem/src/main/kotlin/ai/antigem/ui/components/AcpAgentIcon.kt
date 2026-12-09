package ai.antigem.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.decode.SvgDecoder
import coil.request.ImageRequest
import kotlin.math.abs

/**
 * Colorful icon badge for ACP agents shared across settings, top bar, menus, and history drawer:
 * 1. Uses authentic full-color bundled [BrandMarks] artwork when available (e.g. Claude, Gemini, Codex, Qwen, DeepSeek).
 * 2. Otherwise loads the official ACP Registry monochrome SVG via Coil [SvgDecoder] and renders it
 *    in a curated vibrant brand color on a soft tinted rounded container.
 * 3. Falls back cleanly to a colorful initial glyph when offline or icon URL is absent.
 */
@Composable
fun AcpAgentIcon(
    registryId: String?,
    name: String,
    iconUrl: String? = null,
    modifier: Modifier = Modifier,
    containerSize: Dp = 36.dp,
    iconSize: Dp = 20.dp,
    showContainer: Boolean = true,
) {
    val key = (registryId?.takeIf { it.isNotBlank() } ?: name).trim()
    val brandSpec = remember(key, name) {
        BrandMarks.forProvider(key, name) ?: BrandMarks.forModel(key, name)
    }
    val accent = remember(key, name) { acpBrandAccentColor(key, name) }
    val cornerRadius = remember(containerSize) { (containerSize.value * 0.28f).coerceIn(5f, 12f).dp }
    val shape = RoundedCornerShape(cornerRadius)

    val boxModifier = if (showContainer) {
        modifier
            .size(containerSize)
            .clip(shape)
            .background(accent.copy(alpha = 0.13f))
    } else {
        modifier.size(containerSize)
    }

    Box(
        modifier = boxModifier,
        contentAlignment = Alignment.Center,
    ) {
        if (brandSpec != null && brandSpec.usesColorArtwork(preferBrandColor = true)) {
            BrandLogo(
                spec = brandSpec,
                size = iconSize,
                tone = BrandLogoTone.BrandColor,
                contentDescription = name,
            )
        } else if (!iconUrl.isNullOrBlank()) {
            val context = LocalContext.current
            var failed by remember(iconUrl) { mutableStateOf(false) }
            if (failed) {
                AcpMonogramGlyph(name = name, accent = accent, iconSize = iconSize)
            } else {
                val request = remember(context, iconUrl) {
                    ImageRequest.Builder(context)
                        .data(iconUrl)
                        .decoderFactory(SvgDecoder.Factory())
                        .memoryCacheKey("acp_icon:$iconUrl")
                        .crossfade(false)
                        .build()
                }
                AsyncImage(
                    model = request,
                    contentDescription = name,
                    contentScale = ContentScale.Fit,
                    colorFilter = ColorFilter.tint(accent),
                    onError = { failed = true },
                    modifier = Modifier.size(iconSize),
                )
            }
        } else if (brandSpec != null) {
            BrandLogo(
                spec = brandSpec,
                size = iconSize,
                tone = BrandLogoTone.AdaptiveMonochrome,
                tint = accent,
                contentDescription = name,
            )
        } else {
            AcpMonogramGlyph(name = name, accent = accent, iconSize = iconSize)
        }
    }
}

@Composable
private fun AcpMonogramGlyph(name: String, accent: Color, iconSize: Dp) {
    val glyph = remember(name) {
        name.trim().firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "A"
    }
    val fontSize = remember(iconSize) { (iconSize.value * 0.72f).coerceIn(10f, 18f).sp }
    Text(
        text = glyph,
        color = accent,
        fontSize = fontSize,
        fontWeight = FontWeight.SemiBold,
    )
}

private val CURATED_ACP_COLORS = listOf(
    Color(0xFF2563EB), // Royal Blue
    Color(0xFF10B981), // Emerald
    Color(0xFFF97316), // Vivid Orange
    Color(0xFF8B5CF6), // Violet
    Color(0xFF06B6D4), // Cyan
    Color(0xFFEC4899), // Rose Pink
    Color(0xFFF59E0B), // Amber
    Color(0xFF14B8A6), // Teal
    Color(0xFF6366F1), // Indigo
    Color(0xFFEF4444), // Coral Red
)

private fun acpBrandAccentColor(id: String, name: String): Color {
    val norm = "${id.lowercase()} ${name.lowercase()}"
    return when {
        "claude" in norm || "anthropic" in norm -> Color(0xFFD97757)
        "codex" in norm || "openai" in norm -> Color(0xFF10A37F)
        "gemini" in norm || "antigravity" in norm || "google" in norm -> Color(0xFF4285F4)
        "cursor" in norm -> Color(0xFF2563EB)
        "copilot" in norm || "github" in norm -> Color(0xFF6E40C9)
        "deepseek" in norm || "dsh" in norm -> Color(0xFF4D6BFE)
        "qwen" in norm -> Color(0xFF615CED)
        "kimi" in norm || "moonshot" in norm -> Color(0xFF0EA5E9)
        "glm" in norm || "zhipu" in norm -> Color(0xFF3B82F6)
        "minimax" in norm -> Color(0xFFE11D48)
        "mistral" in norm -> Color(0xFFF97316)
        "grok" in norm || "xai" in norm -> Color(0xFF3B82F6)
        "cline" in norm -> Color(0xFF10B981)
        "amp" in norm -> Color(0xFFF59E0B)
        "goose" in norm -> Color(0xFFEA580C)
        "droid" in norm || "factory" in norm -> Color(0xFF8B5CF6)
        "devin" in norm -> Color(0xFF06B6D4)
        "kiro" in norm -> Color(0xFF7C3AED)
        "auggie" in norm || "augment" in norm -> Color(0xFFEC4899)
        "bob" in norm || "ibm" in norm -> Color(0xFF0F62FE)
        "cortex" in norm || "snowflake" in norm -> Color(0xFF29B5E8)
        "codebuddy" in norm || "tencent" in norm -> Color(0xFF0052D9)
        "opencode" in norm -> Color(0xFF14B8A6)
        "kilocode" in norm -> Color(0xFFEF4444)
        "autohand" in norm -> Color(0xFF0D9488)
        "pi" in norm -> Color(0xFF6366F1)
        "muse" in norm || "meta" in norm -> Color(0xFF0668E1)
        else -> {
            val hash = abs(norm.hashCode())
            CURATED_ACP_COLORS[hash % CURATED_ACP_COLORS.size]
        }
    }
}
