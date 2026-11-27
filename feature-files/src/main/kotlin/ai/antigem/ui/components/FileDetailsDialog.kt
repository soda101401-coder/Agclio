package ai.antigem.ui.components

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.core.resources.R
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.dsGroupedCardColor
import androidx.compose.ui.res.stringResource
import android.widget.Toast
import androidx.compose.foundation.background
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import java.io.File
import java.text.DecimalFormat
import java.text.NumberFormat
import java.text.SimpleDateFormat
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
                .padding(horizontal = 8.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                // Header: Icon + Name + Badge
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .background(
                                if (isDir) MaterialTheme.colorScheme.secondaryContainer
                                else MaterialTheme.colorScheme.primaryContainer,
                                shape = RoundedCornerShape(10.dp)
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = if (isDir) DsRoundedIcons.Folder else DsRoundedIcons.File,
                            contentDescription = null,
                            tint = if (isDir) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(24.dp)
                        )
                    }

                    Spacer(modifier = Modifier.width(12.dp))

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = name,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Surface(
                            shape = RoundedCornerShape(4.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                        ) {
                            Text(
                                text = if (isDir) "目录" else "文件",
                                style = MaterialTheme.typography.labelSmall,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))
                DsHairlineDivider()
                Spacer(modifier = Modifier.height(14.dp))

                // Detail Items
                DetailRow(
                    icon = Icons.Outlined.Category,
                    label = stringResource(R.string.file_details_dialog_type),
                    value = typeName
                )

                Spacer(modifier = Modifier.height(10.dp))

                DetailRow(
                    icon = DsRoundedIcons.FolderOpen,
                    label = stringResource(R.string.file_details_dialog_location),
                    value = path,
                    isMonospace = true,
                    actionIcon = DsRoundedIcons.Copy,
                    actionDescription = "复制路径",
                    onActionClick = {
                        clipboardManager.setText(AnnotatedString(path))
                        Toast.makeText(context, "路径已复制到剪贴板", Toast.LENGTH_SHORT).show()
                    }
                )

                Spacer(modifier = Modifier.height(10.dp))

                val parentPath = remember(path) { File(path).parent ?: "/" }
                DetailRow(
                    icon = Icons.Outlined.DriveFileMove,
                    label = stringResource(R.string.file_details_dialog_parent_directory),
                    value = parentPath,
                    isMonospace = true
                )

                Spacer(modifier = Modifier.height(10.dp))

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

                Spacer(modifier = Modifier.height(10.dp))

                DetailRow(
                    icon = DsRoundedIcons.Security,
                    label = stringResource(R.string.app_permissions_dialog_permissions),
                    value = permissionsInfo,
                    isMonospace = true
                )

                if (resolvedModTime > 0) {
                    Spacer(modifier = Modifier.height(10.dp))
                    val dateFormat = remember { SimpleDateFormat("yyyy年M月d日 HH:mm:ss", Locale.getDefault()) }
                    DetailRow(
                        icon = Icons.Outlined.Schedule,
                        label = stringResource(R.string.file_details_dialog_last_modified),
                        value = dateFormat.format(Date(resolvedModTime))
                    )
                }

                Spacer(modifier = Modifier.height(20.dp))

                // Actions: Close Button
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    DsButton(
                        text = stringResource(R.string.accounts_ui_close),
                        onClick = onDismiss,
                        kind = DsButtonKind.SECONDARY
                    )
                }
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
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp)
            )

            Spacer(modifier = Modifier.width(10.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f)
                )
                Spacer(modifier = Modifier.height(1.dp))
                Text(
                    text = value,
                    style = MaterialTheme.typography.bodySmall,
                    fontSize = 12.5.sp,
                    fontFamily = if (isMonospace) FontFamily.Monospace else FontFamily.Default,
                    color = MaterialTheme.colorScheme.onSurface,
                    lineHeight = 16.sp
                )
            }

            if (actionIcon != null && onActionClick != null) {
                DsIconButton(
                    icon = actionIcon,
                    label = actionDescription ?: "",
                    onClick = onActionClick,
                    iconSize = 15.dp,
                    modifier = Modifier.size(28.dp)
                )
            }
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
