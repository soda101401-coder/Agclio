package ai.antigem.ui.checkpoint

import ai.antigem.core.resources.R
import ai.antigem.theme.AppColors
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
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
    DiffBlockPreview(diff = diff, maxLines = 500)
}

@Composable
fun DiffBlockPreview(diff: String, maxLines: Int) {
    val lines = remember(diff) {
        diff.lines().dropWhile { !it.startsWith("@@") }.let { if (it.isEmpty()) diff.lines() else it }
    }
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(AppColors.codeBg)
            .horizontalScroll(rememberScrollState()).padding(vertical = 6.dp)
    ) {
        lines.take(maxLines).forEach { line ->
            DiffLine(line)
        }
        if (lines.size > maxLines) {
            Text(stringResource(R.string.checkpoint_restore_sheet_more_lines, (lines.size - maxLines).toString()), fontSize = 11.sp, color = AppColors.editorMuted, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
        }
    }
}

/** Full unified diff, using the same line styling as [DiffBlock] without trimming headers or lines. */
@Composable
fun FullDiffContent(
    diff: String,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(0.dp),
) {
    val lines = remember(diff) { diff.lines() }
    LazyColumn(modifier = modifier, contentPadding = contentPadding) {
        items(lines) { line ->
            DiffLine(line, modifier = Modifier.fillMaxWidth(), softWrap = true)
        }
    }
}

@Composable
private fun DiffLine(line: String, modifier: Modifier = Modifier, softWrap: Boolean = false) {
    val (bg, fg) = when {
        line.startsWith("+") && !line.startsWith("+++") -> AppColors.editorAddedBg to AppColors.editorAddedText
        line.startsWith("-") && !line.startsWith("---") -> AppColors.editorRemovedBg to AppColors.editorRemovedText
        line.startsWith("@@") -> AppColors.editorInfoBg to AppColors.editorInfoText
        line.startsWith("\\") -> Color.Transparent to AppColors.editorMuted
        else -> Color.Transparent to AppColors.codeText
    }
    Text(
        line.ifEmpty { " " },
        fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 15.sp, color = fg, softWrap = softWrap,
        modifier = modifier.background(bg).padding(horizontal = 8.dp)
    )
}
