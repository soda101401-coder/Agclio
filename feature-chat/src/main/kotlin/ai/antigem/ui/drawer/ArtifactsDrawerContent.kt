package ai.antigem.ui.drawer

import ai.antigem.core.resources.R
import ai.antigem.domain.model.ArtifactSnapshot
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.components.ArtifactDownloadHelper
import ai.antigem.ui.components.AttachmentTypeBadge
import ai.antigem.ui.components.FullScreenImageDialog
import ai.antigem.ui.components.LocalFileLinkHandler
import ai.antigem.ui.components.LocalSnackbarHostState
import ai.antigem.ui.components.MediaDownloadCircleButton
import ai.antigem.ui.components.MediaDownloadState
import ai.antigem.ui.components.buildAgclioImageRequest
import ai.antigem.ui.components.rememberMarkdownMediaSource
import ai.antigem.ui.designsystem.DsActivityIndicator
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSheetScrollColumn
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsSurfaceRimTier
import ai.antigem.ui.designsystem.dsElasticPress
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsSurfaceInnerRim
import android.text.format.Formatter
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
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

    var selectedImageForPreview by remember { mutableStateOf<Pair<String, String>?>(null) }

    val (mediaArtifacts, docArtifacts) = remember(artifacts) {
        artifacts.partition { isImageArtifact(it) }
    }
    val showSectionHeaders = docArtifacts.isNotEmpty() && mediaArtifacts.isNotEmpty()

    Column(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(max = 580.dp)
            .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp, bottom = AgclioDesign.spacing.md),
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
                size = 34.dp,
                iconSize = 17.dp
            )
        }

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
            DsSheetScrollColumn(
                modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(bottom = AgclioDesign.spacing.xl),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.lg)
            ) {
                if (mediaArtifacts.isNotEmpty()) {
                    ArtifactMediaGridSection(
                        header = if (showSectionHeaders) stringResource(R.string.artifacts_drawer_section_media) else null,
                        items = mediaArtifacts,
                        onOpen = { resolvedUrl, title ->
                            if (!canInteract()) return@ArtifactMediaGridSection
                            selectedImageForPreview = resolvedUrl to title
                        },
                        onDownload = { artifact ->
                            if (!canInteract()) return@ArtifactMediaGridSection
                            ArtifactDownloadHelper.downloadArtifact(
                                context = context,
                                artifact = artifact,
                                coroutineScope = coroutineScope,
                                snackbarHostState = snackbarHostState
                            )
                        }
                    )
                }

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
            }
        }
    }

    selectedImageForPreview?.let { (resolvedUrl, title) ->
        FullScreenImageDialog(
            imageUrl = resolvedUrl,
            title = title,
            onDismiss = { selectedImageForPreview = null }
        )
    }
}

