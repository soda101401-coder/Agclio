package ai.antigem.ui.drawer

import ai.antigem.ui.designsystem.dsSurfaceInnerRim
import ai.antigem.ui.designsystem.DsSurfaceRimTier
import ai.antigem.core.resources.R
import ai.antigem.ui.components.AttachmentTypeBadge
import ai.antigem.ui.components.attachmentThumbnailChrome
import ai.antigem.domain.model.ArtifactSnapshot
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.ArtifactDownloadHelper
import ai.antigem.ui.components.FullScreenImageDialog
import ai.antigem.ui.components.LocalFileLinkHandler
import ai.antigem.ui.components.LocalSnackbarHostState
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.dsGroupedCardColor
import android.text.format.Formatter
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.SubcomposeAsyncImage
import coil.request.ImageRequest
import java.io.File

private val GENERATED_MEDIA_NAME_REGEX = Regex("^media_\\d+_[0-9a-fA-F]+$", RegexOption.IGNORE_CASE)

@Composable
fun ArtifactsDrawerContent(
    artifacts: List<ArtifactSnapshot>,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    canInteract: () -> Boolean = { true },
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val snackbarHostState = LocalSnackbarHostState.current
    val fileLinkHandler = LocalFileLinkHandler.current

    var selectedImageForPreview by remember { mutableStateOf<ArtifactSnapshot?>(null) }

    val (mediaArtifacts, docArtifacts) = remember(artifacts) {
        artifacts.partition { isImageArtifact(it) }
    }
    val showSectionHeaders = docArtifacts.isNotEmpty() && mediaArtifacts.isNotEmpty()

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
            .padding(top = AgclioDesign.spacing.screenHorizontal, bottom = AgclioDesign.spacing.lg)
    ) {
        // V1 compact card header: pageTitle + numeric count pill + close circle button
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
            ) {
                Text(
                    text = stringResource(R.string.artifacts_drawer_content_artifacts),
                    style = AgclioDesign.typography.pageTitle,
                    color = MaterialTheme.colorScheme.onSurface
                )
                DsStatusPill(label = artifacts.size.toString(), numeric = true)
            }

            DsCircleIconButton(
                icon = DsRoundedIcons.Close,
                contentDescription = stringResource(R.string.accounts_ui_close),
                onClick = onClose,
                size = 36.dp,
                iconSize = 18.dp
            )
        }

        Spacer(modifier = Modifier.height(AgclioDesign.spacing.md))

        if (artifacts.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = AgclioDesign.spacing.xxl),
                contentAlignment = Alignment.Center
            ) {
                DsEmptyState(
                    icon = DsIconKind.Folder.vector,
                    title = stringResource(R.string.artifacts_drawer_content_no_artifacts_generated_yet),
                    subtitle = stringResource(R.string.artifacts_drawer_content_plans_walkthroughs_and_generated_images_will_appear)
                )
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
            ) {
                if (docArtifacts.isNotEmpty()) {
                    ArtifactGroupSection(
                        header = if (showSectionHeaders) stringResource(R.string.artifacts_drawer_section_documents) else null,
                        items = docArtifacts,
                        onOpen = { artifact ->
                            if (!canInteract()) return@ArtifactGroupSection
                            val uri = artifact.absoluteUri.ifBlank { artifact.name }
                            fileLinkHandler.onOpenFile(uri)
                        },
                        onDownload = { artifact ->
                            if (!canInteract()) return@ArtifactGroupSection
                            ArtifactDownloadHelper.downloadArtifact(
                                context = context,
                                artifact = artifact,
                                coroutineScope = coroutineScope,
                                snackbarHostState = snackbarHostState
                            )
                        }
                    )
                }

                if (mediaArtifacts.isNotEmpty()) {
                    ArtifactGroupSection(
                        header = if (showSectionHeaders) stringResource(R.string.artifacts_drawer_section_media) else null,
                        items = mediaArtifacts,
                        onOpen = { artifact ->
                            if (!canInteract()) return@ArtifactGroupSection
                            selectedImageForPreview = artifact
                        },
                        onDownload = { artifact ->
                            if (!canInteract()) return@ArtifactGroupSection
                            ArtifactDownloadHelper.downloadArtifact(
                                context = context,
                                artifact = artifact,
                                coroutineScope = coroutineScope,
                                snackbarHostState = snackbarHostState
                            )
                        }
                    )
                }
            }
        }
    }

    selectedImageForPreview?.let { imgArtifact ->
        FullScreenImageDialog(
            imageUrl = imgArtifact.absoluteUri.ifBlank { imgArtifact.name },
            title = imgArtifact.name,
            onDismiss = { selectedImageForPreview = null }
        )
    }
}

@Composable
private fun ArtifactGroupSection(
    header: String?,
    items: List<ArtifactSnapshot>,
    onOpen: (ArtifactSnapshot) -> Unit,
    onDownload: (ArtifactSnapshot) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        if (!header.isNullOrBlank()) {
            Text(
                text = header,
                style = AgclioDesign.typography.sectionTitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 6.dp, bottom = AgclioDesign.spacing.sm)
            )
        }
        val groupShape = RoundedCornerShape(AgclioDesign.radii.cardGroup)
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .dsSurfaceInnerRim(shape = groupShape, tier = DsSurfaceRimTier.TACTILE),
            shape = groupShape,
            color = dsGroupedCardColor(),
            border = null,
            tonalElevation = AgclioDesign.elevation.flat
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                items.forEachIndexed { index, artifact ->
                    if (index > 0) {
                        DsInsetDivider(startIndent = 74.dp)
                    }
                    ArtifactObjectRow(
                        artifact = artifact,
                        mediaIndex = index + 1,
                        onOpen = { onOpen(artifact) },
                        onDownload = { onDownload(artifact) }
                    )
                }
            }
        }
    }
}

