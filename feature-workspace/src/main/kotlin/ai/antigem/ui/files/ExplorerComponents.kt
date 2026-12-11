package ai.antigem.ui.files

import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.theme.AppMotion

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.ui.designsystem.DsSelectionCheck
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.SubcomposeAsyncImage
import coil.request.ImageRequest
import ai.antigem.data.files.ExplorerEntry
import ai.antigem.data.files.FileExplorerApi
import ai.antigem.data.files.FileKind
import ai.antigem.data.files.FileKinds
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsHighContrastFill
import ai.antigem.ui.designsystem.dsOnHighContrastFill
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

// ---------------- formatting ----------------

internal fun formatModified(millis: Long): String {
    if (millis <= 0) return ""
    val now = Calendar.getInstance()
    val then = Calendar.getInstance().apply { timeInMillis = millis }
    val sameYear = now.get(Calendar.YEAR) == then.get(Calendar.YEAR)
    val sameDay = sameYear && now.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR)
    val pattern = when {
        sameDay -> "'今天' HH:mm"
        sameYear -> "MMM d, HH:mm"
        else -> "MMM d, yyyy"
    }
    return SimpleDateFormat(pattern, Locale.getDefault()).format(Date(millis))
}

internal fun entrySubtitle(e: ExplorerEntry): String = if (e.isDir) {
    val count = when {
        e.childCount > 1000 -> "1000+ 项"
        e.childCount == 1 -> "1 项"
        e.childCount > 1 -> "${e.childCount} 项"
        else -> "空文件夹"
    }
    listOf(count, formatModified(e.modTime)).filter { it.isNotBlank() }.joinToString("  ·  ")
} else {
    listOf(FileKinds.formatSize(e.size), formatModified(e.modTime)).filter { it.isNotBlank() }.joinToString("  ·  ")
}

// ---------------- icon tile / thumbnail ----------------

@Composable
internal fun ExplorerFolderIcon(size: Dp, modifier: Modifier = Modifier) {
    val dark = isAppInDarkTheme()
    val tabColor = if (dark) Color(0xFF3E74A8) else Color(0xFF2563EB)
    val bodyColor = if (dark) Color(0xFF5B9BD5) else Color(0xFF4A90E2)
    val highlight = if (dark) Color(0xFF8CC2F2).copy(alpha = 0.24f) else Color.White.copy(alpha = 0.26f)
    Canvas(modifier = modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val r = w * 0.13f
        val topY = h * 0.12f
        val bodyTop = h * 0.28f
        val bottomY = h * 0.90f
        // Back tab silhouette
        val tabPath = Path().apply {
            moveTo(0f, topY + r)
            quadraticTo(0f, topY, r, topY)
            lineTo(w * 0.36f, topY)
            quadraticTo(w * 0.43f, topY, w * 0.47f, topY + h * 0.08f)
            lineTo(w * 0.52f, bodyTop)
            lineTo(w - r, bodyTop)
            quadraticTo(w, bodyTop, w, bodyTop + r)
            lineTo(w, bottomY - r)
            quadraticTo(w, bottomY, w - r, bottomY)
            lineTo(r, bottomY)
            quadraticTo(0f, bottomY, 0f, bottomY - r)
            close()
        }
        drawPath(tabPath, color = tabColor)
        // Front cover slightly brighter for depth
        drawRoundRect(
            color = bodyColor,
            topLeft = Offset(0f, bodyTop + h * 0.03f),
            size = Size(w, bottomY - (bodyTop + h * 0.03f)),
            cornerRadius = CornerRadius(r, r)
        )
        // Subtle top rim highlight
        drawRoundRect(
            color = highlight,
            topLeft = Offset(w * 0.06f, bodyTop + h * 0.06f),
            size = Size(w * 0.88f, h * 0.045f),
            cornerRadius = CornerRadius(h * 0.02f, h * 0.02f)
        )
    }
}

