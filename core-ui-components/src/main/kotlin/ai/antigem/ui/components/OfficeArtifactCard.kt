package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsRoundedIcons
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource

internal enum class OfficeArtifactKind { EXCEL, WORD }

private val OFFICE_EXCEL_LANGUAGES = setOf("office-sheet", "excel", "xlsx", "xls", "csv", "tsv")
private val OFFICE_WORD_LANGUAGES = setOf("office-doc", "word", "docx", "doc")

internal fun detectOfficeArtifactKind(language: String): OfficeArtifactKind? {
    val normalized = language.trim().lowercase()
    return when {
        normalized in OFFICE_EXCEL_LANGUAGES -> OfficeArtifactKind.EXCEL
        normalized in OFFICE_WORD_LANGUAGES -> OfficeArtifactKind.WORD
        else -> null
    }
}

@Composable
internal fun OfficeArtifactCard(
    content: String,
    language: String,
    kind: OfficeArtifactKind,
    modifier: Modifier = Modifier
) {
    var showStudio by remember(content, language) { mutableStateOf(false) }
    val defaultTitle = stringResource(R.string.office_studio_default_title)
    val title = remember(content, defaultTitle) {
        extractOfficeDocumentTitle(content, defaultTitle)
    }
    val sheets = remember(content, language) {
        if (kind == OfficeArtifactKind.EXCEL) extractOfficeSheets(content, language) else emptyList()
    }
    val sectionCount = remember(content, kind) {
        if (kind == OfficeArtifactKind.WORD) {
            content.lineSequence().count { line ->
                val t = line.trim()
                t.startsWith("## ") || t.startsWith("### ")
            }
        } else 0
    }
    val subtitle = when (kind) {
        OfficeArtifactKind.EXCEL -> {
            val first = sheets.firstOrNull()
            val rowCount = first?.rows?.size ?: 0
            val colCount = first?.rows?.firstOrNull()?.size ?: 0
            if (rowCount > 0 && colCount > 0) {
                stringResource(R.string.office_studio_card_excel_size, rowCount, colCount)
            } else {
                stringResource(R.string.office_studio_card_excel)
            }
        }
        OfficeArtifactKind.WORD -> {
            if (sectionCount > 0) {
                stringResource(R.string.office_studio_card_word_sections, sectionCount)
            } else {
                stringResource(R.string.office_studio_card_word)
            }
        }
    }

    val isDark = isAppInDarkTheme()
    val accentColor = if (kind == OfficeArtifactKind.EXCEL) {
        if (isDark) Color(0xFF4ADE80) else Color(0xFF16A34A)
    } else {
        if (isDark) Color(0xFF60A5FA) else Color(0xFF2563EB)
    }
    val frontSheetColor = if (isDark) MaterialTheme.colorScheme.surfaceContainerHigh else Color.White
    val arrowBg = MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.08f else 0.055f)

    DsGroupedCard(
        tactile = true,
        modifier = modifier.padding(vertical = AgclioDesign.spacing.xs)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.radialGradient(
                        colors = listOf(accentColor.copy(alpha = if (isDark) 0.14f else 0.10f), Color.Transparent),
                        center = Offset(72f, 84f),
                        radius = 280f
                    )
                )
                .clickable { showStudio = true }
                .padding(horizontal = 14.dp, vertical = 12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(13.dp)
            ) {
                Box(
                    modifier = Modifier.size(width = 44.dp, height = 48.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size(width = 34.dp, height = 42.dp)
                            .rotate(-7f)
                            .clip(RoundedCornerShape(9.dp))
                            .background(accentColor.copy(alpha = if (isDark) 0.24f else 0.18f))
                    )
                    Column(
                        modifier = Modifier
                            .size(width = 36.dp, height = 44.dp)
                            .rotate(2f)
                            .shadow(2.dp, RoundedCornerShape(9.dp), clip = false)
                            .clip(RoundedCornerShape(9.dp))
                            .background(frontSheetColor)
                            .padding(horizontal = 6.dp, vertical = 6.dp),
                        verticalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = if (kind == OfficeArtifactKind.EXCEL) "XLS" else "DOC",
                            fontSize = 8.sp,
                            lineHeight = 9.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = accentColor,
                            maxLines = 1
                        )
                        if (kind == OfficeArtifactKind.EXCEL) {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                repeat(3) { rowIdx ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                                    ) {
                                        repeat(3) {
                                            Box(
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .height(3.5.dp)
                                                    .clip(RoundedCornerShape(1.5.dp))
                                                    .background(accentColor.copy(alpha = if (rowIdx == 0) 0.45f else 0.18f))
                                            )
                                        }
                                    }
                                }
                            }
                        } else {
                            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth(0.75f)
                                        .height(2.5.dp)
                                        .clip(RoundedCornerShape(2.dp))
                                        .background(accentColor.copy(alpha = 0.52f))
                                )
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(2.5.dp)
                                        .clip(RoundedCornerShape(2.dp))
                                        .background(accentColor.copy(alpha = 0.22f))
                                )
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth(0.58f)
                                        .height(2.5.dp)
                                        .clip(RoundedCornerShape(2.dp))
                                        .background(accentColor.copy(alpha = 0.22f))
                                )
                            }
                        }
                    }
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(arrowBg),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = DsRoundedIcons.Right,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
    }

    if (showStudio) {
        OfficeStudioDialog(
            markdown = content,
            title = title,
            initialModeOverride = if (kind == OfficeArtifactKind.EXCEL) 0 else 1,
            sourceLanguage = language,
            onDismiss = { showStudio = false }
        )
    }
}
