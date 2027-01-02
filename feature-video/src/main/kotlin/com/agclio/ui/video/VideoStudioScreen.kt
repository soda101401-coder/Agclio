package com.agclio.ui.video

import com.agclio.core.resources.R
import androidx.compose.ui.res.stringResource
import com.agclio.ui.designsystem.DsWorkspaceTopBar
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.localTeamHosts
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agclio.core.video.AspectRatio
import com.agclio.core.video.AssetKind
import com.agclio.core.video.CaptionBackgroundStyle
import com.agclio.core.video.CaptionPreset
import com.agclio.core.video.CropFitMode
import com.agclio.core.video.ShotEntryStatus
import com.agclio.core.video.TokenKind
import com.agclio.ui.designsystem.DsMorphSwapStyle
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSegmentedContent
import com.agclio.ui.designsystem.DsSlidingSelector
import com.agclio.ui.designsystem.DsSlidingSelectorSize
import com.agclio.core.video.VideoBridgeClient
import com.agclio.core.video.VideoStudioPipeline
import com.agclio.data.local.AgentPersistentStorage
import com.agclio.data.local.AppVoiceModels
import com.agclio.data.local.LocalVoiceInstallTarget
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsBlockScanIndicator
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsCard
import com.agclio.ui.designsystem.DsEdge
import com.agclio.ui.designsystem.DsLoadingState
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsTopBarIconButton
import com.agclio.ui.designsystem.dsEdgeMaterial
import com.agclio.ui.designsystem.dsGroupedCardColor
import com.agclio.ui.designsystem.dsOpacityPressFeedback
import com.agclio.ui.designsystem.dsTopEdgeMaterial
import java.util.Locale
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.components.ChatToastType

/**
 * Thin Jetpack Compose UI shell for Agclio Video Studio.
 * All editing plans, versioning, and MCP synchronization live in Rust `local-bridge`;
 * hardware preview and export run locally via Media3.
 */
