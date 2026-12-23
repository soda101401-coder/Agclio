package ai.antigem.ui.agents

import ai.antigem.theme.AgclioDesign
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import java.security.MessageDigest

/**
 * Circular user account avatar with automatic fallback chain:
 * 1. Explicit OAuth / JWT `picture` / `profilePictureUrl` when available (`http`/`https`).
 * 2. Gravatar by SHA-256 of normalized email with `d=404` so non-existent Gravatars cleanly
 *    fall back without ever showing a generic silhouette or broken icon.
 * 3. Deterministic warm-tinted monogram circle derived from email/name.
 *
 * Optionally renders a small signed-in status dot at bottom-right when [showVerifiedBadge] is true.
 */
@Composable
fun AccountAvatar(
    avatarUrl: String? = null,
    email: String = "",
    displayName: String = "",
    size: Dp = 38.dp,
    showVerifiedBadge: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val resolvedUrl = remember(avatarUrl, email) {
        val explicit = avatarUrl?.trim().orEmpty()
        when {
            explicit.startsWith("https://", ignoreCase = true) ||
                explicit.startsWith("http://", ignoreCase = true) -> explicit
            email.contains("@") -> gravatarUrl(email)
            else -> null
        }
    }

    var imageLoaded by remember(resolvedUrl) { mutableStateOf(false) }
    var imageFailed by remember(resolvedUrl) { mutableStateOf(false) }

    val seed = email.trim().lowercase().ifBlank { displayName.trim().lowercase() }
    val tintColor = remember(seed) { deterministicAvatarTint(seed) }
    val initial = remember(displayName, email) {
        displayName.trim().firstOrNull()?.uppercaseChar()?.toString()
            ?: email.trim().firstOrNull()?.uppercaseChar()?.toString()
            ?: "?"
    }

    Box(modifier = modifier.size(size)) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clip(CircleShape)
                .background(tintColor.copy(alpha = 0.18f)),
            contentAlignment = Alignment.Center,
        ) {
            if (!imageLoaded) {
                Text(
                    text = initial,
                    style = AgclioDesign.typography.rowTitle.copy(
                        fontSize = (size.value * 0.42f).coerceIn(12f, 18f).sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = tintColor,
                )
            }
            if (resolvedUrl != null && !imageFailed) {
                AsyncImage(
                    model = ImageRequest.Builder(context)
                        .data(resolvedUrl)
                        .crossfade(true)
                        .build(),
                    contentDescription = displayName.ifBlank { email }.ifBlank { "Account avatar" },
                    contentScale = ContentScale.Crop,
                    onSuccess = { imageLoaded = true },
                    onError = {
                        imageLoaded = false
                        imageFailed = true
                    },
                    modifier = Modifier.fillMaxSize().clip(CircleShape),
                )
            }
        }

        if (showVerifiedBadge) {
            val badgeSize = (size * 0.28f).coerceIn(9.dp, 12.dp)
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .size(badgeSize)
                    .clip(CircleShape)
                    .background(Color(0xFF22C55E))
                    .border(1.5.dp, MaterialTheme.colorScheme.surface, CircleShape),
            )
        }
    }
}

private fun gravatarUrl(email: String): String? {
    val normalized = email.trim().lowercase()
    if (!normalized.contains("@")) return null
    val digest = runCatching {
        MessageDigest.getInstance("SHA-256")
            .digest(normalized.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }.getOrNull() ?: return null
    return "https://www.gravatar.com/avatar/$digest?s=160&d=404"
}

private val AvatarPalette = listOf(
    Color(0xFF2563EB),
    Color(0xFF0D9488),
    Color(0xFF7C3AED),
    Color(0xFFD97706),
    Color(0xFF059669),
    Color(0xFFDB2777),
    Color(0xFF4F46E5),
    Color(0xFFEA580C),
)

private fun deterministicAvatarTint(seed: String): Color {
    if (seed.isBlank()) return AvatarPalette.first()
    val idx = (seed.hashCode().toLong() and 0x7fffffffL) % AvatarPalette.size
    return AvatarPalette[idx.toInt()]
}
