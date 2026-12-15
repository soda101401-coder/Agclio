package ai.antigem.ui.settings.marketplace

import ai.antigem.ui.designsystem.DsRoundedIcons
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.decode.SvgDecoder
import coil.request.ImageRequest

private data class PlazaBrandPalette(
    val start: Color,
    val end: Color,
    val icon: ImageVector,
)

private fun resolvePlazaBrandPalette(hint: String, fallbackKind: String): PlazaBrandPalette {
    val key = hint.lowercase()
    return when {
        "aliyun" in key || "bailian" in key || "阿里云" in key || "百炼" in key ->
            PlazaBrandPalette(Color(0xFFFF6A00), Color(0xFFFF9333), DsRoundedIcons.Cloud)
        "amap" in key || "高德" in key ->
            PlazaBrandPalette(Color(0xFF1677FF), Color(0xFF38BDF8), DsRoundedIcons.Network)
        "baidu" in key || "百度" in key ->
            PlazaBrandPalette(Color(0xFF2563EB), Color(0xFFEF4444), DsRoundedIcons.Network)
        "tencent" in key || "腾讯" in key ->
            PlazaBrandPalette(Color(0xFF0052D9), Color(0xFF00A870), DsRoundedIcons.Network)
        "zhipu" in key || "bigmodel" in key || "智谱" in key ->
            PlazaBrandPalette(Color(0xFF4F46E5), Color(0xFF7C3AED), DsRoundedIcons.Agent)
        "bocha" in key || "博查" in key || "metaso" in key || "秘塔" in key || "exa" in key || "tavily" in key ->
            PlazaBrandPalette(Color(0xFF0EA5E9), Color(0xFF3B82F6), DsRoundedIcons.Search)
        "context7" in key || "learn" in key || "docs" in key || "deepwiki" in key ->
            PlazaBrandPalette(Color(0xFF059669), Color(0xFF10B981), DsRoundedIcons.Skills)
        "cloudflare" in key ->
            PlazaBrandPalette(Color(0xFFF38020), Color(0xFFFBAE3C), DsRoundedIcons.Cloud)
        "aws" in key ->
            PlazaBrandPalette(Color(0xFFFF9900), Color(0xFFE67E22), DsRoundedIcons.Server)
        "microsoft" in key ->
            PlazaBrandPalette(Color(0xFF00A4EF), Color(0xFF0078D4), DsRoundedIcons.Grid)
        "github" in key || "gitmcp" in key ->
            PlazaBrandPalette(Color(0xFF24292F), Color(0xFF4B5563), DsRoundedIcons.Code)
        "huggingface" in key || "hugging" in key ->
            PlazaBrandPalette(Color(0xFFF59E0B), Color(0xFFFB923C), DsRoundedIcons.Agent)
        "notion" in key ->
            PlazaBrandPalette(Color(0xFF374151), Color(0xFF111827), DsRoundedIcons.Context)
        "linear" in key ->
            PlazaBrandPalette(Color(0xFF5E6AD2), Color(0xFF818CF8), DsRoundedIcons.Hub)
        "sentry" in key ->
            PlazaBrandPalette(Color(0xFF6C5FC7), Color(0xFF9333EA), DsRoundedIcons.Security)
        "supabase" in key ->
            PlazaBrandPalette(Color(0xFF10B981), Color(0xFF047857), DsRoundedIcons.Server)
        "stripe" in key ->
            PlazaBrandPalette(Color(0xFF635BFF), Color(0xFF8B5CF6), DsRoundedIcons.Wallet)
        "modelscope" in key || "魔搭" in key ->
            PlazaBrandPalette(Color(0xFF624AFF), Color(0xFFA855F7), DsRoundedIcons.Hub)
        "anthropic" in key || "claude" in key ->
            PlazaBrandPalette(Color(0xFFD97757), Color(0xFFC25E3E), DsRoundedIcons.Agent)
        "openai" in key || "codex" in key ->
            PlazaBrandPalette(Color(0xFF10A37F), Color(0xFF059669), DsRoundedIcons.Terminal)
        "vercel" in key ->
            PlazaBrandPalette(Color(0xFF18181B), Color(0xFF3F3F46), DsRoundedIcons.Code)
        "feishu" in key || "lark" in key || "飞书" in key ->
            PlazaBrandPalette(Color(0xFF00D6B9), Color(0xFF3370FF), DsRoundedIcons.Link)
        "wechat" in key || "微信" in key ->
            PlazaBrandPalette(Color(0xFF07C160), Color(0xFF10B981), DsRoundedIcons.Security)
        "opencode" in key || "npm" in key ->
            PlazaBrandPalette(Color(0xFFEC4899), Color(0xFF8B5CF6), DsRoundedIcons.Code)
        "trending" in key || "skills.sh" in key ->
            PlazaBrandPalette(Color(0xFFF43F5E), Color(0xFFFB923C), DsRoundedIcons.Skills)
        else -> when (fallbackKind) {
            "skills" -> PlazaBrandPalette(Color(0xFF3B82F6), Color(0xFF6366F1), DsRoundedIcons.Skills)
            "plugin" -> PlazaBrandPalette(Color(0xFF8B5CF6), Color(0xFFEC4899), DsRoundedIcons.Extensions)
            else -> PlazaBrandPalette(Color(0xFF0D9488), Color(0xFF14B8A6), DsRoundedIcons.Mcp)
        }
    }
}

/**
 * Colored brand or category icon tile for Shared Extensions plaza rows and detail sheets.
 * Renders [logoUrl] via Coil (including SVG) when available, falling back cleanly to a
 * gradient vector badge so every extension has a clear visual anchor.
 */
@Composable
internal fun PlazaBrandIcon(
    brandHint: String,
    fallbackKind: String,
    logoUrl: String? = null,
    size: Dp = 40.dp,
    modifier: Modifier = Modifier,
) {
    val palette = remember(brandHint, fallbackKind) { resolvePlazaBrandPalette(brandHint, fallbackKind) }
    val shape = RoundedCornerShape(12.dp)
    var remoteFailed by remember(logoUrl) { mutableStateOf(false) }

    Box(
        modifier = modifier
            .size(size)
            .clip(shape)
            .background(Brush.linearGradient(listOf(palette.start, palette.end))),
        contentAlignment = Alignment.Center
    ) {
        if (!logoUrl.isNullOrBlank() && !remoteFailed) {
            val context = LocalContext.current
            val request = remember(context, logoUrl) {
                ImageRequest.Builder(context)
                    .data(logoUrl)
                    .decoderFactory(SvgDecoder.Factory())
                    .crossfade(true)
                    .build()
            }
            AsyncImage(
                model = request,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                onError = { remoteFailed = true },
                modifier = Modifier.size(size)
            )
        } else {
            Icon(
                imageVector = palette.icon,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(size * 0.52f)
            )
        }
    }
}