@Composable
internal fun EntryIcon(entry: ExplorerEntry, size: Dp, thumbnails: Boolean, corner: Dp = 12.dp) {
    val folderColor = MaterialTheme.colorScheme.primary
    val kind = entry.kind
    val tint = FileKinds.color(kind, entry.name, folderColor)
    val shape = RoundedCornerShape(corner)
    val showThumb = thumbnails && kind == FileKind.IMAGE && !entry.name.endsWith(".svg", true)
    Box(
        modifier = Modifier
            .size(size)
            .clip(shape)
            .background(if (entry.isDir) Color.Transparent else tint.copy(alpha = 0.13f)),
        contentAlignment = Alignment.Center
    ) {
        val fallback: @Composable () -> Unit = {
            if (entry.isDir) {
                ExplorerFolderIcon(if (size <= 36.dp) 29.dp else size * 0.75f)
            } else {
                Icon(fileKindIcon(kind, entry.name), contentDescription = null,
                    tint = tint, modifier = Modifier.size(size * 0.58f))
            }
        }
        if (showThumb) {
            val context = LocalContext.current
            // the phone tab's files are read here, not through the bridge
            val onPhone = LocalExplorerSide.current == ai.antigem.data.files.ExplorerSide.PHONE
            val model = remember(entry.path, entry.modTime) {
                val src: Any = if (onPhone || FileExplorerApi.isLocallyReadable(entry.path)) File(entry.path) else FileExplorerApi.rawUrl(entry.path)
                ImageRequest.Builder(context).data(src).size(256).crossfade(true).build()
            }
            SubcomposeAsyncImage(
                model = model,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                loading = { fallback() },
                error = { fallback() },
                modifier = Modifier.fillMaxSize()
            )
        } else {
            fallback()
        }
        if (entry.symlink) {
            Box(
                Modifier
                    .align(Alignment.BottomEnd)
                    .padding(2.dp)
                    .size(size * 0.36f)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surface),
                contentAlignment = Alignment.Center
            ) {
                Icon(DsRoundedIcons.Link, contentDescription = stringResource(R.string.explorer_components_link), tint = tint, modifier = Modifier.size(size * 0.26f))
            }
        }
    }
}

@Composable
private fun SelectionMark(selected: Boolean) {
    Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
        if (selected) DsSelectionCheck()
    }
}

// ---------------- list row ----------------

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun EntryRow(
    entry: ExplorerEntry,
    selected: Boolean,
    selecting: Boolean,
    thumbnails: Boolean,
    dimmed: Boolean,
    cut: Boolean,
    subtitleOverride: String? = null,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onMore: () -> Unit
) {
    val bg = if (selected) dsSoftSelectedFill() else Color.Transparent
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AntiGemDesign.spacing.screenHorizontal, vertical = 2.dp)
            .clip(RoundedCornerShape(AntiGemDesign.radii.md))
            .background(bg)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .heightIn(min = 57.dp)
            .padding(start = 5.dp, end = 2.dp, top = 6.dp, bottom = 6.dp)
            .alpha(if (dimmed || cut) 0.45f else if (entry.hidden) 0.5f else 1f),
        verticalAlignment = Alignment.CenterVertically
    ) {
        EntryIcon(entry, 34.dp, thumbnails)
        Spacer(Modifier.width(AntiGemDesign.spacing.md))
        Column(Modifier.weight(1f)) {
            Text(
                entry.name,
                style = AntiGemDesign.typography.rowTitle,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.MiddleEllipsis
            )
            Spacer(Modifier.height(2.dp))
            Text(
                subtitleOverride ?: entrySubtitle(entry),
                style = AntiGemDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (selecting) {
            Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
                DsCheckbox(checked = selected, onCheckedChange = null)
            }
        } else {
            DsIconButton(
                icon = DsIconKind.More.vector,
                label = stringResource(R.string.explorer_components_more_for, entry.name.toString()),
                onClick = onMore
            )
        }
    }
}

