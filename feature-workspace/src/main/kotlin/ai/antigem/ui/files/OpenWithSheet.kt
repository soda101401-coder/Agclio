package ai.antigem.ui.files

import ai.antigem.core.resources.R
import ai.antigem.data.files.*
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

// ---------------- open with ----------------

internal data class OpenOption(val choice: OpenChoice, val icon: ImageVector, val title: String, val subtitle: String, val recommended: Boolean, val warn: Boolean = false)

/** [contentIsText]: what the file's bytes say, when known; otherwise the extension decides. */
@Composable
private fun openOptionsFor(entry: ExplorerEntry, ideAvailable: Boolean, contentIsText: Boolean? = null, allowPreview: Boolean = true, nativeDocumentPreview: Boolean = false): List<OpenOption> {
    val k = entry.kind
    val textual = contentIsText ?: k.isTextual
    val ide = if (!ideAvailable) null else when {
        textual -> OpenOption(OpenChoice.IDE, DsRoundedIcons.Code, stringResource(R.string.workspace_file_editor), stringResource(R.string.workspace_file_edit_in_ide), recommended = true)
        // pictures and videos have AntiGem's own viewer and player
        k == FileKind.IMAGE || k == FileKind.VIDEO || k == FileKind.APK || k == FileKind.PDF -> null
        else -> OpenOption(OpenChoice.IDE, DsRoundedIcons.Code, stringResource(R.string.workspace_file_editor), stringResource(R.string.workspace_file_non_text_warning), recommended = false, warn = true)
    }
    val external = OpenOption(
        OpenChoice.EXTERNAL,
        when (k) {
            FileKind.VIDEO -> DsRoundedIcons.Play
            FileKind.AUDIO -> DsRoundedIcons.AudioWave
            FileKind.IMAGE -> DsRoundedIcons.Image
            FileKind.PDF -> DsRoundedIcons.File
            FileKind.APK -> DsRoundedIcons.Package
            else -> DsRoundedIcons.External
        },
        when (k) {
            FileKind.VIDEO -> stringResource(R.string.workspace_file_video_player)
            FileKind.AUDIO -> stringResource(R.string.workspace_file_music_player)
            FileKind.IMAGE -> stringResource(R.string.workspace_file_gallery)
            FileKind.PDF -> stringResource(R.string.workspace_file_pdf_reader)
            FileKind.APK -> stringResource(R.string.workspace_file_install_app)
            FileKind.DOCUMENT -> stringResource(R.string.workspace_file_document_app)
            else -> stringResource(R.string.workspace_file_another_app)
        },
        stringResource(R.string.workspace_file_pick_app),
        recommended = !textual
    )
    val preview = when {
        !allowPreview -> null
        nativeDocumentPreview && (k == FileKind.PDF || FileKinds.extOf(entry.name) == "apk") -> OpenOption(OpenChoice.PREVIEW, DsRoundedIcons.Eye, stringResource(R.string.workspace_file_preview), stringResource(R.string.agclio_artifact_native_preview), recommended = true)
        k == FileKind.MARKDOWN -> OpenOption(OpenChoice.PREVIEW, DsRoundedIcons.Eye, stringResource(R.string.workspace_file_preview), stringResource(R.string.workspace_file_rendered_markdown), recommended = false)
        k == FileKind.VIDEO -> OpenOption(OpenChoice.PREVIEW, DsRoundedIcons.Play, stringResource(R.string.workspace_file_play_agclio), stringResource(R.string.workspace_file_player_features), recommended = true)
        k == FileKind.IMAGE && !textual -> OpenOption(OpenChoice.PREVIEW, DsRoundedIcons.Image, stringResource(R.string.workspace_file_view_agclio), stringResource(R.string.workspace_file_viewer_features), recommended = true)
        FileKinds.isBrowsableArchive(entry.name) -> OpenOption(OpenChoice.PREVIEW, DsRoundedIcons.Package, stringResource(R.string.workspace_file_view_contents), stringResource(R.string.workspace_file_preview_archive), recommended = k == FileKind.ARCHIVE)
        else -> null
    }
    // sending the file to another app is always offered, last
    val share = OpenOption(OpenChoice.SHARE, DsRoundedIcons.Share, stringResource(R.string.workspace_file_share), stringResource(R.string.workspace_file_share_app), recommended = false)
    val list = listOfNotNull(ide, preview, external, share)
    // exactly one recommendation, and it goes first
    val rec = list.firstOrNull { it.recommended } ?: list.first()
    return listOf(rec.copy(recommended = true)) + list.filter { it !== rec }.map { it.copy(recommended = false) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OpenWithSheet(
    entry: ExplorerEntry,
    ideAvailable: Boolean,
    onChoose: (OpenChoice, Boolean) -> Unit,
    onDismiss: () -> Unit,
    contentIsText: Boolean? = null,
    allowPreview: Boolean = true,
    nativeDocumentPreview: Boolean = false,
    onAttach: (() -> Unit)? = null,
) {
    val options = openOptionsFor(entry, ideAvailable, contentIsText, allowPreview, nativeDocumentPreview)
    val ext = FileKinds.extOf(entry.name)
    var expanded by remember(entry.path) { mutableStateOf(false) }
    var rememberIt by remember(entry.path) { mutableStateOf(false) }
    val canRemember = ext.isNotBlank() && entry.kind != FileKind.APK
    val visible = if (expanded) options else options.filterNot { it.warn || it.choice == OpenChoice.SHARE }
    DsBottomSheet(onDismiss = onDismiss, animateContentSize = true) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(horizontal = AgclioDesign.spacing.lg).padding(bottom = AgclioDesign.spacing.xl),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
                EntryIcon(entry, 44.dp, thumbnails = false)
                Column(Modifier.weight(1f)) {
                    Text(entry.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.MiddleEllipsis)
                    val parent = entry.path.substringBeforeLast('/', "")
                    if (parent.isNotBlank()) Text(
                        parent, style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.MiddleEllipsis
                    )
                }
                DsIconButton(
                    icon = if (expanded) DsRoundedIcons.Up else DsRoundedIcons.More,
                    label = stringResource(if (expanded) R.string.agent_tool_call_card_collapse else R.string.text_selection_more),
                    onClick = { expanded = !expanded; if (!expanded) rememberIt = false }
                )
            }
            Column(Modifier.fillMaxWidth()) {
                visible.forEachIndexed { index, option ->
                    if (index > 0) DsInsetDivider()
                    DsSettingsRow(
                        title = option.title,
                        subtitle = if (option.warn || expanded) option.subtitle else null,
                        leading = {
                            Icon(
                                option.icon,
                                contentDescription = null,
                                tint = if (option.warn) MaterialTheme.colorScheme.error else DsRoundedIcons.foreground(),
                                modifier = Modifier.size(DsRoundedIcons.settingsSize),
                            )
                        },
                        trailingText = if (option.recommended) stringResource(R.string.explorer_dialogs_recommended) else null,
                        onClick = { onChoose(option.choice, rememberIt && canRemember && option.choice != OpenChoice.SHARE) },
                    )
                }
                onAttach?.let { attach ->
                    if (visible.isNotEmpty()) DsInsetDivider()
                    DsSettingsRow(
                        title = stringResource(R.string.agclio_attachment_add_to_chat),
                        icon = DsRoundedIcons.Attachment,
                        onClick = attach,
                    )
                }
                if (expanded && canRemember) {
                    DsInsetDivider()
                    DsSettingsRow(
                        title = stringResource(R.string.explorer_dialogs_always_open_files_this_way, ext),
                        trailing = { DsSwitch(checked = rememberIt, onCheckedChange = { rememberIt = it }) },
                        onClick = { rememberIt = !rememberIt },
                    )
                }
            }
        }
    }
}
