package ai.antigem.ui.components

import androidx.compose.foundation.layout.size
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.decode.SvgDecoder
import coil.request.ImageRequest
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ModelFamily

/**
 * Visual rendering tone for [BrandLogo]:
 * - [AdaptiveMonochrome]: theme-adaptive monochrome glyph (default for lists & dense action bars).
 * - [BrandColor]: authentic multi-color brand SVG when available; monochrome brands stay theme-adaptive
 *   without inventing arbitrary accent colors.
 */
enum class BrandLogoTone {
    AdaptiveMonochrome,
    BrandColor
}

/**
 * Unified transparent SVG brand mark renderer backed by bundled assets and Coil's [SvgDecoder].
 *
 * When [spec] is `null` (unknown brand), renders nothing so callers display the plain brand name
 * without decorative initial-letter badges or containers.
 */
@Composable
fun BrandLogo(
    spec: BrandMarkSpec?,
    modifier: Modifier = Modifier,
    size: Dp = 18.dp,
    tone: BrandLogoTone = BrandLogoTone.AdaptiveMonochrome,
    tint: Color? = null,
    contentDescription: String? = null
) {
    if (spec == null) return

    val context = LocalContext.current
    val preferColor = tone == BrandLogoTone.BrandColor && tint == null
    val uri = spec.assetUri(preferBrandColor = preferColor)
    val useColorArt = spec.usesColorArtwork(preferBrandColor = preferColor)
    val resolvedTint = tint ?: LocalContentColor.current

    val request = remember(context, uri) {
        ImageRequest.Builder(context)
            .data(uri)
            .decoderFactory(SvgDecoder.Factory())
            .memoryCacheKey("brand_mark:$uri")
            .crossfade(false)
            .build()
    }

    AsyncImage(
        model = request,
        contentDescription = contentDescription,
        contentScale = ContentScale.Fit,
        colorFilter = if (useColorArt) null else ColorFilter.tint(resolvedTint),
        modifier = modifier.size(size)
    )
}

@Composable
fun AgentBrandLogo(
    agent: AgentKind,
    modifier: Modifier = Modifier,
    size: Dp = 18.dp,
    tone: BrandLogoTone = BrandLogoTone.AdaptiveMonochrome,
    tint: Color? = null,
    contentDescription: String? = null
) {
    BrandLogo(
        spec = BrandMarks.forAgent(agent),
        modifier = modifier,
        size = size,
        tone = tone,
        tint = tint,
        contentDescription = contentDescription
    )
}

@Composable
fun ModelBrandLogo(
    modelId: String,
    displayName: String = "",
    family: ModelFamily? = null,
    modifier: Modifier = Modifier,
    size: Dp = 18.dp,
    tone: BrandLogoTone = BrandLogoTone.AdaptiveMonochrome,
    tint: Color? = null,
    contentDescription: String? = null
) {
    BrandLogo(
        spec = remember(modelId, displayName, family) {
            BrandMarks.forModel(modelId = modelId, displayName = displayName, family = family)
        },
        modifier = modifier,
        size = size,
        tone = tone,
        tint = tint,
        contentDescription = contentDescription
    )
}

@Composable
fun ProviderBrandLogo(
    providerId: String,
    providerName: String = "",
    modifier: Modifier = Modifier,
    size: Dp = 18.dp,
    tone: BrandLogoTone = BrandLogoTone.AdaptiveMonochrome,
    tint: Color? = null,
    contentDescription: String? = null
) {
    BrandLogo(
        spec = remember(providerId, providerName) {
            BrandMarks.forProvider(providerId = providerId, providerName = providerName)
        },
        modifier = modifier,
        size = size,
        tone = tone,
        tint = tint,
        contentDescription = contentDescription
    )
}
