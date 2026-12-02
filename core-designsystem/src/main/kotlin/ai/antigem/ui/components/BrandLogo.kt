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
import ai.antigem.ui.designsystem.DsRoundedIcons

/** Approved contextual sizes for all brand identity marks. */
object BrandLogoSizes {
    val Capsule = 16.dp
    val Title = 18.dp
    val Menu = DsRoundedIcons.popoverSize
    val Settings = DsRoundedIcons.settingsSize
    val Detail = 32.dp
}

/**
 * Visual rendering tone for [BrandLogo]:
 * - [AdaptiveMonochrome]: explicit monochrome rendering for exceptional uses.
 * - [BrandColor]: default for all brand identity marks, using authentic color artwork when available.
 *   Monochrome-only marks use the readable foreground (including selection tint), never an invented color.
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
    size: Dp = BrandLogoSizes.Title,
    tone: BrandLogoTone = BrandLogoTone.BrandColor,
    tint: Color? = null,
    contentDescription: String? = null
) {
    if (spec == null) return

    val context = LocalContext.current
    // A selection tint supplies contrast for monochrome-only marks, not a recoloring of brand artwork.
    val preferColor = tone == BrandLogoTone.BrandColor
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
    size: Dp = BrandLogoSizes.Title,
    tone: BrandLogoTone = BrandLogoTone.BrandColor,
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
    size: Dp = BrandLogoSizes.Title,
    tone: BrandLogoTone = BrandLogoTone.BrandColor,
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
    size: Dp = BrandLogoSizes.Title,
    tone: BrandLogoTone = BrandLogoTone.BrandColor,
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

/** Linux distribution identity, rendered through the shared brand component. */
@Composable
fun LinuxDistroBrandLogo(
    distroId: String,
    modifier: Modifier = Modifier,
    size: Dp = BrandLogoSizes.Settings,
    contentDescription: String? = null
) {
    BrandLogo(
        spec = BrandMarks.forLinuxDistro(distroId),
        modifier = modifier,
        size = size,
        contentDescription = contentDescription
    )
}