@Composable
fun VideoStudioScreen(
    isVisible: Boolean,
    onNavigateBack: () -> Unit,
    onAskAiToEdit: ((String, com.agclio.core.video.VideoStudioProjectHandoff.Request?) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val controller = remember(context, scope) { VideoStudioController(context, scope) }
    val state = controller.state
    val localVoiceState by AppVoiceModels.state.collectAsStateWithLifecycle()
    val profile by remember(context) { AgentPersistentStorage.observeActiveProfile(context) }.collectAsStateWithLifecycle(initialValue = null)
    var seekRequestMs by remember(state.sourceUri, state.plan?.planId, state.activeVersion) { mutableStateOf<VideoSeekRequest?>(null) }

    LaunchedEffect(Unit) {
        AppVoiceModels.check(context)
    }

    LaunchedEffect(isVisible, profile, state.plan?.planId) {
        controller.onProfileChanged(profile)
        if (isVisible) {
            controller.refreshPersonalBgms(syncToBridge = true)
            val requested = profile?.let { com.agclio.core.video.VideoStudioProjectHandoff.consume(it) }
            if (requested != null) {
                controller.openSession(com.agclio.core.video.VideoBridgeClient.SessionSummary(requested.planId))
            } else if (controller.state.plan != null) {
                controller.refreshActiveSession()
            } else {
                controller.loadRecentSessions()
            }
        }
    }

    val liveHost by RustPublicServices.localTeamHosts.collectAsStateWithLifecycle()
    val busy = state.isBusyIngesting || state.isApplyingPatch || state.isSeparatingStems
    LaunchedEffect(isVisible, profile, state.plan?.planId, liveHost?.generation, busy) {
        val planId = state.plan?.planId ?: return@LaunchedEffect
        val generation = liveHost?.generation ?: return@LaunchedEffect
        if (!isVisible || busy || controller.sessionScope?.profile != profile) return@LaunchedEffect
        // No repeated plan fetch on frame updates. Refresh from the canonical Rust plan only
        // when the scoped host announces a different active version (including undo).
        com.agclio.core.video.VideoLivePreviewBridge.observe(context, generation, planId)
            .map { it?.version }.distinctUntilChanged().collect { version ->
                if (version != null && version > 0 && version != controller.state.activeVersion) {
                    controller.refreshActiveSession()
                }
            }
    }

    LaunchedEffect(state.syncBannerMessage) {
        val msg = state.syncBannerMessage
        if (!msg.isNullOrBlank()) {
            AppToastHelper.showToast(msg, if (state.previewEngine == PreviewRenderEngine.EXOPLAYER_COMPAT) ChatToastType.INFO else ChatToastType.SUCCESS)
            controller.dismissSyncBanner()
        }
    }

    val openVideoLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            controller.ingestVideo(uri)
        }
    }
    val addVideoAssetLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) controller.addAuxiliaryAsset(uri, AssetKind.VIDEO)
    }
    val addAudioAssetLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) controller.addAuxiliaryAsset(uri, AssetKind.AUDIO)
    }
    val importBgmMediaLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) controller.importPersonalBgm(uri)
    }
    val addImageAssetLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) controller.addAuxiliaryAsset(uri, AssetKind.IMAGE)
    }
    val pickCoverImageLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) controller.setCoverCustomImage(uri)
    }
    val importFontLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) controller.importCaptionFont(uri)
    }
    val importVoiceoverLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) controller.addAuxiliaryAsset(uri, AssetKind.AUDIO, useAsVoiceover = true)
    }

    val launchPicker = { openVideoLauncher.launch(arrayOf("video/*")) }
    val pageBg = MaterialTheme.colorScheme.background

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(pageBg),
    ) {
        // Frosted top bar aligned with Agclio V1 chrome
        VideoStudioTopBar(
            state = state,
            onBack = onNavigateBack,
            onOpenDrafts = { controller.openSheet(VideoStudioSheet.DRAFTS) },
            onOpenTrendBrowser = { controller.openSheet(VideoStudioSheet.TREND_BROWSER) },
            onUndo = controller::undoVersion,
            onOpenExport = { controller.openSheet(VideoStudioSheet.EXPORT) },
        )

        // Error banner when present
        if (!state.errorMessage.isNullOrBlank()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = AgclioDesign.spacing.xs),
            ) {
                DsCard(
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    contentPadding = PaddingValues(AgclioDesign.spacing.md),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = state.errorMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.weight(1f),
                        )
                        DsButton(
                            text = stringResource(R.string.video_studio_close),
                            onClick = controller::clearError,
                            kind = DsButtonKind.TEXT,
                            size = DsButtonSize.COMPACT,
                        )
                    }
                }
            }
        }

        // Main content area
        when {
            state.isBusyIngesting -> {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = AgclioDesign.spacing.screenHorizontal),
                    contentAlignment = Alignment.Center,
                ) {
                    val stageLabel = when (state.ingestStage) {
                        VideoStudioPipeline.IngestStage.Probing -> stringResource(R.string.video_studio_ingest_probing)
                        VideoStudioPipeline.IngestStage.ExtractingAudio -> stringResource(R.string.video_studio_ingest_extracting_audio)
                        VideoStudioPipeline.IngestStage.Transcribing -> stringResource(R.string.video_studio_ingest_transcribing)
                        VideoStudioPipeline.IngestStage.Planning -> stringResource(R.string.video_studio_ingest_planning)
                        null -> stringResource(R.string.video_studio_ingest_processing)
                    }
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
                    ) {
                        DsLoadingState(
                            label = stageLabel,
                            subtitle = stringResource(R.string.video_studio_ingest_zero_copy_subtitle),
                        )
                        DsButton(
                            text = stringResource(R.string.video_studio_cancel_import),
                            onClick = controller::cancelIngest,
                            kind = DsButtonKind.SECONDARY,
                            size = DsButtonSize.COMPACT,
                        )
                    }
                }
            }

            state.plan == null || state.sourceUri == null -> {
                VideoEmptyImportStage(
                    localAsrReady = localVoiceState.hasModel,
                    cloudAsrConfigured = state.hasCloudAsrConfig,
                    preferCloudAsr = state.preferCloudAsr,
                    recentSessions = state.recentSessions,
                    onResumeSession = controller::openSession,
                    onOpenDrafts = { controller.openSheet(VideoStudioSheet.DRAFTS) },
                    onPickVideo = launchPicker,
                    onOpenLinkImport = { controller.openSheet(VideoStudioSheet.LINK_IMPORT) },
                    onOpenTrendBrowser = { controller.openSheet(VideoStudioSheet.TREND_BROWSER) },
                    onOpenAsrConfig = { controller.openSheet(VideoStudioSheet.ASR_CONFIG) },
                    modifier = Modifier.weight(1f),
                )
            }

            else -> {
                val activePlan = state.plan
                val activeUri = state.sourceUri
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = AgclioDesign.spacing.screenHorizontal),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
                ) {
                    key(activeUri, activePlan.planId) {
                    VideoPreviewStage(
                        sourceUri = activeUri,
                        plan = activePlan,
                        currentSourceMs = state.currentSourceMs,
                        currentOutputMs = state.currentOutputMs,
                        isPlaying = state.isPlaying,
                        isVisible = isVisible,
                        isComparingOriginal = state.isComparingOriginal,
                        showSafeZone = state.showSafeZone,
                        seekRequestMs = seekRequestMs,
                        onSeekConsumed = { seekRequestMs = null },
                        onComparingChanged = controller::setComparingOriginal,
                        onPlaybackTick = { sourceMs, outputMs, playing -> controller.updatePlaybackState(activePlan.planId, activePlan.version, activeUri, sourceMs, outputMs, playing) },
                        previewEngine = state.previewEngine,
                        onFallbackToCompat = { reason -> controller.fallbackPreviewToCompat(activePlan.planId, activePlan.version, activeUri, reason) },
                        modifier = Modifier.weight(0.46f),
                    )
                    }

                    VideoCompactTimeline(
                        plan = activePlan,
                        currentSourceMs = state.currentSourceMs,
                        currentOutputMs = state.currentOutputMs,
                        isComparingOriginal = state.isComparingOriginal,
                        onSeekToSourceMs = { seekRequestMs = VideoSeekRequest.Source(it) },
                    )

                    val shotCount = state.shotSheet?.entries?.size ?: 0
                    val anchoredTokenIds = remember(activePlan, state.shotSheet) {
                        VideoStudioUiLogic.anchoredTokenIds(activePlan, state.shotSheet)
                    }
                    DsSlidingSelector(
                        options = listOf(
                            DsSegmentOption(VideoStudioWorkspaceTab.TRANSCRIPT, stringResource(R.string.video_studio_tab_transcript)),
                            DsSegmentOption(
                                VideoStudioWorkspaceTab.STORYBOARD,
                                if (shotCount > 0) stringResource(R.string.video_studio_tab_shots_count, shotCount) else stringResource(R.string.video_studio_tab_shots),
                            ),
                        ),
                        selected = state.workspaceTab,
                        onSelect = controller::setWorkspaceTab,
                        modifier = Modifier.fillMaxWidth(),
                        equalWidth = true,
                        size = DsSlidingSelectorSize.Slim,
                    )

                    DsSegmentedContent(
                        selected = state.workspaceTab,
                        indexOf = { it.ordinal },
                        style = DsMorphSwapStyle.SCALE_MORPH,
                        modifier = Modifier
                            .weight(0.54f)
                            .fillMaxWidth(),
                        label = "video_studio_workspace_tab",
                    ) { tab ->
                        when (tab) {
                            VideoStudioWorkspaceTab.TRANSCRIPT -> {
                                VideoTranscriptPanel(
                                    plan = activePlan,
                                    filter = state.transcriptFilter,
                                    currentSourceMs = state.currentSourceMs,
                                    audioSkippedReason = state.audioSkippedReason,
                                    quotedTokenIds = state.quotedTokenIds,
                                    anchoredTokenIds = anchoredTokenIds,
                                    onFilterChange = controller::setTranscriptFilter,
                                    onTokenSeek = { seekRequestMs = VideoSeekRequest.Source(it) },
                                    onToggleTokenCut = controller::toggleTokenCut,
                                    onToggleQuoteToken = controller::toggleQuoteToken,
                                    onClearQuotedTokens = controller::clearQuotedTokens,
                                    onAskAiWithQuotes = { controller.openSheet(VideoStudioSheet.AI_EDIT) },
                                    onReplaceTerm = controller::replaceTranscriptTerm,
                                    onRestoreFillers = controller::restoreAllFillers,
                                    onResetEdits = controller::resetEdits,
                                    onOpenAsrConfig = { controller.openSheet(VideoStudioSheet.ASR_CONFIG) },
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                            VideoStudioWorkspaceTab.STORYBOARD -> {
                                VideoStoryboardPanel(
                                    shotSheet = state.shotSheet,
                                    shotCards = state.shotCards,
                                    contactSheetCount = state.contactSheetCount,
                                    isApplying = state.isApplyingPatch,
                                    isIndexingShots = state.isIndexingShots,
                                    onIndexAssetPool = { controller.indexAssetPool() },
                                    onApproveEntry = { id -> controller.updateShotEntryStatus(id, ShotEntryStatus.APPROVED) },
                                    onSkipEntry = { id -> controller.updateShotEntryStatus(id, ShotEntryStatus.SKIPPED) },
                                    onReplaceEntry = controller::openShotPickerForEntry,
                                    onSeekOutputMs = { outMs ->
                                        seekRequestMs = VideoSeekRequest.Output(outMs)
                                    },
                                    onCompileSheet = controller::compileShotSheet,
                                    onAskAiForStoryboard = { controller.openSheet(VideoStudioSheet.AI_EDIT) },
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                        }
                    }
                }

                // Frosted bottom adjustment dock
                VideoStudioBottomDock(
                    onOpenAiEdit = { controller.openSheet(VideoStudioSheet.AI_EDIT) },
                    onOpenAspect = { controller.openSheet(VideoStudioSheet.ASPECT) },
                    onOpenPackaging = { controller.openSheet(VideoStudioSheet.PACKAGING) },
                    onOpenPacing = { controller.openSheet(VideoStudioSheet.PACING) },
                    onOpenAssets = { controller.openSheet(VideoStudioSheet.ASSETS) },
                )
            }
        }
    }

    // Active DsSnapBottomSheet panels
    when (state.activeSheet) {
        VideoStudioSheet.ASPECT -> {
            val firstSeg = state.plan?.keptSegments?.firstOrNull()
            VideoAspectSheet(
                selected = state.plan?.aspectRatio ?: state.request.aspectRatio,
                cropPreset = VideoStudioUiLogic.matchCropPreset(firstSeg?.cropRect),
                cropFitMode = firstSeg?.cropFitMode ?: CropFitMode.FILL,
                cropRect = firstSeg?.cropRect,
                scale = firstSeg?.scale ?: 1f,
                flipHorizontal = firstSeg?.flipHorizontal ?: false,
                flipVertical = firstSeg?.flipVertical ?: false,
                previewEngine = state.previewEngine,
                showSafeZone = state.showSafeZone,
                isAutoReframing = state.isAutoReframing,
                onSelectAspect = controller::setAspectRatio,
                onSelectCropPreset = { preset ->
                    controller.setCropPreset(preset, firstSeg?.cropFitMode)
                },
                onSelectCropFitMode = controller::setCropFitMode,
                onApplyCustomCrop = { rect, scale ->
                    controller.setCustomCrop(rect, scale, firstSeg?.cropFitMode)
                },
                onToggleFlipHorizontal = { enabled ->
                    controller.setFlipTransform(flipHorizontal = enabled)
                },
                onToggleFlipVertical = { enabled ->
                    controller.setFlipTransform(flipVertical = enabled)
                },
                onSelectPreviewEngine = controller::setPreviewEngine,
                onRunAutoReframe = { controller.runAutoReframe(AspectRatio.PORTRAIT_9X16) },
                onToggleSafeZone = controller::setShowSafeZone,
                onDismiss = controller::dismissSheet,
            )
        }
        VideoStudioSheet.CAPTION -> {
            VideoCaptionSheet(
                studio = state,
                onApplyLayout = controller::applyPatch,
                selectedPreset = state.plan?.captionPreset ?: state.request.captionPreset,
                captionStyle = state.plan?.captionStyle ?: state.request.captionStyle,
                selectedFontId = state.plan?.captionFontId ?: state.request.captionFontId,
                applyFontToTitles = state.plan?.applyFontToTitles ?: state.request.applyFontToTitles,
                importedFonts = state.importedFonts,
                isImportingFont = state.isImportingFont,
                onSelectPreset = controller::setCaptionPreset,
                onUpdateCaptionStyle = controller::setCaptionStyle,
                onSelectFont = controller::selectCaptionFont,
                onImportFont = {
                    importFontLauncher.launch(
                        arrayOf(
                            "font/*",
                            "application/x-font-ttf",
                            "application/x-font-opentype",
                            "application/octet-stream",
                        ),
                    )
                },
                onDeleteFont = controller::deleteCaptionFont,
                onToggleApplyFontToTitles = controller::setApplyFontToTitles,
                showBilingualCaptions = state.plan?.showBilingualCaptions ?: state.request.showBilingualCaptions,
                captionTranslations = state.request.captionTranslations,
                onToggleBilingualCaptions = controller::setShowBilingualCaptions,
                onSaveCaptionTranslations = controller::setCaptionTranslations,
                onClearCaptionTranslations = controller::clearCaptionTranslations,
                onOpenBilingualDubbing = controller::openVoiceoverWithTranslatedCaptions,
                onDismiss = controller::dismissSheet,
            )
        }
        VideoStudioSheet.PACKAGING -> {
            val activePlan = state.plan
            if (activePlan != null) {
                val activeBgLabel = when (activePlan.captionStyle?.background?.style) {
                    CaptionBackgroundStyle.GRADIENT_FADE -> stringResource(R.string.video_studio_caption_bg_gradient)
                    CaptionBackgroundStyle.PER_LINE -> stringResource(R.string.video_studio_caption_bg_per_line)
                    CaptionBackgroundStyle.BLOCK -> stringResource(R.string.video_studio_caption_bg_block)
                    CaptionBackgroundStyle.NONE -> stringResource(R.string.video_studio_caption_bg_none)
                    null -> if (activePlan.captionPreset == CaptionPreset.OFF) stringResource(R.string.video_studio_caption_bg_off) else stringResource(R.string.video_studio_caption_bg_default)
                }
                val activeFontLabel = state.importedFonts
                    .firstOrNull { it.fontId == activePlan.captionFontId }
                    ?.displayName ?: stringResource(R.string.video_studio_font_system_default)
                VideoPackagingSheet(
                    plan = activePlan,
                    request = state.request,
                    onSelectShortFormPreset = controller::setShortFormPreset,
                    onSelectCaptionPreset = controller::setCaptionPreset,
                    onToggleDucking = controller::setDuckingEnabled,
                    onToggleVoiceDenoise = controller::setVoiceDenoiseEnabled,
                    onSetVoiceDenoiseStrength = controller::setVoiceDenoiseStrength,
                    isSpleeterInstalled = state.isSpleeterInstalled,
                    isDownloadingSpleeter = state.isDownloadingSpleeter,
                    spleeterDownloadProgress = state.spleeterDownloadProgress,
                    isSeparatingStems = state.isSeparatingStems,
                    stemSeparationProgress = state.stemSeparationProgress,
                    stemSeparationStatus = state.stemSeparationStatus,
                    onDownloadSpleeter = { controller.downloadSpleeterModel(useMirror = false) },
                    onRemoveSpleeter = controller::removeSpleeterModel,
                    onSeparateStems = controller::separatePrimaryStems,
                    onClearOverlays = controller::clearOverlays,
                    onClearPipTracks = controller::clearPipTracks,
                    onClearAudioTracks = controller::clearAudioTracks,
                    captionFontSummary = "$activeBgLabel · $activeFontLabel",
                    onOpenCaptionFontSheet = { controller.openSheet(VideoStudioSheet.CAPTION) },
                    hasIntroCover = controller.hasIntroCover(activePlan),
                    onOpenCoverSheet = { controller.openSheet(VideoStudioSheet.COVER) },
                    onOpenStickerSheet = { controller.openSheet(VideoStudioSheet.STICKERS) },
                    onOpenBrollSheet = { controller.openSheet(VideoStudioSheet.BROLL) },
                    onSelectVisualEffect = controller::setVisualEffect,
                    onSelectTransition = controller::setClipTransition,
                    onSelectColorGrade = controller::setColorGrade,
                    onDismiss = controller::dismissSheet,
                )
            }
        }
        VideoStudioSheet.COVER -> {
            val activePlan = state.plan
            val activeUri = state.sourceUri
            if (activePlan != null && activeUri != null) {
                val selectedFontPath = state.importedFonts
                    .firstOrNull { it.fontId == activePlan.captionFontId }
                    ?.filePath
                VideoCoverSheet(
                    plan = activePlan,
                    sourceUri = activeUri,
                    initialPositionMs = state.currentSourceMs,
                    customFontPath = selectedFontPath,
                    customImageUri = state.coverCustomImageUri,
                    hasIntroCover = controller.hasIntroCover(activePlan),
                    isSavingCover = state.isSavingCover,
                    coverStatusMessage = state.coverStatusMessage,
                    onPickCustomImage = { pickCoverImageLauncher.launch(arrayOf("image/*")) },
                    onClearCustomImage = { controller.setCoverCustomImage(null) },
                    onSaveCoverToGallery = controller::saveCoverToGallery,
                    onApplyIntroCover = controller::applyCoverAsIntroFrame,
                    onRemoveIntroCover = controller::removeCoverIntroFrame,
                    onDismiss = controller::dismissSheet,
                )
            }
        }
        VideoStudioSheet.ASSETS -> {
            val activePlan = state.plan
            if (activePlan != null) {
                VideoAssetsSheet(
                    plan = activePlan,
                    isAddingAsset = state.isAddingAsset,
                    shotSamplingMode = state.shotSamplingMode,
                    isIndexingShots = state.isIndexingShots,
                    indexProgressLabel = state.indexProgressLabel,
                    isSlicingExport = state.isSlicingExport,
                    shotCards = state.shotCards,
                    contactSheetCount = state.contactSheetCount,
                    onSelectSamplingMode = controller::setShotSamplingMode,
                    onIndexAssetPool = { controller.indexAssetPool() },
                    onCancelIndexAssetPool = controller::cancelIndexAssetPool,
                    onOpenOnlineVoiceover = { controller.openSheet(VideoStudioSheet.VOICEOVER) },
                    onOpenBuiltinSfx = { controller.openSheet(VideoStudioSheet.SFX) },
                    onOpenStickerSheet = { controller.openSheet(VideoStudioSheet.STICKERS) },
                    onOpenBrollSheet = { controller.openSheet(VideoStudioSheet.BROLL) },
                    onOpenBgmLibrary = {
                        controller.refreshPersonalBgms()
                        controller.openSheet(VideoStudioSheet.BGM_LIBRARY)
                    },
                    onImportVoiceover = { importVoiceoverLauncher.launch(arrayOf("audio/*", "video/*")) },
                    onExportLosslessSlices = controller::batchExportLosslessSlices,
                    onAddVideoAsset = { addVideoAssetLauncher.launch(arrayOf("video/*")) },
                    onAddAudioAsset = { addAudioAssetLauncher.launch(arrayOf("audio/*")) },
                    onAddImageAsset = { addImageAssetLauncher.launch(arrayOf("image/*")) },
                    onReplacePrimaryVideo = launchPicker,
                    onUpdateAudioTrack = controller::updateAudioTrack,
                    onRemoveAudioTrack = controller::removeAudioTrack,
                    onUpdateOverlay = controller::updateOverlay,
                    onRemoveOverlay = controller::removeOverlay,
                    onUpdatePipTrack = controller::updatePipTrack,
                    onRemovePipTrack = controller::removePipTrack,
                    onRenameAsset = controller::renameAuxiliaryAsset,
                    onRemoveAsset = controller::removeAuxiliaryAsset,
                    assetMemoryEntries = state.assetMemoryEntries,
                    isLoadingAssetMemory = state.isLoadingAssetMemory,
                    onRefreshAssetMemory = controller::refreshAssetMemory,
                    onDeleteAssetMemoryEntry = controller::deleteAssetMemoryEntry,
                    onClearAssetMemory = controller::clearAssetMemory,
                    onDismiss = controller::dismissSheet,
                )
            }
        }
        VideoStudioSheet.VOICEOVER -> {
            val activePlan = state.plan
            if (activePlan != null) {
                val outPos = state.currentOutputMs.coerceAtLeast(0L)
                val draftKey = controller.voiceoverDraftKey()
                key(draftKey) { VideoVoiceoverSheet(
                    initialProvider = state.voiceoverProvider,
                    initialCustomConfig = state.customTtsConfig,
                    initialAzureConfig = state.azureTtsConfig,
                    isSynthesizing = state.isSynthesizingVoiceover,
                    initialScript = state.voiceoverDraftScript,
                    currentOutMs = outPos,
                    recordedClip = draftKey?.let { controller.recordedVoiceoverDraft(it) },
                    attachmentError = state.errorMessage,
                    onRecordedClip = { clip ->
                        if (draftKey != null) {
                            controller.saveRecordedVoiceoverDraft(draftKey, clip)
                        }
                    },
                    onAttachRecordedVoiceover = { clip ->
                        if (draftKey != null) controller.attachRecordedVoiceover(draftKey, clip)
                    },
                    onSaveCustomConfig = controller::saveCustomTtsConfig,
                    onSaveAzureConfig = controller::saveAzureTtsConfig,
                    onSynthesize = controller::synthesizeVoiceover,
                    onDismiss = controller::dismissSheet,
                ) }
            }
        }
        VideoStudioSheet.STICKERS -> {
            if (state.plan != null) {
                VideoStickerSheet(
                    isApplying = state.isApplyingPatch,
                    onAddCatalogSticker = controller::addCatalogSticker,
                    onPickCustomImageSticker = {
                        controller.dismissSheet()
                        addImageAssetLauncher.launch(arrayOf("image/*"))
                    },
                    onDismiss = controller::dismissSheet,
                )
            }
        }
        VideoStudioSheet.BROLL -> {
            if (state.plan != null) {
                VideoBrollSheet(
                    brollConfig = state.brollConfig,
                    isInserting = state.isInsertingBroll || state.isApplyingPatch,
                    onSaveConfig = controller::saveBrollConfig,
                    onInsertBroll = controller::insertStockBroll,
                    onDismiss = controller::dismissSheet,
                )
            }
        }
        VideoStudioSheet.SFX -> {
            if (state.plan != null) {
                VideoSfxSheet(
                    isApplying = state.isApplyingPatch,
                    onAddSfx = controller::addBuiltinSfx,
                    onDismiss = controller::dismissSheet,
                )
            }
        }
        VideoStudioSheet.BGM_LIBRARY -> {
            VideoBgmLibrarySheet(
                items = state.personalBgms,
                hasActiveSession = state.plan != null,
                isImporting = state.isImportingBgm,
                onImportFromLink = { controller.openSheet(VideoStudioSheet.LINK_IMPORT_BGM) },
                onImportFromMediaFile = { importBgmMediaLauncher.launch(arrayOf("video/*", "audio/*")) },
                onMountBgm = controller::mountPersonalBgm,
                onDeleteBgm = controller::deletePersonalBgm,
                onDismiss = controller::dismissSheet,
            )
        }
        VideoStudioSheet.SHOT_PICKER -> {
            val entryId = state.replacingEntryId
            val currentShotId = state.shotSheet?.entries?.firstOrNull { it.entryId == entryId }?.shotId
            if (entryId != null) {
                VideoShotPickerSheet(
                    shotCards = state.shotCards,
                    currentShotId = currentShotId,
                    onSelectCard = { card -> controller.replaceShotEntryWithCard(entryId, card) },
                    onDismiss = controller::dismissSheet,
                )
            }
        }
        VideoStudioSheet.PACING -> {
            val activeSeg = state.plan?.let { VideoStudioUiLogic.findActiveSegment(it, state.currentSourceMs) }
                ?: state.plan?.keptSegments?.firstOrNull()
            VideoPacingSheet(
                request = state.request,
                primaryVolume = activeSeg?.volume ?: 1f,
                primaryMuted = activeSeg?.muted ?: false,
                hasSpeedCurve = activeSeg?.speedChanges?.isNotEmpty() == true,
                onSelectStyle = controller::setStyle,
                onTogglePauses = controller::setRemovePauses,
                onToggleFillers = controller::setRemoveFillers,
                onToggleRetakes = controller::setRemoveRetakes,
                onTogglePunchIn = controller::setPunchIn,
                onSetPrimaryAudio = controller::setPrimaryAudio,
                onApplySpeedCurve = controller::applySpeedCurvePreset,
                onDismiss = controller::dismissSheet,
            )
        }
        VideoStudioSheet.EXPORT -> {
            VideoExportSheet(
                resolution = state.exportResolution,
                includeSrt = state.exportIncludeSrt,
                exportState = state.exportState,
                savedMessage = state.savedToGalleryMessage,
                hasIntroCover = controller.hasIntroCover(state.plan),
                onOpenCoverSheet = { controller.openSheet(VideoStudioSheet.COVER) },
                onResolutionChange = controller::setExportResolution,
                onIncludeSrtChange = controller::setExportIncludeSrt,
                onStartExport = controller::startExport,
                onSaveToGallery = controller::saveExportedToGallery,
                onShareFile = { file ->
                    controller.buildShareIntent(file)?.let { intent ->
                        runCatching {
                            context.startActivity(Intent.createChooser(intent, context.getString(R.string.video_studio_share_video)))
                        }.onFailure {
                            AppToastHelper.showToast(context.getString(R.string.video_studio_share_video_failed), ChatToastType.ERROR)
                        }
                    }
                },
                onDismiss = controller::dismissSheet,
            )
        }
        VideoStudioSheet.ASR_CONFIG -> {
            VideoAsrConfigSheet(
                localVoiceState = localVoiceState,
                initialEndpoint = state.asrEndpoint,
                initialApiKey = state.asrApiKey,
                initialModel = state.asrModel,
                initialPreferCloud = state.preferCloudAsr,
                onInstallLocalModel = {
                    AppVoiceModels.requestInstall(
                        context = context,
                        useMirror = true,
                        target = LocalVoiceInstallTarget.STT,
                    ) {}
                },
                onCancelLocalInstall = { AppVoiceModels.cancelInstall() },
                onSave = controller::saveAsrConfig,
                onDismiss = controller::dismissSheet,
            )
        }
        VideoStudioSheet.LINK_IMPORT -> {
            VideoLinkImportSheet(
                onImported = { uri ->
                    controller.dismissSheet()
                    controller.ingestVideo(uri)
                },
                onExtractBgm = { uri ->
                    controller.importPersonalBgm(
                        uri = uri,
                        sourceLabel = context.getString(R.string.video_studio_source_link_extract),
                        deleteTempSourceFile = true,
                    )
                },
                onDismiss = controller::dismissSheet,
            )
        }
        VideoStudioSheet.LINK_IMPORT_BGM -> {
            VideoLinkImportSheet(
                initialBgmOnly = true,
                onImported = { uri ->
                    controller.dismissSheet()
                    controller.ingestVideo(uri)
                },
                onExtractBgm = { uri ->
                    controller.importPersonalBgm(
                        uri = uri,
                        sourceLabel = context.getString(R.string.video_studio_source_link_extract),
                        deleteTempSourceFile = true,
                    )
                },
                onDismiss = { controller.openSheet(VideoStudioSheet.BGM_LIBRARY) },
            )
        }
        VideoStudioSheet.AI_EDIT -> {
            val activePlan = state.plan
            val durationSec = ((activePlan?.stats?.outputDurationMs ?: 0L) / 1000.0)
            val savedSec = ((activePlan?.stats?.savedMs ?: 0L) / 1000.0)
            val aspectLabel = when (activePlan?.aspectRatio ?: state.request.aspectRatio) {
                AspectRatio.PORTRAIT_9X16 -> "9:16"
                AspectRatio.LANDSCAPE_16X9 -> "16:9"
                AspectRatio.SQUARE_1X1 -> "1:1"
                AspectRatio.ORIGINAL -> stringResource(R.string.video_studio_aspect_original)
            }
            val hasTranscript = activePlan?.tokens?.any {
                it.kind != TokenKind.SILENCE && it.text.isNotBlank()
            } == true
            val quotedTokens = activePlan?.tokens?.filter { it.id in state.quotedTokenIds }.orEmpty()
            VideoAiEditSheet(
                planId = activePlan?.planId.orEmpty(),
                fileName = activePlan?.probe?.fileName.orEmpty(),
                planVersion = state.activeVersion.coerceAtLeast(activePlan?.version ?: 1),
                aspectRatioLabel = aspectLabel,
                durationLabel = String.format(Locale.US, "%.1fs", durationSec),
                savedLabel = if (savedSec >= 0.1) String.format(Locale.US, "%.1fs", savedSec) else "",
                hasTranscript = hasTranscript,
                quotedTokens = quotedTokens,
                onRemoveQuotedToken = controller::toggleQuoteToken,
                onClearQuotedTokens = controller::clearQuotedTokens,
                onSubmitInstruction = { prompt ->
                    controller.clearQuotedTokens()
                    controller.dismissSheet()
                    onAskAiToEdit?.invoke(prompt, activePlan?.planId?.let { id ->
                        controller.sessionScope?.profile?.let { p ->
                            com.agclio.core.video.VideoStudioProjectHandoff.Request(id, p)
                        }
                    })
                },
                onDismiss = controller::dismissSheet,
            )
        }
        VideoStudioSheet.TREND_BROWSER -> {
            VideoTrendBrowserSheet(
                activePlanId = state.plan?.planId,
                activeFileName = state.plan?.probe?.fileName,
                onSubmitToAi = onAskAiToEdit?.let { submit ->
                    { prompt ->
                        submit(prompt, state.plan?.planId?.let { id ->
                            controller.sessionScope?.profile?.let { p ->
                                com.agclio.core.video.VideoStudioProjectHandoff.Request(id, p)
                            }
                        })
                    }
                },
                onDismiss = controller::dismissSheet,
            )
        }
        VideoStudioSheet.DRAFTS -> {
            VideoDraftsSheet(
                sessions = state.recentSessions,
                activePlanId = state.plan?.planId,
                isBusy = state.isApplyingPatch,
                cloudTarget = state.cloudSyncTarget,
                remoteDrafts = state.remoteDrafts,
                isCloudSyncing = state.isCloudSyncing,
                cloudSyncStatus = state.cloudSyncStatus,
                onOpenSession = controller::openSession,
                onRenameSession = controller::renameSession,
                onDeleteSession = controller::deleteSession,
                onRefreshCloud = controller::refreshRemoteDrafts,
                onUploadToCloud = controller::uploadDraftToCloud,
                onRestoreFromCloud = controller::restoreDraftFromCloud,
                onDeleteRemote = controller::deleteRemoteDraft,
                onDismiss = controller::dismissSheet,
            )
        }
        VideoStudioSheet.NONE -> Unit
    }
}

