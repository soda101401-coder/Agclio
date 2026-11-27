package ai.antigem.ui.components

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.core.resources.R
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.dsGroupedCardColor
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import java.io.File
import java.text.DecimalFormat
import java.text.NumberFormat
import java.util.Date
import java.util.Locale

@Composable
fun FileDetailsDialog(
    name: String,
    path: String,
    isDir: Boolean,
    size: Long = 0L,
    modTime: Long = 0L,
    childCount: Int? = null,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val clipboardManager = LocalClipboardManager.current

    val localFile = remember(path) { File(path) }
    val existsLocally = remember(localFile) {
        try { localFile.exists() } catch (_: Exception) { false }
    }

    val resolvedSize = remember(size, existsLocally, localFile) {
        if (size > 0) size
        else if (existsLocally) {
            try { if (localFile.isFile) localFile.length() else 0L } catch (_: Exception) { 0L }
        } else 0L
    }

    val resolvedModTime = remember(modTime, existsLocally, localFile) {
        if (modTime > 0) modTime
        else if (existsLocally) {
            try { localFile.lastModified() } catch (_: Exception) { 0L }
        } else 0L
    }

    val permissionsInfo = remember(existsLocally, localFile) {
        if (existsLocally) {
            try {
                val r = if (localFile.canRead()) "r" else "-"
                val w = if (localFile.canWrite()) "w" else "-"
                val x = if (localFile.canExecute()) "x" else "-"
                val readStr = if (localFile.canRead()) "是" else "否"
                val writeStr = if (localFile.canWrite()) "是" else "否"
                val execStr = if (localFile.canExecute()) "是" else "否"
                "$r$w$x（读：$readStr，写：$writeStr，执行：$execStr）"
            } catch (_: Exception) {
                "读写权限（由桥接管理）"
            }
        } else {
            "读写权限（由桥接管理）"
        }
    }

    val ext = remember(name) { name.substringAfterLast('.', "").lowercase() }
    val typeName = remember(isDir, ext) {
        if (isDir) "文件夹（目录）"
        else when (ext) {
            "kt", "kts" -> "Kotlin 源文件（.${ext}）"
            "java" -> "Java 源文件（.java）"
            "py" -> "Python 脚本（.py）"
            "js" -> "JavaScript 文件（.js）"
            "ts" -> "TypeScript 文件（.ts）"
            "jsx", "tsx" -> "React 组件（.${ext}）"
            "html", "htm" -> "HTML 文档（.${ext}）"
            "css", "scss", "sass" -> "样式表（.${ext}）"
            "json" -> "JSON 数据（.json）"
            "xml" -> "XML 文档（.xml）"
            "yaml", "yml" -> "YAML 配置（.${ext}）"
            "toml" -> "TOML 配置（.toml）"
            "md", "markdown" -> "Markdown 文档（.${ext}）"
            "txt", "log" -> "文本文件（.${ext}）"
            "sh", "bash", "zsh" -> "Shell 脚本（.${ext}）"
            "c", "cpp", "h", "hpp" -> "C/C++ 源码（.${ext}）"
            "go" -> "Go 源文件（.go）"
            "rs" -> "Rust 源文件（.rs）"
            "png", "jpg", "jpeg", "webp", "gif", "svg" -> "图片资源（.${ext}）"
            "zip", "tar", "gz", "rar" -> "压缩包（.${ext}）"
            "" -> "文件"
            else -> "${ext.uppercase()} 文件（.$ext）"
        }
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(AntiGemDesign.radii.sheet),
            color = dsGroupedCardColor(),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AntiGemDesign.spacing.sm)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(AntiGemDesign.spacing.lg)
                    .verticalScroll(rememberScrollState())
            ) {
                // Header: Icon + Name + Badge
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(
                        imageVector = if (isDir) DsRoundedIcons.Folder else DsRoundedIcons.File,
                        contentDescription = null,
                        tint = DsRoundedIcons.foreground(),
                        modifier = Modifier.size(DsRoundedIcons.fileListSize)
                    )
                    Spacer(Modifier.width(AntiGemDesign.spacing.md))
                    Text(
                        text = name,
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.weight(1f)
                    )
                }

                Spacer(Modifier.height(AntiGemDesign.spacing.lg))

                DsGroupedCard(containerColor = dsGroupedCanvasColor()) {
                    DetailRow(
                        icon = Icons.Outlined.Category,
                        label = stringResource(R.string.file_details_dialog_type),
                        value = typeName
                    )

                    DsHairlineDivider()

                    DetailRow(
                        icon = DsRoundedIcons.FolderOpen,
                        label = stringResource(R.string.file_details_dialog_location),
                        value = path,
                        isMonospace = true,
                        actionIcon = DsRoundedIcons.Copy,
                        actionDescription = stringResource(R.string.file_link_handler_copy_path),
                        onActionClick = {
                            clipboardManager.setText(AnnotatedString(path))
                            AppToastHelper.showToast(context.getString(R.string.file_details_dialog_path_copied), ChatToastType.SUCCESS)
                        }
                    )

                    DsHairlineDivider()

                    val parentPath = remember(path) { File(path).parent ?: "/" }
                    DetailRow(
                        icon = Icons.Outlined.DriveFileMove,
                        label = stringResource(R.string.file_details_dialog_parent_directory),
                        value = parentPath,
                        isMonospace = true
                    )

                    DsHairlineDivider()

                    val sizeText = remember(isDir, resolvedSize, childCount) {
                        if (isDir) {
                            if (childCount != null) "$childCount 项"
                            else if (resolvedSize > 0) formatDetailedFileSize(resolvedSize)
                            else "目录"
                        } else {
                            formatDetailedFileSize(resolvedSize)
                        }
                    }
                    DetailRow(
                        icon = Icons.Outlined.DataUsage,
                        label = stringResource(R.string.file_details_dialog_size),
                        value = sizeText
                    )

                    DsHairlineDivider()

                    DetailRow(
                        icon = DsRoundedIcons.Security,
                        label = stringResource(R.string.app_permissions_dialog_permissions),
                        value = permissionsInfo,
                        isMonospace = true
                    )

                    if (resolvedModTime > 0) {
                        DsHairlineDivider()
                        val dateFormat = remember { java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.MEDIUM) }
                        DetailRow(
                            icon = Icons.Outlined.Schedule,
                            label = stringResource(R.string.file_details_dialog_last_modified),
                            value = dateFormat.format(Date(resolvedModTime))
                        )
                    }
                }
                Spacer(Modifier.height(AntiGemDesign.spacing.lg))

                DsButton(
                    text = stringResource(R.string.accounts_ui_close),
                    onClick = onDismiss,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

@Composable
private fun DetailRow(
    icon: ImageVector,
    label: String,
    value: String,
    isMonospace: Boolean = false,
    actionIcon: ImageVector? = null,
    actionDescription: String? = null,
    onActionClick: (() -> Unit)? = null
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth()
            .heightIn(min = AntiGemDesign.sizes.touchTarget)
            .padding(horizontal = AntiGemDesign.spacing.md, vertical = AntiGemDesign.spacing.sm)
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(DsRoundedIcons.popoverSize))
        Spacer(Modifier.width(AntiGemDesign.spacing.md))
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xxs)
        ) {
            Text(label, style = AntiGemDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                value,
                style = MaterialTheme.typography.bodyMedium,
                fontFamily = if (isMonospace) FontFamily.Monospace else MaterialTheme.typography.bodyMedium.fontFamily,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
        if (actionIcon != null && onActionClick != null) {
            DsIconButton(
                icon = actionIcon,
                label = actionDescription.orEmpty(),
                onClick = onActionClick,
                iconSize = DsRoundedIcons.popoverSize,
                modifier = Modifier.size(AntiGemDesign.sizes.touchTarget)
            )
        }
    }
}

fun formatDetailedFileSize(size: Long): String {
    if (size <= 0) return "0 B（0 字节）"
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    val digitGroups = (Math.log10(size.toDouble()) / Math.log10(1024.0)).toInt().coerceIn(0, units.size - 1)
    val formattedVal = DecimalFormat("#,##0.#").format(size / Math.pow(1024.0, digitGroups.toDouble()))
    val rawFormatted = NumberFormat.getNumberInstance(Locale.getDefault()).format(size)
    return if (digitGroups == 0) "$rawFormatted 字节" else "$formattedVal ${units[digitGroups]}（$rawFormatted 字节）"
}
