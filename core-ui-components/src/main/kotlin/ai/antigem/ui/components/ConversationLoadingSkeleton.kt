package ai.antigem.ui.components

import ai.antigem.ui.designsystem.DsRoundedIcons


import androidx.compose.material.icons.filled.PlayArrow
import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import ai.antigem.ui.designsystem.DsSkeletonLine
import ai.antigem.ui.designsystem.dsSkeletonBrush
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.BorderStroke
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Login
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun DrawerEngineWarmingUpView(
    modifier: Modifier = Modifier
) {
    ai.antigem.ui.designsystem.DsEmptyState(
        icon = DsRoundedIcons.Agent,
        title = stringResource(R.string.conversation_loading_skeleton_waking_up_antigravity),
        subtitle = stringResource(R.string.conversation_loading_skeleton_your_chats_will_appear_as_soon_as),
        modifier = modifier
    )
}

@Composable
fun shimmerBrush(): Brush = dsSkeletonBrush()

@Composable
fun ConversationLoadingSkeleton(
    modifier: Modifier = Modifier
) {
    val brush = dsSkeletonBrush()

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        // User message bubble skeleton (aligned to end)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End
        ) {
            Box(
                modifier = Modifier
                    .width(200.dp)
                    .height(44.dp)
                    .clip(RoundedCornerShape(topStart = 16.dp, topEnd = 4.dp, bottomStart = 16.dp, bottomEnd = 16.dp))
                    .background(brush)
            )
        }

        // Assistant response skeleton (aligned to start)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Start
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth(0.88f)
                    .clip(RoundedCornerShape(topStart = 4.dp, topEnd = 16.dp, bottomStart = 16.dp, bottomEnd = 16.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Simulated thinking chip
                DsSkeletonLine(brush = brush, height = 20.dp, modifier = Modifier.width(110.dp))

                // Simulated text lines
                DsSkeletonLine(brush = brush, height = 13.dp, modifier = Modifier.fillMaxWidth(0.95f))
                DsSkeletonLine(brush = brush, height = 13.dp, modifier = Modifier.fillMaxWidth(0.82f))
                DsSkeletonLine(brush = brush, height = 13.dp, modifier = Modifier.fillMaxWidth(0.58f))
            }
        }

        // Second user message bubble skeleton
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End
        ) {
            Box(
                modifier = Modifier
                    .width(160.dp)
                    .height(40.dp)
                    .clip(RoundedCornerShape(topStart = 16.dp, topEnd = 4.dp, bottomStart = 16.dp, bottomEnd = 16.dp))
                    .background(brush)
            )
        }

        // Second assistant response skeleton
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Start
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth(0.92f)
                    .clip(RoundedCornerShape(topStart = 4.dp, topEnd = 16.dp, bottomStart = 16.dp, bottomEnd = 16.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                DsSkeletonLine(brush = brush, height = 13.dp, modifier = Modifier.fillMaxWidth())
                DsSkeletonLine(brush = brush, height = 13.dp, modifier = Modifier.fillMaxWidth(0.88f))
                DsSkeletonLine(brush = brush, height = 13.dp, modifier = Modifier.fillMaxWidth(0.65f))
            }
        }
    }
}

@Composable
fun SidebarChatListSkeleton(
    modifier: Modifier = Modifier,
    itemCount: Int = 8
) {
    val brush = dsSkeletonBrush()
    val widths = listOf(0.78f, 0.60f, 0.88f, 0.52f, 0.70f, 0.82f, 0.65f, 0.75f)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        repeat(itemCount) { index ->
            val fraction = widths[index % widths.size]
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .padding(horizontal = 10.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Chat bubble icon placeholder
                DsSkeletonLine(brush = brush, height = 18.dp, modifier = Modifier.width(18.dp))

                Spacer(modifier = Modifier.width(10.dp))

                // Title and time row placeholder
                Row(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    DsSkeletonLine(
                        brush = brush,
                        height = 13.5.dp,
                        modifier = Modifier.weight(1f, fill = false).fillMaxWidth(fraction)
                    )

                    Spacer(modifier = Modifier.width(8.dp))

                    DsSkeletonLine(brush = brush, height = 11.dp, modifier = Modifier.width(22.dp))
                }

                Spacer(modifier = Modifier.width(8.dp))

                // Menu icon placeholder
                DsSkeletonLine(brush = brush, height = 16.dp, modifier = Modifier.width(16.dp))
            }
        }
    }
}

/**
 * Monochrome offline notification banner displayed when device has no network connection.
 */
@Composable
fun NewChatOfflinePromptCard(
    modifier: Modifier = Modifier
) {
    ai.antigem.ui.designsystem.DsHintBanner(
        text = "${stringResource(R.string.conversation_loading_skeleton_you_seem_to_be_offline)} · ${stringResource(R.string.conversation_loading_skeleton_no_internet_connection_detected_you_can_still)}",
        icon = DsRoundedIcons.Disconnected,
        modifier = modifier.padding(horizontal = 24.dp)
    )
}
