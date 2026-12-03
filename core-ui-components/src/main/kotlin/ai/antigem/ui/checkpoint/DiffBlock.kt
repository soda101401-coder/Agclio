package ai.antigem.ui.checkpoint

import ai.antigem.core.resources.R
import ai.antigem.theme.AppColors
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Read-only unified diff preview used by checkpoint and native agent changes. */
@Composable
fun DiffBlock(diff: String) {
    val lines = remember(diff) {
        diff.lines().dropWhile { !it.startsWith("@@") }.let { if (it.isEmpty()) diff.lines() else it }
    }
    val maxLines = 500
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(AppColors.codeBg)
            .horizontalScroll(rememberScrollState()).padding(vertical = 6.dp)
    ) {
        lines.take(maxLines).forEach { line ->
            val (bg, fg) = when {
                line.startsWith("+") -> AppColors.success.copy(alpha = 0.14f) to AppColors.success
                line.startsWith("-") -> AppColors.danger.copy(alpha = 0.14f) to AppColors.danger
                line.startsWith("@@") -> Color.Transparent to AppColors.info
                line.startsWith("\\") -> Color.Transparent to MaterialTheme.colorScheme.onSurfaceVariant
                else -> Color.Transparent to AppColors.codeText
            }
            Text(
                line.ifEmpty { " " },
                fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 15.sp, color = fg, softWrap = false,
                modifier = Modifier.background(bg).padding(horizontal = 8.dp)
            )
        }
        if (lines.size > maxLines) {
            Text(stringResource(R.string.checkpoint_restore_sheet_more_lines, (lines.size - maxLines).toString()), fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
        }
    }
}