@Composable
private fun ArtifactMediaGridSection(
    header: String?,
    items: List<ArtifactSnapshot>,
    onOpen: (resolvedUrl: String, title: String) -> Unit,
    onDownload: (ArtifactSnapshot) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        if (!header.isNullOrBlank()) {
            Text(
                text = header,
                style = AgclioDesign.typography.sectionTitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp, bottom = AgclioDesign.spacing.sm)
            )
        }
        val rows = remember(items) { items.chunked(2) }
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            rows.forEachIndexed { rowIndex, rowItems ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    rowItems.forEachIndexed { colIndex, artifact ->
                        val mediaIndex = rowIndex * 2 + colIndex + 1
                        ArtifactMediaTile(
                            artifact = artifact,
                            mediaIndex = mediaIndex,
                            onOpen = onOpen,
                            onDownload = { onDownload(artifact) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                    if (rowItems.size == 1) {
                        Spacer(modifier = Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun ArtifactMediaTile(
    artifact: ArtifactSnapshot,
    mediaIndex: Int,
    onOpen: (resolvedUrl: String, title: String) -> Unit,
    onDownload: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val isDark = isAppInDarkTheme()
    val rawUri = artifact.absoluteUri.ifBlank { artifact.name }
    val receipts by ArtifactDownloadHelper.receipts.collectAsStateWithLifecycle()
    val dlKey = ArtifactDownloadHelper.downloadKey("artifact", rawUri, artifact.name)
    val receipt = receipts[dlKey]
    val downloadState = receipt?.state ?: MediaDownloadState.IDLE
    val sourceResult by rememberMarkdownMediaSource(rawUri)
    val resolvedSource = sourceResult?.getOrNull()?.takeIf { it.isNotBlank() }

    var retryNonce by remember(resolvedSource) { mutableIntStateOf(0) }
    val imageRequest = remember(context, resolvedSource, retryNonce) {
        resolvedSource?.let {
            buildAgclioImageRequest(
                context = context,
                source = it,
                crossfade = true,
                retryNonce = retryNonce,
            )
        }
    }
    var isLoading by remember(resolvedSource, retryNonce, imageRequest) {
        mutableStateOf(imageRequest != null || sourceResult == null)
    }
    var isError by remember(resolvedSource, retryNonce, imageRequest) {
        mutableStateOf(false)
    }

    val rawFileName = remember(artifact.name, artifact.absoluteUri) {
        artifact.name.ifBlank { artifact.absoluteUri }.substringAfterLast("/").substringBefore("?")
    }
    val baseNameNoExt = rawFileName.substringBeforeLast(".")
    val isAutoGeneratedMedia = GENERATED_MEDIA_NAME_REGEX.matches(baseNameNoExt)
    val displayTitle = if (isAutoGeneratedMedia) {
        stringResource(R.string.artifacts_drawer_generated_image, mediaIndex)
    } else {
        rawFileName
    }
    val appContext = context.applicationContext
    val fileSizeText by produceState<String?>(initialValue = null, artifact.absoluteUri, artifact.name) {
        value = withContext(Dispatchers.IO) { resolveLocalArtifactSize(appContext, artifact) }
    }

    val tileShape = RoundedCornerShape(16.dp)
    val placeholderBg = if (isDark) {
        scheme.surfaceContainerHigh
    } else {
        scheme.surfaceVariant.copy(alpha = 0.55f)
    }

    Box(
        modifier = modifier
            .aspectRatio(4f / 3f)
            .dsElasticPress(highlightShape = tileShape)
            .clip(tileShape)
            .background(placeholderBg)
            .dsSurfaceInnerRim(shape = tileShape, tier = DsSurfaceRimTier.TACTILE)
            .clickable {
                if (isError) {
                    retryNonce++
                } else {
                    onOpen(resolvedSource ?: rawUri, displayTitle)
                }
            }
    ) {
        if (imageRequest != null) {
            AsyncImage(
                model = imageRequest,
                contentDescription = displayTitle,
                contentScale = ContentScale.Crop,
                onLoading = {
                    isLoading = true
                    isError = false
                },
                onSuccess = {
                    isLoading = false
                    isError = false
                },
                onError = {
                    isLoading = false
                    isError = true
                },
                modifier = Modifier.fillMaxSize()
            )
        }

        if (isLoading && !isError) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                DsActivityIndicator(
                    color = scheme.onSurfaceVariant,
                    diameter = 18.dp,
                    delayMillis = 0,
                )
            }
        } else if (isError || (sourceResult != null && imageRequest == null)) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Icon(
                    imageVector = DsRoundedIcons.Image,
                    contentDescription = null,
                    tint = scheme.onSurfaceVariant.copy(alpha = 0.72f),
                    modifier = Modifier.size(24.dp)
                )
            }
        }

        // Bottom soft readability scrim with title & size
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            Color.Transparent,
                            Color.Black.copy(alpha = 0.62f),
                        )
                    )
                )
                .padding(horizontal = 10.dp, vertical = 8.dp)
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = displayTitle,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                fileSizeText?.takeIf { it.isNotBlank() }?.let { sizeText ->
                    Text(
                        text = sizeText,
                        fontSize = 10.sp,
                        color = Color.White.copy(alpha = 0.78f),
                        maxLines = 1,
                    )
                }
            }
        }

        // Floating dark-glass circular download button at TopEnd with live state
        val dlInteractive = downloadState != MediaDownloadState.DOWNLOADING
        val dlBg = when (downloadState) {
            MediaDownloadState.DONE -> AppColors.success.copy(alpha = 0.88f)
            MediaDownloadState.DOWNLOADING -> Color.Black.copy(alpha = 0.66f)
            MediaDownloadState.IDLE -> Color.Black.copy(alpha = 0.54f)
        }
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(7.dp)
                .size(30.dp)
                .dsElasticPress(enabled = dlInteractive, highlightShape = CircleShape)
                .clip(CircleShape)
                .background(dlBg)
                .border(0.75.dp, Color.White.copy(alpha = 0.26f), CircleShape)
                .clickable(enabled = dlInteractive) {
                    if (downloadState == MediaDownloadState.DONE) {
                        receipt?.saved?.let { ArtifactDownloadHelper.openSavedArtifact(context, it) }
                            ?: onDownload()
                    } else {
                        onDownload()
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            when (downloadState) {
                MediaDownloadState.DOWNLOADING -> DsActivityIndicator(
                    color = Color.White,
                    diameter = 13.dp,
                    delayMillis = 0,
                )
                MediaDownloadState.DONE -> Icon(
                    imageVector = DsRoundedIcons.Check,
                    contentDescription = stringResource(R.string.artifact_download_open),
                    tint = Color.White,
                    modifier = Modifier.size(15.dp),
                )
                MediaDownloadState.IDLE -> Icon(
                    imageVector = DsRoundedIcons.Download,
                    contentDescription = stringResource(R.string.artifacts_drawer_content_download_to_downloads),
                    tint = Color.White,
                    modifier = Modifier.size(15.dp),
                )
            }
        }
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
                modifier = Modifier.padding(start = 4.dp, bottom = AgclioDesign.spacing.sm)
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
                        DsInsetDivider(startIndent = 66.dp)
                    }
                    ArtifactObjectRow(
                        artifact = artifact,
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
    onOpen: () -> Unit,
    onDownload: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val rawUri = artifact.absoluteUri.ifBlank { artifact.name }
    val receipts by ArtifactDownloadHelper.receipts.collectAsStateWithLifecycle()
    val dlKey = ArtifactDownloadHelper.downloadKey("artifact", rawUri, artifact.name)
    val receipt = receipts[dlKey]
    val downloadState = receipt?.state ?: MediaDownloadState.IDLE
    val isPlan = artifact.name.contains("plan", ignoreCase = true) || artifact.absoluteUri.contains("plan", ignoreCase = true)
    val isWalkthrough = artifact.name.contains("walkthrough", ignoreCase = true) || artifact.absoluteUri.contains("walkthrough", ignoreCase = true)

    val rawFileName = remember(artifact.name, artifact.absoluteUri) {
        artifact.name.ifBlank { artifact.absoluteUri }.substringAfterLast("/").substringBefore("?")
    }
    val extension = remember(rawFileName) {
        rawFileName.substringAfterLast(".", "").uppercase().takeIf { it.length in 1..6 }
    }
    val appContext = context.applicationContext
    val fileSizeText by produceState<String?>(initialValue = null, artifact.absoluteUri, artifact.name) {
        value = withContext(Dispatchers.IO) { resolveLocalArtifactSize(appContext, artifact) }
    }

    val baseNameNoExt = rawFileName.substringBeforeLast(".")
    val displayTitle = when {
        isPlan -> stringResource(R.string.main_ui_implementation_plan)
        isWalkthrough -> stringResource(R.string.main_ui_walkthrough)
        baseNameNoExt.isNotBlank() -> baseNameNoExt
            .replace("_", " ")
            .replace("-", " ")
            .split(" ")
            .filter { it.isNotBlank() }
            .joinToString(" ") { word -> word.replaceFirstChar { it.uppercase() } }
        else -> rawFileName
    }

    val sizeText = fileSizeText
    val subtitleText = remember(extension, sizeText, rawFileName, displayTitle) {
        buildList {
            if (!extension.isNullOrBlank()) add(extension)
            if (!sizeText.isNullOrBlank()) add(sizeText)
        }.joinToString(" · ").ifBlank {
            rawFileName.takeIf { it.isNotBlank() && !it.equals(displayTitle, ignoreCase = true) }.orEmpty()
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .dsElasticPress()
            .clickable { onOpen() }
            .padding(start = 14.dp, end = 12.dp, top = 10.dp, bottom = 10.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 44.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            AttachmentTypeBadge(
                name = artifact.name,
                uri = artifact.absoluteUri,
                size = 40.dp,
            )

            Spacer(modifier = Modifier.width(12.dp))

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
                if (subtitleText.isNotBlank()) {
                    Text(
                        text = subtitleText,
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Spacer(modifier = Modifier.width(AgclioDesign.spacing.sm))
            MediaDownloadCircleButton(
                state = downloadState,
                enabled = true,
                onClick = {
                    if (downloadState == MediaDownloadState.DONE) {
                        receipt?.saved?.let { ArtifactDownloadHelper.openSavedArtifact(context, it) }
                            ?: onDownload()
                    } else {
                        onDownload()
                    }
                },
                contentDescription = stringResource(
                    if (downloadState == MediaDownloadState.DONE) R.string.artifact_download_open
                    else R.string.artifacts_drawer_content_download_to_downloads
                ),
            )
        }

        if (artifact.summary.isNotBlank()) {
            Spacer(modifier = Modifier.height(AgclioDesign.spacing.xs))
            Text(
                text = artifact.summary,
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 52.dp, end = 8.dp)
            )
        }
    }
}

private fun resolveLocalArtifactSize(context: android.content.Context, artifact: ArtifactSnapshot): String? {
    val rawUri = artifact.absoluteUri.ifBlank { artifact.name }
    val localFile = when {
        rawUri.startsWith("file://") -> File(rawUri.removePrefix("file://"))
        rawUri.startsWith("/") -> File(rawUri)
        else -> null
    }
    val size = localFile?.takeIf { it.isFile }?.length() ?: 0L
    return if (size > 0L) Formatter.formatShortFileSize(context, size) else null
}

private fun isImageArtifact(artifact: ArtifactSnapshot): Boolean {
    val cleanName = artifact.name.substringBefore('?').substringBefore('#').lowercase()
    val cleanUri = artifact.absoluteUri.substringBefore('?').substringBefore('#').lowercase()
    val exts = listOf(".png", ".jpg", ".jpeg", ".webp", ".gif", ".bmp", ".heic", ".heif", ".avif")
    return exts.any { cleanName.endsWith(it) || cleanUri.endsWith(it) }
}