@Composable
private fun VideoStudioTopBar(
    state: VideoStudioUiState,
    onBack: () -> Unit,
    onOpenDrafts: () -> Unit,
    onOpenTrendBrowser: () -> Unit,
    onUndo: () -> Unit,
    onOpenExport: () -> Unit,
) {
    DsWorkspaceTopBar(
        modifier = Modifier.dsTopEdgeMaterial(base = MaterialTheme.colorScheme.background),
        containerColor = Color.Transparent,
        expandedHeight = 56.dp,
        navigationIcon = {
            DsTopBarIconButton(
                icon = DsRoundedIcons.Back,
                contentDescription = stringResource(R.string.video_studio_back),
                onClick = onBack,
            )
        },
        title = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                ) {
                    Text(
                        text = stringResource(R.string.video_studio_title),
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (state.isApplyingPatch || state.isAutoReframing || state.isAddingAsset || state.isSynthesizingVoiceover) {
                        DsBlockScanIndicator(
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            blockCount = 4,
                        )
                    }
                }
                val plan = state.plan
                if (plan != null) {
                    val src = VideoStudioUiLogic.formatShortDuration(plan.stats.sourceDurationMs)
                    val out = VideoStudioUiLogic.formatShortDuration(plan.stats.outputDurationMs)
                    val savedPct = (plan.stats.savedRatio * 100f).toInt()
                    Text(
                        text = stringResource(R.string.video_studio_plan_stats, src, out, savedPct, plan.version),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        },
        actions = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                modifier = Modifier.padding(end = AgclioDesign.spacing.xs),
            ) {
                if (state.recentSessions.isNotEmpty()) {
                    DsTopBarIconButton(
                        icon = DsRoundedIcons.Folder,
                        contentDescription = stringResource(R.string.video_studio_drafts),
                        onClick = onOpenDrafts,
                    )
                }

                DsTopBarIconButton(
                    icon = DsRoundedIcons.Search,
                    contentDescription = stringResource(R.string.video_studio_trend_browser),
                    onClick = onOpenTrendBrowser,
                )

                if (state.plan != null) {
                    DsTopBarIconButton(
                        icon = DsRoundedIcons.Undo,
                        contentDescription = stringResource(R.string.video_studio_undo),
                        enabled = state.canUndo && !state.isApplyingPatch,
                        onClick = onUndo,
                    )
                    DsButton(
                        text = stringResource(R.string.video_studio_export),
                        onClick = onOpenExport,
                        kind = DsButtonKind.PRIMARY,
                        size = DsButtonSize.COMPACT,
                        enabled = !state.isApplyingPatch,
                    )
                }
            }
        },
    )
}