// ---------------- grid tile ----------------

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun EntryTile(
    entry: ExplorerEntry,
    selected: Boolean,
    selecting: Boolean,
    thumbnails: Boolean,
    dimmed: Boolean,
    cut: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val isDark = isAppInDarkTheme()
    val tileShape = RoundedCornerShape(AntiGemDesign.radii.lg)
    val tileBorderWidth = if (selected) 1.25.dp else AntiGemDesign.borders.hairline
    val tileBorderColor = when {
        selected -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.28f)
        isDark -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
        else -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(4.dp)
            .clip(tileShape)
            .background(if (selected) dsSoftSelectedFill() else dsGroupedCardColor())
            .border(tileBorderWidth, tileBorderColor, tileShape)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .alpha(if (dimmed || cut) 0.45f else if (entry.hidden) 0.5f else 1f)
    ) {
        Box(Modifier.fillMaxWidth()) {
            // fill the cell: every tile is the same width, so icons and names line up whatever the name's length
            Column(Modifier.fillMaxWidth().padding(10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                EntryIcon(entry, 64.dp, thumbnails, corner = 16.dp)
                Spacer(Modifier.height(8.dp))
                Text(
                    entry.name,
                    fontSize = 12.5.sp,
                    fontWeight = if (entry.isDir) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 2,
                    minLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    lineHeight = 15.sp,
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    if (entry.isDir) entrySubtitle(entry).substringBefore("  ·") else FileKinds.formatSize(entry.size),
                    fontSize = 10.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            AnimatedVisibility(selecting, enter = AppMotion.Transitions.selectionEnter(AntiGemDesign.reducedMotion), exit = AppMotion.Transitions.selectionExit(AntiGemDesign.reducedMotion), modifier = Modifier.align(Alignment.TopEnd).padding(6.dp)) {
                SelectionMark(selected)
            }
        }
    }
}

// ---------------- breadcrumbs ----------------

internal data class Crumb(val label: String, val path: String, val icon: ImageVector? = null)

internal fun crumbsFor(path: String, home: String): List<Crumb> {
    val clean = path.trimEnd('/').ifBlank { "/" }
    val storage = listOf("/storage/emulated/0", "/sdcard").firstOrNull { clean == it || clean.startsWith("$it/") }
    val (root, rootPath) = when {
        home.isNotBlank() && (clean == home || clean.startsWith("$home/")) -> Crumb("主目录", home, DsRoundedIcons.Home) to home
        storage != null -> Crumb("内部存储", storage, DsRoundedIcons.Device) to storage
        else -> Crumb("根目录", "/", DsRoundedIcons.Storage) to "/"
    }
    val rest = clean.removePrefix(rootPath).trim('/').split('/').filter { it.isNotBlank() }
    val crumbs = mutableListOf(root)
    var acc = rootPath.trimEnd('/')
    rest.forEach { seg ->
        acc = "$acc/$seg"
        crumbs += Crumb(seg, acc)
    }
    return crumbs
}

@Composable
internal fun BreadcrumbBar(
    crumbs: List<Crumb>,
    onPlaces: () -> Unit,
    onCrumb: (Crumb) -> Unit,
    onCopyPath: () -> Unit
) {
    val scroll = rememberScrollState()
    LaunchedEffect(crumbs) { scroll.animateScrollTo(scroll.maxValue) }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = AntiGemDesign.spacing.screenHorizontal, end = AntiGemDesign.spacing.screenHorizontal, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(CircleShape)
                .background(dsSoftSelectedFill())
                .clickable(onClick = onPlaces),
            contentAlignment = Alignment.Center
        ) {
            Icon(DsRoundedIcons.SdCard, contentDescription = stringResource(R.string.explorer_components_places), tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(19.dp))
        }
        Spacer(Modifier.width(8.dp))
        Box(Modifier.weight(1f)) {
            Row(
                Modifier
                    .horizontalScroll(scroll, overscrollEffect = ai.antigem.ui.components.rememberBouncyOverscrollEffect()),
                verticalAlignment = Alignment.CenterVertically
            ) {
                crumbs.forEachIndexed { i, c ->
                    val last = i == crumbs.lastIndex
                    Row(
                        Modifier
                            .clip(CircleShape)
                            .then(if (last) Modifier.background(dsSoftSelectedFill()) else Modifier)
                            .combinedClickableCompat(onClick = { onCrumb(c) }, onLongClick = onCopyPath)
                            .padding(horizontal = AntiGemDesign.spacing.md, vertical = AntiGemDesign.spacing.sm),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        c.icon?.let {
                            Icon(it, null, modifier = Modifier.size(15.dp), tint = if (last) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.width(5.dp))
                        }
                        Text(
                            c.label,
                            fontSize = 13.sp,
                            fontWeight = if (last) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (last) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1
                        )
                    }
                    if (!last) {
                        Icon(
                            DsRoundedIcons.Right,
                            null,
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.outline
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
internal fun Modifier.combinedClickableCompat(onClick: () -> Unit, onLongClick: () -> Unit): Modifier =
    this.combinedClickable(onClick = onClick, onLongClick = onLongClick)

// ---------------- small pieces ----------------

@Composable
internal fun SectionLabel(text: String) {
    Text(
        text.uppercase(),
        fontSize = 11.sp,
        letterSpacing = 0.8.sp,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 22.dp, top = 12.dp, bottom = 4.dp)
    )
}

@Composable
internal fun EmptyState(icon: ImageVector, title: String, body: String, kind: DsEmptyStateKind = DsEmptyStateKind.PAGE, action: (@Composable () -> Unit)? = null) {
    Column(
        Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        DsEmptyState(
            icon = icon,
            title = title,
            subtitle = body,
            kind = kind
        )
        if (action != null) {
            action()
        }
    }
}

/** A round icon + label button used in the action sheet's quick row. */
@Composable
internal fun QuickAction(icon: ImageVector, label: String, tint: Color = MaterialTheme.colorScheme.primary, onClick: () -> Unit) {
    Column(
        Modifier
            .width(68.dp)
            .clip(RoundedCornerShape(14.dp))
            .combinedClickableCompat(onClick = onClick, onLongClick = onClick)
            .padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            Modifier
                .size(46.dp)
                .clip(RoundedCornerShape(15.dp))
                .background(tint.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(icon, null, tint = tint, modifier = Modifier.size(22.dp))
        }
        Spacer(Modifier.height(6.dp))
        Text(label, fontSize = 11.5.sp, maxLines = 1, color = MaterialTheme.colorScheme.onSurface)
    }
}

/** File action sheet keeps its own reviewed compact layout and long-press interaction. */
@Composable
internal fun SheetRow(icon: ImageVector, title: String, subtitle: String? = null, tint: Color = MaterialTheme.colorScheme.onSurfaceVariant, titleColor: Color = MaterialTheme.colorScheme.onSurface, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .combinedClickableCompat(onClick = onClick, onLongClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, null, tint = tint, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(18.dp))
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 15.sp, color = titleColor, fontWeight = FontWeight.Medium)
            if (subtitle != null) Text(subtitle, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

internal fun fileKindIcon(kind: FileKind, name: String = ""): ImageVector = when (kind) {
    FileKind.FOLDER -> DsRoundedIcons.Folder
    FileKind.CODE -> when (FileKinds.extOf(name)) {
        "sh", "bash", "zsh", "fish", "bat", "ps1" -> DsRoundedIcons.Terminal
        "html", "htm", "css", "scss", "vue", "svelte" -> DsRoundedIcons.Globe
        "js", "mjs", "cjs", "jsx", "ts", "tsx" -> DsRoundedIcons.Code
        else -> DsRoundedIcons.Code
    }
    FileKind.TEXT -> DsRoundedIcons.File
    FileKind.MARKDOWN -> DsRoundedIcons.Context
    FileKind.DATA -> DsRoundedIcons.Code
    FileKind.IMAGE -> DsRoundedIcons.Image
    FileKind.VIDEO -> DsRoundedIcons.Play
    FileKind.AUDIO -> DsRoundedIcons.AudioWave
    FileKind.ARCHIVE -> DsRoundedIcons.Archive
    FileKind.PDF -> DsRoundedIcons.File
    FileKind.DOCUMENT -> DsRoundedIcons.File
    FileKind.APK -> DsRoundedIcons.Package
    FileKind.FONT -> DsRoundedIcons.File
    FileKind.BINARY -> DsRoundedIcons.File
}
