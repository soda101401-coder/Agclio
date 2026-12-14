package ai.antigem.ui.components

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.dsGroupedCardColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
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
import java.io.File
import java.text.DecimalFormat
import java.text.NumberFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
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
    val resources = LocalResources.current
    val locale = LocalConfiguration.current.locales[0] ?: Locale.getDefault()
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

    val permissionsInfo = remember(existsLocally, localFile, locale) {
        if (existsLocally) {
            try {
                val canRead = localFile.canRead()
                val canWrite = localFile.canWrite()
                val canExecute = localFile.canExecute()
                val bits = "${if (canRead) "r" else "-"}${if (canWrite) "w" else "-"}${if (canExecute) "x" else "-"}"
                resources.getString(R.string.agclio_file_ui_permissions_value, bits,
                    resources.getString(if (canRead) R.string.agclio_file_ui_yes else R.string.agclio_file_ui_no),
                    resources.getString(if (canWrite) R.string.agclio_file_ui_yes else R.string.agclio_file_ui_no),
                    resources.getString(if (canExecute) R.string.agclio_file_ui_yes else R.string.agclio_file_ui_no))
            } catch (_: Exception) {
                resources.getString(R.string.agclio_file_ui_permissions_bridge)
            }
        } else {
            resources.getString(R.string.agclio_file_ui_permissions_bridge)
        }
    }

    val ext = remember(name) { name.substringAfterLast('.', "").lowercase() }
    val typeName = if (isDir) stringResource(R.string.agclio_file_ui_type_folder)
    else if (ext.isBlank()) stringResource(R.string.agclio_file_ui_type_file)
    else {
        val label = when (ext) {
            "kt", "kts" -> stringResource(R.string.agclio_file_ui_type_kotlin)
            "java" -> stringResource(R.string.agclio_file_ui_type_java)
            "py" -> stringResource(R.string.agclio_file_ui_type_python)
            "js" -> stringResource(R.string.agclio_file_ui_type_js)
            "ts" -> stringResource(R.string.agclio_file_ui_type_ts)
            "jsx", "tsx" -> stringResource(R.string.agclio_file_ui_type_react)
            "html", "htm" -> stringResource(R.string.agclio_file_ui_type_html)
            "css", "scss", "sass" -> stringResource(R.string.agclio_file_ui_type_style)
            "json" -> stringResource(R.string.agclio_file_ui_type_json)
            "xml" -> stringResource(R.string.agclio_file_ui_type_xml)
            "yaml", "yml" -> stringResource(R.string.agclio_file_ui_type_yaml)
            "toml" -> stringResource(R.string.agclio_file_ui_type_toml)
            "md", "markdown" -> stringResource(R.string.agclio_file_ui_type_markdown)
            "txt", "log" -> stringResource(R.string.agclio_file_ui_type_text)
            "sh", "bash", "zsh" -> stringResource(R.string.agclio_file_ui_type_shell)
            "c", "cpp", "h", "hpp" -> stringResource(R.string.agclio_file_ui_type_c)
            "go" -> stringResource(R.string.agclio_file_ui_type_go)
            "rs" -> stringResource(R.string.agclio_file_ui_type_rust)
            "png", "jpg", "jpeg", "webp", "gif", "svg" -> stringResource(R.string.agclio_file_ui_type_image)
            "zip", "tar", "gz", "rar" -> stringResource(R.string.agclio_file_ui_type_archive)
            else -> stringResource(R.string.agclio_file_ui_type_ext, ext.uppercase())
        }
        stringResource(R.string.agclio_file_ui_type_with_extension, label, ext)
    }

    ai.antigem.ui.designsystem.DsBottomSheet(
        onDismiss = onDismiss,
        skipPartiallyExpanded = true
    ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.lg)
                    .padding(bottom = AgclioDesign.spacing.lg)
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
                    Spacer(Modifier.width(AgclioDesign.spacing.md))
                    Text(
                        text = name,
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.weight(1f)
                    )
                }

                Spacer(Modifier.height(AgclioDesign.spacing.lg))

                DsGroupedCard(containerColor = dsGroupedCanvasColor()) {
                    DetailRow(
                        icon = DsRoundedIcons.Extensions,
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
                        icon = DsRoundedIcons.Folder,
                        label = stringResource(R.string.file_details_dialog_parent_directory),
                        value = parentPath,
                        isMonospace = true
                    )

                    DsHairlineDivider()

                    val sizeText = remember(isDir, resolvedSize, childCount, locale) {
                        if (isDir) {
                            if (childCount != null) resources.getString(R.string.agclio_file_ui_child_count, childCount)
                            else if (resolvedSize > 0) formatDetailedFileSize(resolvedSize, resources, locale)
                            else resources.getString(R.string.agclio_file_ui_size_directory)
                        } else {
                            formatDetailedFileSize(resolvedSize, resources, locale)
                        }
                    }
                    DetailRow(
                        icon = DsRoundedIcons.Usage,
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
                        val dateFormat = remember(locale) { java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.MEDIUM, locale) }
                        DetailRow(
                            icon = DsRoundedIcons.Clock,
                            label = stringResource(R.string.file_details_dialog_last_modified),
                            value = dateFormat.format(Date(resolvedModTime))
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
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth()
            .heightIn(min = AgclioDesign.sizes.touchTarget)
            .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.sm)
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(DsRoundedIcons.popoverSize))
        Spacer(Modifier.width(AgclioDesign.spacing.md))
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs)
        ) {
            Text(label, style = AgclioDesign.typography.rowSubtitle,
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
                modifier = Modifier.size(AgclioDesign.sizes.touchTarget)
            )
        }
    }
}

private fun formatDetailedFileSize(size: Long, resources: android.content.res.Resources, locale: Locale): String {
    if (size <= 0) return resources.getString(R.string.agclio_file_ui_size_zero)
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    val digitGroups = (Math.log10(size.toDouble()) / Math.log10(1024.0)).toInt().coerceIn(0, units.size - 1)
    val formattedVal = DecimalFormat("#,##0.#", java.text.DecimalFormatSymbols.getInstance(locale)).format(size / Math.pow(1024.0, digitGroups.toDouble()))
    val rawFormatted = NumberFormat.getNumberInstance(locale).format(size)
    return if (digitGroups == 0) resources.getString(R.string.agclio_file_ui_size_bytes, rawFormatted) else resources.getString(R.string.agclio_file_ui_size_scaled, formattedVal, units[digitGroups], rawFormatted)
}