@Composable
private fun ArtifactObjectRow(
    artifact: ArtifactSnapshot,
    mediaIndex: Int,
    onOpen: () -> Unit,
    onDownload: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val isImage = isImageArtifact(artifact)
    val isPlan = artifact.name.contains("plan", ignoreCase = true) || artifact.absoluteUri.contains("plan", ignoreCase = true)
    val isWalkthrough = artifact.name.contains("walkthrough", ignoreCase = true) || artifact.absoluteUri.contains("walkthrough", ignoreCase = true)

    val rawFileName = remember(artifact.name, artifact.absoluteUri) {
        val candidate = artifact.name.ifBlank { artifact.absoluteUri }.substringAfterLast("/").substringBefore("?")
        candidate
    }
    val extension = remember(rawFileName) {
        rawFileName.substringAfterLast(".", "").uppercase().takeIf { it.length in 1..6 }
    }
    val fileSizeText = remember(artifact.absoluteUri, artifact.name) {
        val rawUri = artifact.absoluteUri.ifBlank { artifact.name }
        val localFile = when {
            rawUri.startsWith("file://") -> File(rawUri.removePrefix("file://"))
            rawUri.startsWith("/") -> File(rawUri)
            else -> null
        }
        localFile?.takeIf { it.isFile && it.length() > 0L }?.let {
            Formatter.formatShortFileSize(context, it.length())
        }
    }

    val baseNameNoExt = rawFileName.substringBeforeLast(".")
    val isAutoGeneratedMedia = isImage && GENERATED_MEDIA_NAME_REGEX.matches(baseNameNoExt)

    val displayTitle = when {
        isPlan -> stringResource(R.string.main_ui_implementation_plan)
        isWalkthrough -> stringResource(R.string.main_ui_walkthrough)
        isAutoGeneratedMedia -> stringResource(R.string.artifacts_drawer_generated_image, mediaIndex)
        baseNameNoExt.isNotBlank() -> baseNameNoExt
            .replace("_", " ")
            .replace("-", " ")
            .split(" ")
            .filter { it.isNotBlank() }
            .joinToString(" ") { word -> word.replaceFirstChar { it.uppercase() } }
        else -> rawFileName
    }

    val secondaryMeta = remember(fileSizeText, rawFileName, displayTitle, isAutoGeneratedMedia) {
        when {
            !fileSizeText.isNullOrBlank() -> fileSizeText
            !isAutoGeneratedMedia && rawFileName.isNotBlank() && !rawFileName.equals(displayTitle, ignoreCase = true) -> rawFileName
            else -> null
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clickable { onOpen() }
            .padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 10.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (isImage) {
                val rawUri = artifact.absoluteUri.ifBlank { artifact.name }
                val resolvedModel = if (rawUri.startsWith("file://")) File(rawUri.removePrefix("file://")) else rawUri
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .attachmentThumbnailChrome(),
                    contentAlignment = Alignment.Center
                ) {
                    val fallback: @Composable () -> Unit = {
                        Icon(
                            imageVector = DsRoundedIcons.Image,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    SubcomposeAsyncImage(
                        model = ImageRequest.Builder(context)
                            .data(resolvedModel)
                            .crossfade(true)
                            .build(),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        loading = { fallback() },
                        error = { fallback() },
                        modifier = Modifier.fillMaxSize()
                    )
                }
            } else {
                if (isPlan) {
                    val icon = DsRoundedIcons.Agent
                    val iconShape = RoundedCornerShape(12.dp)
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(iconShape)
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                            .border(
                                AgclioDesign.borders.hairline,
                                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                                iconShape
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                } else {
                    AttachmentTypeBadge(name = artifact.name, uri = artifact.absoluteUri, size = 44.dp)
                }
            }

            Spacer(modifier = Modifier.width(AgclioDesign.spacing.md))

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = displayTitle,
                    style = AgclioDesign.typography.rowTitle,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (extension != null || secondaryMeta != null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (extension != null) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(5.dp))
                                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                    .padding(horizontal = 5.dp, vertical = 1.dp)
                            ) {
                                Text(
                                    text = extension,
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                        if (secondaryMeta != null) {
                            Text(
                                text = secondaryMeta,
                                style = AgclioDesign.typography.rowSubtitle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            DsIconButton(
                icon = DsIconKind.Download.vector,
                label = stringResource(R.string.artifacts_drawer_content_download_to_downloads),
                onClick = onDownload,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                iconSize = 20.dp,
                modifier = Modifier.size(AgclioDesign.sizes.touchTarget)
            )
        }

        if (artifact.summary.isNotBlank()) {
            Spacer(modifier = Modifier.height(AgclioDesign.spacing.sm))
            Text(
                text = artifact.summary,
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 60.dp, end = 8.dp)
            )
        }
    }
}

private fun isImageArtifact(artifact: ArtifactSnapshot): Boolean {
    val str = "${artifact.name} ${artifact.absoluteUri}".lowercase()
    return str.endsWith(".png") || str.endsWith(".jpg") || str.endsWith(".jpeg") ||
            str.endsWith(".webp") || str.endsWith(".gif") || str.endsWith(".bmp") ||
            str.contains(".png?") || str.contains(".jpg?") || str.contains(".jpeg?")
}