@Composable
private fun VideoEmptyImportStage(
    localAsrReady: Boolean,
    cloudAsrConfigured: Boolean,
    preferCloudAsr: Boolean,
    recentSessions: List<VideoBridgeClient.SessionSummary>,
    onResumeSession: (VideoBridgeClient.SessionSummary) -> Unit,
    onOpenDrafts: () -> Unit,
    onPickVideo: () -> Unit,
    onOpenLinkImport: () -> Unit,
    onOpenTrendBrowser: () -> Unit,
    onOpenAsrConfig: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val resumable = remember(recentSessions) {
        recentSessions.filter { !it.contentUri.isNullOrBlank() }.take(3)
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
            .navigationBarsPadding(),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        DsCard(
            containerColor = dsGroupedCardColor(),
            contentPadding = PaddingValues(AgclioDesign.spacing.xl),
        ) {
            Icon(
                imageVector = DsRoundedIcons.Video,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(32.dp),
            )
            Spacer(modifier = Modifier.height(AgclioDesign.spacing.xs))
            Text(
                text = stringResource(R.string.video_studio_empty_title),
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = stringResource(R.string.video_studio_empty_subtitle),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(AgclioDesign.spacing.sm))
            DsButton(
                text = stringResource(R.string.video_studio_pick_video),
                onClick = onPickVideo,
                kind = DsButtonKind.PRIMARY,
                modifier = Modifier.fillMaxWidth(),
            )
            DsButton(
                text = stringResource(R.string.video_studio_import_from_link),
                onClick = onOpenLinkImport,
                kind = DsButtonKind.SECONDARY,
                leadingIcon = DsRoundedIcons.Link,
                modifier = Modifier.fillMaxWidth(),
            )
            DsButton(
                text = stringResource(R.string.video_studio_trend_browser),
                onClick = onOpenTrendBrowser,
                kind = DsButtonKind.SECONDARY,
                leadingIcon = DsRoundedIcons.Search,
                modifier = Modifier.fillMaxWidth(),
            )
            val asrStatusLabel = when {
                preferCloudAsr && cloudAsrConfigured -> stringResource(R.string.video_studio_asr_cloud_preferred)
                localAsrReady -> stringResource(R.string.video_studio_asr_local_ready)
                cloudAsrConfigured -> stringResource(R.string.video_studio_asr_cloud_configured)
                else -> stringResource(R.string.video_studio_asr_configure)
            }
            DsButton(
                text = asrStatusLabel,
                onClick = onOpenAsrConfig,
                kind = DsButtonKind.TEXT,
                size = DsButtonSize.COMPACT,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        if (recentSessions.isNotEmpty()) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
            ) {
                DsSectionHeader(
                    title = stringResource(R.string.video_studio_continue_recent),
                    trailingAction = {
                        DsButton(
                            text = stringResource(R.string.video_studio_all_drafts_count, recentSessions.size),
                            onClick = onOpenDrafts,
                            kind = DsButtonKind.TEXT,
                            size = DsButtonSize.COMPACT,
                        )
                    },
                )
                if (resumable.isNotEmpty()) {
                    DsSettingsGroup(count = resumable.size) { index ->
                        val item = resumable[index]
                        val out = VideoStudioUiLogic.formatShortDuration(item.outputDurationMs)
                        val subtitle = stringResource(R.string.video_studio_recent_subtitle, item.activeVersion, out, item.segmentCount)
                        DsSettingsRow(
                            title = item.displayTitle,
                            subtitle = subtitle,
                            onClick = { onResumeSession(item) },
                            showChevron = true,
                        )
                    }
                }
            }
        }
    }
}
