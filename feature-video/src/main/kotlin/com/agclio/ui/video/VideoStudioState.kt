package com.agclio.ui.video

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import com.agclio.core.video.AspectRatio
import com.agclio.core.video.AsrTranscriber
import com.agclio.core.video.AssetKind
import com.agclio.core.video.AzureSpeechTtsClient
import com.agclio.core.video.AzureSpeechTtsConfig
import com.agclio.core.video.OpenAiCompatibleTtsClient
import com.agclio.core.video.OpenAiCompatibleTtsConfig
import com.agclio.core.video.VideoVoiceoverSynthesizer
import com.agclio.core.video.VoiceoverProvider
import com.agclio.core.video.ClipEditOp
import com.agclio.core.video.CropFitMode
import com.agclio.core.video.CropRect
import com.agclio.core.video.EasingKind
import com.agclio.core.video.KeyframeInterpolator
import com.agclio.core.video.OverlayItem
import com.agclio.core.video.PRIMARY_ASSET_ID
import com.agclio.core.video.PipTrackItem
import com.agclio.core.video.TransformKeyframe
import com.agclio.core.video.ShortFormPreset
import com.agclio.core.video.CoverSpec
import com.agclio.core.video.OverlayEntranceAnim
import com.agclio.core.video.OverlayKind
import com.agclio.core.video.OverlayPosition
import com.agclio.core.video.StemApplyMode
import com.agclio.core.video.StickerCatalogEntry
import com.agclio.core.video.BrollCatalogItem
import com.agclio.core.video.BrollConfig
import com.agclio.core.video.VideoBrollLibrary
import com.agclio.core.video.VideoStickerLibrary
import com.agclio.core.video.VideoCoverRenderer
import com.agclio.data.local.AppVoiceModels
import com.agclio.core.video.ShotCard
import com.agclio.core.video.ShotSamplingMode
import com.agclio.core.video.ShotEntryStatus
import com.agclio.core.video.ShotSheet
import com.agclio.core.video.WordAnchor
import com.agclio.data.local.KeystoreSecretPrefs
import com.agclio.core.video.CaptionEvent
import com.agclio.core.video.CaptionPreset
import com.agclio.core.video.CaptionStyleConfig
import com.agclio.core.video.ImportedFont
import com.agclio.core.video.VideoFontLibrary
import com.agclio.core.video.CloudAsrClient
import com.agclio.core.video.LocalSenseVoiceAsrTranscriber
import com.agclio.core.video.EditPatch
import com.agclio.core.video.EditPlan
import com.agclio.core.video.ClipTransition
import com.agclio.core.video.ColorGrade
import com.agclio.core.video.TransitionKind
import com.agclio.core.video.VisualEffectKind
import com.agclio.core.video.VisualEffectSpec
import com.agclio.core.video.AudioTrackClip
import com.agclio.core.video.EditRequest
import com.agclio.core.video.EditStyle
import com.agclio.core.video.KeptSegment
import com.agclio.core.video.outputAtSource
import com.agclio.core.video.sourceAtOutput
import com.agclio.core.video.Media3VideoEngine
import com.agclio.core.video.TokenKind
import com.agclio.core.video.VideoBridgeClient
import com.agclio.core.video.VideoStudioPipeline
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

enum class TranscriptFilter {
    ALL,
    DELETED,
}

enum class VideoStudioWorkspaceTab {
    TRANSCRIPT,
    STORYBOARD,
}

enum class CropPreset {
    FULL,
    CENTER_BAND,
    UPPER_SUBJECT,
    LOWER_SUBJECT,
}

enum class PreviewRenderEngine(val prefValue: String, val label: String) {
    COMPOSITION_WYSIWYG("composition_wysiwyg", "同源硬件（所见即所得）"),
    EXOPLAYER_COMPAT("exoplayer_compat", "轻量兼容（低延迟）"),
    ;

    companion object {
        fun fromPref(raw: String?): PreviewRenderEngine =
            entries.firstOrNull { it.prefValue == raw } ?: COMPOSITION_WYSIWYG
    }
}

enum class VideoStudioSheet {
    NONE,
    ASPECT,
    CAPTION,
    PACKAGING,
    COVER,
    PACING,
    ASSETS,
    VOICEOVER,
    SFX,
    STICKERS,
    BROLL,
    BGM_LIBRARY,
    LINK_IMPORT_BGM,
    SHOT_PICKER,
    EXPORT,
    ASR_CONFIG,
    LINK_IMPORT,
    AI_EDIT,
    TREND_BROWSER,
    DRAFTS,
}

@Immutable
data class VideoStudioUiState(
    val sourceUri: Uri? = null,
    val plan: EditPlan? = null,
    val request: EditRequest = EditRequest(),
    val activeVersion: Int = 0,
    val versionCount: Int = 0,
    val parentVersion: Int? = null,
    val ingestStage: VideoStudioPipeline.IngestStage? = null,
    val isApplyingPatch: Boolean = false,
    val exportState: Media3VideoEngine.ExportState? = null,
    val exportResolution: Media3VideoEngine.ExportResolution = Media3VideoEngine.ExportResolution.P1080,
    val exportIncludeSrt: Boolean = true,
    val savedToGalleryMessage: String? = null,
    val transcriptFilter: TranscriptFilter = TranscriptFilter.ALL,
    val activeSheet: VideoStudioSheet = VideoStudioSheet.NONE,
    val showSafeZone: Boolean = false,
    val isComparingOriginal: Boolean = false,
    val isPlaying: Boolean = false,
    val currentSourceMs: Long = 0L,
    val audioSkippedReason: String? = null,
    val errorMessage: String? = null,
    val asrEndpoint: String = "",
    val asrApiKey: String = "",
    val asrModel: String = "whisper-1",
    val preferCloudAsr: Boolean = false,
    val quotedTokenIds: Set<Int> = emptySet(),
    val recentSessions: List<VideoBridgeClient.SessionSummary> = emptyList(),
    val syncBannerMessage: String? = null,
    val workspaceTab: VideoStudioWorkspaceTab = VideoStudioWorkspaceTab.TRANSCRIPT,
    val shotCards: List<ShotCard> = emptyList(),
    val shotSheet: ShotSheet? = null,
    val replacingEntryId: String? = null,
    val isAutoReframing: Boolean = false,
    val isAddingAsset: Boolean = false,
    val personalBgms: List<com.agclio.core.video.PersonalBgmEntry> = emptyList(),
    val isImportingBgm: Boolean = false,
    val shotSamplingMode: ShotSamplingMode = ShotSamplingMode.AUTO,
    val isIndexingShots: Boolean = false,
    val indexProgressLabel: String? = null,
    val contactSheetCount: Int = 0,
    val isSlicingExport: Boolean = false,
    val importedFonts: List<ImportedFont> = emptyList(),
    val isImportingFont: Boolean = false,
    val voiceoverProvider: VoiceoverProvider = VoiceoverProvider.AUTO,
    val customTtsConfig: OpenAiCompatibleTtsConfig = OpenAiCompatibleTtsConfig(),
    val azureTtsConfig: AzureSpeechTtsConfig = AzureSpeechTtsConfig(),
    val isSynthesizingVoiceover: Boolean = false,
    val voiceoverDraftScript: String = "",
    val brollConfig: BrollConfig = BrollConfig(),
    val isInsertingBroll: Boolean = false,
    val previewEngine: PreviewRenderEngine = PreviewRenderEngine.COMPOSITION_WYSIWYG,
    val isSpleeterInstalled: Boolean = false,
    val isDownloadingSpleeter: Boolean = false,
    val spleeterDownloadProgress: Int? = null,
    val isSeparatingStems: Boolean = false,
    val stemSeparationProgress: Float? = null,
    val stemSeparationStatus: String? = null,
    val isSavingCover: Boolean = false,
    val coverStatusMessage: String? = null,
    val coverCustomImageUri: Uri? = null,
    val cloudSyncTarget: com.agclio.core.video.VideoDraftCloudSync.RemoteTargetInfo? = null,
    val remoteDrafts: List<com.agclio.core.video.VideoDraftCloudSync.RemoteDraftItem> = emptyList(),
    val isCloudSyncing: Boolean = false,
    val cloudSyncStatus: String? = null,
) {
    val isBusyIngesting: Boolean get() = ingestStage != null
    val isExporting: Boolean
        get() = exportState is Media3VideoEngine.ExportState.Preparing ||
            exportState is Media3VideoEngine.ExportState.Progress
    val canUndo: Boolean get() = parentVersion != null
    val hasCloudAsrConfig: Boolean get() = asrEndpoint.isNotBlank() && asrApiKey.isNotBlank()
}

/**
 * Pure timecode and active-item projection helpers for the thin UI layer.
 */
object VideoStudioUiLogic {
    fun mapSourceToOutputMs(plan: EditPlan, srcMs: Long): Long {
        if (plan.keptSegments.isEmpty()) return srcMs.coerceAtLeast(0L)
        for (seg in plan.keptSegments) {
            if (srcMs < seg.srcStartMs) return seg.outStartMs
            if (srcMs <= seg.srcEndMs) {
                return seg.outputAtSource(srcMs).coerceAtMost(seg.outEndMs)
            }
        }
        return plan.keptSegments.last().outEndMs
    }

    fun mapOutputToSourceMs(plan: EditPlan, outMs: Long): Long {
        if (plan.keptSegments.isEmpty()) return outMs.coerceAtLeast(0L)
        val clamped = outMs.coerceAtLeast(0L)
        for (seg in plan.keptSegments) {
            if (clamped <= seg.outEndMs) {
                return seg.sourceAtOutput(clamped)
            }
        }
        return plan.keptSegments.last().srcEndMs
    }

    fun findActiveSegment(plan: EditPlan, srcMs: Long): KeptSegment? =
        plan.keptSegments.firstOrNull { srcMs in it.srcStartMs..it.srcEndMs }

    fun findActiveCaption(plan: EditPlan, outMs: Long): CaptionEvent? =
        plan.captions.firstOrNull { outMs in it.outStartMs..it.outEndMs }

    fun findActiveTokenId(plan: EditPlan, srcMs: Long): Int? =
        plan.tokens.firstOrNull { !it.deleted && srcMs in it.startMs..it.endMs }?.id

    fun formatTimecode(ms: Long): String {
        val safe = ms.coerceAtLeast(0L)
        val totalSeconds = safe / 1000L
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        val tenths = (safe % 1000L) / 100L
        return "%02d:%02d.%d".format(Locale.US, minutes, seconds, tenths)
    }

    fun formatShortDuration(ms: Long): String {
        val seconds = (ms.coerceAtLeast(0L) / 100.0).toInt() / 10.0
        return "%.1fs".format(Locale.US, seconds)
    }

    fun findActiveOverlays(plan: EditPlan, outMs: Long): List<OverlayItem> =
        plan.overlays.filter { outMs in it.outStartMs..it.outEndMs }

    fun findActivePipTracks(plan: EditPlan, outMs: Long): List<PipTrackItem> =
        plan.pipTracks.filter { outMs in it.outStartMs..it.outEndMs }

    fun findActiveCaptionWordIndex(caption: CaptionEvent, outMs: Long): Int? {
        if (caption.words.isEmpty()) return null
        val idx = caption.words.indexOfFirst { outMs in it.outStartMs..it.outEndMs }
        return idx.takeIf { it >= 0 }
    }

    fun anchoredTokenIds(plan: EditPlan, shotSheet: ShotSheet? = null): Set<Int> {
        val ids = LinkedHashSet<Int>()
        fun collect(anchor: WordAnchor?) {
            if (anchor == null) return
            val s = anchor.startTokenId
            val e = anchor.endTokenId
            if (s != null && e != null && e >= s) {
                for (id in s..e) ids.add(id)
            } else if (s != null) {
                ids.add(s)
            } else if (e != null) {
                ids.add(e)
            }
        }
        plan.overlays.forEach { collect(it.wordAnchor) }
        plan.pipTracks.forEach { collect(it.wordAnchor) }
        plan.audioTracks.forEach { collect(it.wordAnchor) }
        shotSheet?.entries?.forEach { collect(it.wordAnchor) }
        return ids
    }

    fun resolveAssetUri(plan: EditPlan, primaryUri: Uri, assetId: String): Uri {
        if (assetId.isBlank() || assetId == PRIMARY_ASSET_ID) return primaryUri
        val uriStr = plan.assets.firstOrNull { it.assetId == assetId }?.probe?.contentUri
        return uriStr?.takeIf { it.isNotBlank() }?.let(Uri::parse) ?: primaryUri
    }

    fun cropRectForPreset(preset: CropPreset): CropRect? = when (preset) {
        CropPreset.FULL -> null
        CropPreset.CENTER_BAND -> CropRect(left = 0f, top = 0.22f, right = 1f, bottom = 0.78f)
        CropPreset.UPPER_SUBJECT -> CropRect(left = 0f, top = 0.06f, right = 1f, bottom = 0.66f)
        CropPreset.LOWER_SUBJECT -> CropRect(left = 0f, top = 0.34f, right = 1f, bottom = 0.94f)
    }

    fun matchCropPreset(cropRect: CropRect?): CropPreset {
        if (cropRect == null) return CropPreset.FULL
        val isFull = cropRect.left <= 0.01f && cropRect.top <= 0.01f && cropRect.right >= 0.99f && cropRect.bottom >= 0.99f
        if (isFull) return CropPreset.FULL
        val centerY = (cropRect.top + cropRect.bottom) * 0.5f
        return when {
            centerY < 0.42f -> CropPreset.UPPER_SUBJECT
            centerY > 0.58f -> CropPreset.LOWER_SUBJECT
            else -> CropPreset.CENTER_BAND
        }
    }
}

/**
 * Thin Compose state controller forwarding all editing mutations to Rust `local-bridge`
 * via [VideoStudioPipeline] and rendering authoritative `EditPlan` snapshots.
 */
class VideoStudioController(
    context: Context,
    private val scope: CoroutineScope,
    private val pipeline: VideoStudioPipeline = VideoStudioPipeline(context),
) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private var activeJob: Job? = null
    private var exportJob: Job? = null
    private var refreshJob: Job? = null
    private var storyboardJob: Job? = null
    private var indexJob: Job? = null
    private val pendingIndexAssetIds = ArrayDeque<String>()
    private var sliceJob: Job? = null
    private var saveGalleryJob: Job? = null
    private var sessionScope: VideoBridgeClient.Scope? = null
    private var recentScope: VideoBridgeClient.Scope? = null
    private var recentRevision = 0L
    private val operations = VideoOperationEpoch()
    private var exportRevision = 0L
    private var lastProfile: String? = null

    var state by mutableStateOf(
        VideoStudioUiState(
            asrEndpoint = prefs.getString(KEY_ASR_ENDPOINT, "") ?: "",
            asrApiKey = KeystoreSecretPrefs.getOrMigratePlaintext(appContext, prefs, KEY_ASR_API_KEY, SECRET_NAMESPACE, KEY_ASR_API_KEY),
            asrModel = prefs.getString(KEY_ASR_MODEL, "whisper-1") ?: "whisper-1",
            preferCloudAsr = prefs.getBoolean(KEY_PREFER_CLOUD_ASR, false),
            voiceoverProvider = VideoVoiceoverSynthesizer.loadPreferredProvider(appContext),
            customTtsConfig = OpenAiCompatibleTtsClient.loadConfig(appContext),
            azureTtsConfig = AzureSpeechTtsClient.loadConfig(appContext),
            brollConfig = VideoBrollLibrary.loadConfig(appContext),
            previewEngine = PreviewRenderEngine.fromPref(prefs.getString(KEY_PREVIEW_ENGINE, null)),
            isSpleeterInstalled = AppVoiceModels.isSpleeterInstalled(appContext),
        ),
    )
        private set

    init {
        refreshImportedFonts()
    }


    private fun beginOperation(): Long {
        val revision = operations.advance()
        activeJob?.cancel()
        refreshJob?.cancel()
        if (state.isSeparatingStems) {
            state = state.copy(isSeparatingStems = false, isApplyingPatch = false, stemSeparationProgress = null, stemSeparationStatus = null)
        }
        return revision
    }

    private fun current(revision: Long, owner: VideoBridgeClient.Scope): Boolean =
        operations.isCurrent(revision) && pipeline.isCurrentScope(owner)

    /** A successful source, URI, native plan, actual request and version are one projection. */
    private fun publish(snapshot: VideoBridgeClient.SessionSnapshot, owner: VideoBridgeClient.Scope, uri: Uri,
        replaceSource: Boolean, audioNote: String? = state.audioSkippedReason, syncNotice: String? = null) {
        require(snapshot.plan.probe.contentUri == uri.toString() &&
            snapshot.activeVersion == snapshot.plan.version && snapshot.versionCount >= snapshot.activeVersion) {
            "剪辑方案与源视频或版本不一致。"
        }
        val previous = state
        val changedVersion = previous.plan?.planId != snapshot.plan.planId || previous.activeVersion != snapshot.activeVersion
        if (replaceSource || changedVersion) {
            exportRevision++
            exportJob?.cancel()
            saveGalleryJob?.cancel()
        }
        if (replaceSource) {
            storyboardJob?.cancel()
            pendingIndexAssetIds.clear()
            indexJob?.cancel()
            sliceJob?.cancel()
        }
        val validIds = snapshot.plan.tokens.mapTo(HashSet()) { it.id }
        sessionScope = owner
        val startMs = snapshot.plan.keptSegments.firstOrNull()?.srcStartMs ?: 0L
        state = state.copy(
            sourceUri = uri, plan = snapshot.plan, request = snapshot.request,
            activeVersion = snapshot.activeVersion, versionCount = snapshot.versionCount, parentVersion = snapshot.parentVersion,
            ingestStage = null, isApplyingPatch = false, errorMessage = null, audioSkippedReason = audioNote,
            currentSourceMs = if (replaceSource) startMs else previous.currentSourceMs.coerceIn(0L, snapshot.plan.probe.durationMs.coerceAtLeast(0L)),
            isPlaying = if (replaceSource) false else previous.isPlaying,
            isComparingOriginal = if (replaceSource) false else previous.isComparingOriginal,
            quotedTokenIds = if (replaceSource) emptySet() else previous.quotedTokenIds.filterTo(LinkedHashSet()) { it in validIds },
            transcriptFilter = if (replaceSource) TranscriptFilter.ALL else previous.transcriptFilter,
            exportState = if (replaceSource || changedVersion) null else previous.exportState,
            savedToGalleryMessage = if (replaceSource || changedVersion) null else previous.savedToGalleryMessage,
            syncBannerMessage = syncNotice,
            shotCards = if (replaceSource) emptyList() else previous.shotCards,
            shotSheet = if (replaceSource) null else previous.shotSheet,
            contactSheetCount = if (replaceSource) 0 else previous.contactSheetCount,
            replacingEntryId = if (replaceSource) null else previous.replacingEntryId,
            workspaceTab = if (replaceSource) VideoStudioWorkspaceTab.TRANSCRIPT else previous.workspaceTab,
            isAutoReframing = false,
            isAddingAsset = false,
            isSynthesizingVoiceover = false,
            isIndexingShots = if (replaceSource) false else previous.isIndexingShots,
            indexProgressLabel = if (replaceSource) null else previous.indexProgressLabel,
            isSlicingExport = if (replaceSource) false else previous.isSlicingExport,
        )
        loadStoryboardAsync(snapshot.plan.planId, owner)
    }

    private fun loadStoryboardAsync(planId: String, owner: VideoBridgeClient.Scope) {
        storyboardJob?.cancel()
        storyboardJob = scope.launch {
            try {
                val sb = pipeline.getStoryboard(planId, scope = owner)
                if (state.plan?.planId == planId && pipeline.isCurrentScope(owner)) {
                    state = state.copy(
                        shotCards = sb.shotCards,
                        shotSheet = sb.shotSheet,
                        contactSheetCount = sb.contactSheetCount,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Non-fatal: storyboard may not exist yet for simple talking-head sessions.
            }
        }
    }

    private suspend fun selectedScope(previous: VideoBridgeClient.Scope): VideoBridgeClient.Scope {
        val owner = if (pipeline.isCurrentScope(previous)) previous else pipeline.captureScope()
        require(owner.owner == previous.owner) { "剪辑工程所属存储已切换，请重新选择工程。" }
        return owner
    }

    fun ingestVideo(uri: Uri) {
        val revision = beginOperation()
        exportRevision++
        exportJob?.cancel()
        runCatching {
            appContext.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        // Retain the whole previously successful project until the new source is authoritative.
        // User style settings carry forward; token IDs and replacements belong only to the old source.
        val initialRequest = state.request.copy(cutTokenIds = emptyList(), restoreTokenIds = emptyList(), replaceTerms = emptyMap(), rangeEdits = emptyList())
        val asrSettings = state
        state = state.copy(ingestStage = VideoStudioPipeline.IngestStage.Probing, isApplyingPatch = false,
            errorMessage = null, isPlaying = false, activeSheet = VideoStudioSheet.NONE,
            exportState = if (state.isExporting) null else state.exportState)
        activeJob = scope.launch {
            try {
                val owner = pipeline.captureScope()
                if (!operations.isCurrent(revision)) return@launch
                check(pipeline.isCurrentScope(owner)) { "视频服务所属环境已切换，请重试。" }
                val (asr, fallbackAsr) = withContext(Dispatchers.IO) { buildAsrPair(asrSettings) }
                val result = pipeline.ingestVideo(
                    videoUri = uri,
                    asrTranscriber = asr,
                    fallbackAsrTranscriber = fallbackAsr,
                    initialRequest = initialRequest,
                    scope = owner,
                    onStage = { stage ->
                        scope.launch { if (current(revision, owner) && state.ingestStage != null) state = state.copy(ingestStage = stage) }
                    },
                )
                if (!operations.isCurrent(revision)) return@launch
                check(pipeline.isCurrentScope(owner)) { "视频服务所属环境已切换，请重试。" }
                publish(result.snapshot, owner, result.resolvedUri, replaceSource = true, audioNote = result.audioSkippedReason)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (operations.isCurrent(revision)) state = state.copy(ingestStage = null,
                    errorMessage = failure.message ?: "视频解析失败，请重试")
            }
        }
    }

    fun cancelIngest() {
        if (!state.isBusyIngesting) return
        beginOperation()
        state = state.copy(ingestStage = null, errorMessage = null)
    }

    fun applyPatch(patch: EditPatch) {
        val plan = state.plan ?: return
        val uri = state.sourceUri ?: return
        val previous = sessionScope ?: return
        val revision = beginOperation()
        // A pending UI intent does not become the confirmed EditRequest until Rust returns it.
        state = state.copy(isApplyingPatch = true, ingestStage = null, errorMessage = null)
        activeJob = scope.launch {
            try {
                val owner = selectedScope(previous)
                if (!operations.isCurrent(revision)) return@launch
                check(pipeline.isCurrentScope(owner)) { "视频服务所属环境已切换，请重试。" }
                val snapshot = pipeline.applyPatchSnapshot(plan.planId, patch, scope = owner)
                if (!operations.isCurrent(revision)) return@launch
                check(pipeline.isCurrentScope(owner) && snapshot.plan.planId == plan.planId) { "剪辑工程已切换，请刷新。" }
                publish(snapshot, owner, uri, replaceSource = false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (operations.isCurrent(revision)) state = state.copy(isApplyingPatch = false,
                    errorMessage = failure.message ?: "更新剪辑方案失败")
            }
        }
    }

    fun undoVersion() {
        val plan = state.plan ?: return
        val uri = state.sourceUri ?: return
        val previous = sessionScope ?: return
        if (state.parentVersion == null) return
        val revision = beginOperation()
        state = state.copy(isApplyingPatch = true, ingestStage = null, errorMessage = null)
        activeJob = scope.launch {
            try {
                val owner = selectedScope(previous)
                if (!operations.isCurrent(revision)) return@launch
                check(pipeline.isCurrentScope(owner)) { "视频服务所属环境已切换，请重试。" }
                val snapshot = pipeline.undoSession(plan.planId, scope = owner)
                if (!operations.isCurrent(revision)) return@launch
                check(pipeline.isCurrentScope(owner) && snapshot.plan.planId == plan.planId) { "剪辑工程已切换，请刷新。" }
                publish(snapshot, owner, uri, replaceSource = false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (operations.isCurrent(revision)) state = state.copy(isApplyingPatch = false,
                    errorMessage = failure.message ?: "回滚版本失败")
            }
        }
    }

    /** A refresh is conditional on the same successful source and operation revision. */
    fun refreshActiveSession() {
        val planId = state.plan?.planId ?: return
        val uri = state.sourceUri ?: return
        val previous = sessionScope ?: return
        val initialVersion = state.activeVersion
        val revision = operations.current
        if (state.isBusyIngesting || state.isApplyingPatch) return
        refreshJob?.cancel()
        refreshJob = scope.launch {
            try {
                val owner = selectedScope(previous)
                if (!operations.isCurrent(revision)) return@launch
                check(pipeline.isCurrentScope(owner)) { "视频服务所属环境已切换，请重试。" }
                val snapshot = pipeline.getSession(planId, scope = owner)
                if (!current(revision, owner) || state.plan?.planId != planId ||
                    state.sourceUri != uri || state.activeVersion != initialVersion ||
                    snapshot.plan.planId != planId) return@launch
                val versionChanged = snapshot.activeVersion != initialVersion
                if (versionChanged || snapshot.versionCount != state.versionCount || snapshot.plan != state.plan ||
                    snapshot.request != state.request || snapshot.parentVersion != state.parentVersion) {
                    publish(snapshot, owner, uri, replaceSource = false,
                        syncNotice = if (versionChanged) "已同步智能体修改 · v${snapshot.activeVersion}" else state.syncBannerMessage)
                } else {
                    sessionScope = owner
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A failed background refresh never clears the last confirmed projection.
            }
        }
    }

    fun loadRecentSessions() {
        val revision = ++recentRevision
        scope.launch {
            try {
                val owner = pipeline.captureScope()
                val sessions = pipeline.listSessions(scope = owner)
                if (recentRevision == revision && pipeline.isCurrentScope(owner)) {
                    recentScope = owner
                    state = state.copy(recentSessions = sessions)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) { /* Retain the last successful recent-session list. */ }
        }
    }

    fun onProfileChanged(profile: String?) {
        if (profile == null) return
        val profileChanged = lastProfile?.let { it != profile } == true
        lastProfile = profile
        val projectChanged = profileChanged || sessionScope?.profile?.let { it != profile } == true
        val recentsChanged = recentScope?.profile?.let { it != profile } == true
        if (projectChanged || recentsChanged) {
            recentRevision++
            if (projectChanged) {
                beginOperation()
                exportRevision++
                exportJob?.cancel()
                storyboardJob?.cancel()
                pendingIndexAssetIds.clear()
                indexJob?.cancel()
                sliceJob?.cancel()
                saveGalleryJob?.cancel()
                sessionScope = null
                state = state.copy(sourceUri = null, plan = null, activeVersion = 0, versionCount = 0, parentVersion = null,
                    request = EditRequest(), currentSourceMs = 0L, isPlaying = false, isComparingOriginal = false,
                    ingestStage = null, isApplyingPatch = false, quotedTokenIds = emptySet(), activeSheet = VideoStudioSheet.NONE,
                    exportState = null, savedToGalleryMessage = null, audioSkippedReason = null, errorMessage = null, syncBannerMessage = null,
                    workspaceTab = VideoStudioWorkspaceTab.TRANSCRIPT, shotCards = emptyList(), shotSheet = null,
                    contactSheetCount = 0, replacingEntryId = null, isAutoReframing = false, isAddingAsset = false,
                    isSynthesizingVoiceover = false, isIndexingShots = false, indexProgressLabel = null, isSlicingExport = false)
            }
            recentScope = null
            state = state.copy(recentSessions = emptyList())
        }
    }

    fun openSession(summary: VideoBridgeClient.SessionSummary) {
        val previous = recentScope
        val revision = beginOperation()
        exportRevision++
        exportJob?.cancel()
        state = state.copy(isApplyingPatch = true, ingestStage = null, errorMessage = null, isPlaying = false,
            exportState = if (state.isExporting) null else state.exportState)
        activeJob = scope.launch {
            try {
                val owner = if (previous != null) selectedScope(previous) else pipeline.captureScope()
                if (!operations.isCurrent(revision)) return@launch
                check(pipeline.isCurrentScope(owner)) { "视频服务所属环境已切换，请重试。" }
                val snapshot = pipeline.getSession(summary.planId, scope = owner)
                if (!operations.isCurrent(revision)) return@launch
                check(pipeline.isCurrentScope(owner) && snapshot.plan.planId == summary.planId) { "剪辑工程已切换，请刷新。" }
                // Summary URI may be stale. Only Rust's actual plan can attest the source.
                val uri = snapshot.plan.probe.contentUri?.takeIf { it.isNotBlank() }?.let(Uri::parse)
                    ?: error("该历史工程缺少源视频，请重新选择视频文件。")
                withContext(Dispatchers.IO) {
                    appContext.contentResolver.openFileDescriptor(uri, "r")?.use { }
                        ?: error("该历史工程源视频已不可读，请重新选择视频文件。")
                }
                if (!operations.isCurrent(revision)) return@launch
                check(pipeline.isCurrentScope(owner)) { "剪辑工程所属存储已切换。" }
                publish(snapshot, owner, uri, replaceSource = true, audioNote = null)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (operations.isCurrent(revision)) state = state.copy(isApplyingPatch = false,
                    errorMessage = failure.message ?: "恢复剪辑工程失败")
            }
        }
    }

    fun renameSession(planId: String, newTitle: String) {
        val previous = recentScope ?: sessionScope
        scope.launch {
            try {
                val owner = if (previous != null) selectedScope(previous) else pipeline.captureScope()
                check(pipeline.isCurrentScope(owner)) { "视频服务所属环境已切换，请重试。" }
                val updated = pipeline.renameSession(
                    planId = planId,
                    title = newTitle.trim().ifEmpty { null },
                    scope = owner,
                )
                if (pipeline.isCurrentScope(owner)) {
                    recentScope = owner
                    val nextList = state.recentSessions.map { existing ->
                        if (existing.planId == planId) updated else existing
                    }.sortedByDescending { it.updatedAtMs }
                    state = state.copy(
                        recentSessions = nextList,
                        syncBannerMessage = "已重命名草稿",
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                state = state.copy(errorMessage = failure.message ?: "重命名草稿失败")
            }
        }
    }

    fun deleteSession(planId: String) {
        val previous = recentScope ?: sessionScope
        val deletingActive = state.plan?.planId == planId
        scope.launch {
            try {
                val owner = if (previous != null) selectedScope(previous) else pipeline.captureScope()
                check(pipeline.isCurrentScope(owner)) { "视频服务所属环境已切换，请重试。" }
                pipeline.deleteSession(planId = planId, scope = owner)
                if (!pipeline.isCurrentScope(owner)) return@launch
                recentScope = owner
                val remaining = state.recentSessions.filterNot { it.planId == planId }
                if (deletingActive) {
                    beginOperation()
                    exportRevision++
                    exportJob?.cancel()
                    storyboardJob?.cancel()
                    indexJob?.cancel()
                    sliceJob?.cancel()
                    saveGalleryJob?.cancel()
                    sessionScope = null
                    state = state.copy(
                        sourceUri = null,
                        plan = null,
                        activeVersion = 0,
                        versionCount = 0,
                        parentVersion = null,
                        request = EditRequest(),
                        currentSourceMs = 0L,
                        isPlaying = false,
                        isComparingOriginal = false,
                        ingestStage = null,
                        isApplyingPatch = false,
                        quotedTokenIds = emptySet(),
                        activeSheet = VideoStudioSheet.NONE,
                        exportState = null,
                        savedToGalleryMessage = null,
                        audioSkippedReason = null,
                        errorMessage = null,
                        syncBannerMessage = "已删除草稿",
                        workspaceTab = VideoStudioWorkspaceTab.TRANSCRIPT,
                        shotCards = emptyList(),
                        shotSheet = null,
                        contactSheetCount = 0,
                        replacingEntryId = null,
                        isAutoReframing = false,
                        isAddingAsset = false,
                        isSynthesizingVoiceover = false,
                        isIndexingShots = false,
                        indexProgressLabel = null,
                        isSlicingExport = false,
                        recentSessions = remaining,
                    )
                } else {
                    state = state.copy(
                        recentSessions = remaining,
                        syncBannerMessage = "已删除草稿",
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                state = state.copy(errorMessage = failure.message ?: "删除草稿失败")
            }
        }
    }

    fun toggleQuoteToken(tokenId: Int) {
        val next = state.quotedTokenIds.toMutableSet()
        if (!next.add(tokenId)) {
            next.remove(tokenId)
        }
        state = state.copy(quotedTokenIds = next)
    }

    fun clearQuotedTokens() {
        if (state.quotedTokenIds.isNotEmpty()) {
            state = state.copy(quotedTokenIds = emptySet())
        }
    }

    fun dismissSyncBanner() {
        if (state.syncBannerMessage != null) {
            state = state.copy(syncBannerMessage = null)
        }
    }

    fun toggleTokenCut(tokenId: Int, currentlyDeleted: Boolean) {
        val patch = if (currentlyDeleted) {
            EditPatch(addRestoreTokenIds = listOf(tokenId))
        } else {
            EditPatch(addCutTokenIds = listOf(tokenId))
        }
        applyPatch(patch)
    }

    fun restoreAllFillers() {
        val plan = state.plan ?: return
        val fillerIds = plan.tokens
            .filter { it.kind == TokenKind.FILLER && it.deleted }
            .map { it.id }
        if (fillerIds.isEmpty()) return
        applyPatch(
            patch = EditPatch(
                removeFillers = false,
                addRestoreTokenIds = fillerIds,
            ),
        )
    }

    fun resetEdits() {
        state = state.copy(quotedTokenIds = emptySet())
        val defaultReq = EditRequest()
        applyPatch(
            patch = EditPatch(
                shortFormPreset = ShortFormPreset.NONE,
                style = defaultReq.style,
                aspectRatio = defaultReq.aspectRatio,
                captionPreset = defaultReq.captionPreset,
                removeFillers = defaultReq.removeFillers,
                removeRetakes = defaultReq.removeRetakes,
                removePauses = defaultReq.removePauses,
                punchIn = defaultReq.punchIn,
                cutTokenIds = emptyList(),
                restoreTokenIds = emptyList(),
                replaceTerms = emptyMap(),
                clearOverridePauseMs = true,
                clearOverrideMinCutMs = true,
                clearOverrideMaxCaptionChars = true,
                clearRangeEdits = true,
                clearClipOps = true,
                clearAudioTracks = true,
                clearOverlays = true,
                clearPipTracks = true,
                ducking = defaultReq.ducking,
                clearCaptionFontId = true,
                clearCaptionStyle = true,
                applyFontToTitles = defaultReq.applyFontToTitles,
            ),
        )
    }

    fun setAspectRatio(ratio: AspectRatio) {
        applyPatch(
            patch = EditPatch(aspectRatio = ratio),
        )
    }

    fun setCaptionPreset(preset: CaptionPreset) {
        applyPatch(
            patch = EditPatch(captionPreset = preset),
        )
    }

    fun setShowBilingualCaptions(enabled: Boolean) {
        applyPatch(
            patch = EditPatch(showBilingualCaptions = enabled),
        )
    }

    fun setCaptionTranslations(translations: Map<Int, String>) {
        applyPatch(
            patch = EditPatch(
                captionTranslations = translations,
                showBilingualCaptions = translations.isNotEmpty(),
            ),
        )
    }

    fun clearCaptionTranslations() {
        applyPatch(
            patch = EditPatch(clearCaptionTranslations = true),
        )
    }

    fun openVoiceoverWithTranslatedCaptions() {
        val captions = state.plan?.captions.orEmpty()
        val translated = captions
            .mapNotNull { cue ->
                cue.secondaryText?.trim()?.takeIf { it.isNotEmpty() }
                    ?: state.request.captionTranslations[cue.index]?.trim()?.takeIf { it.isNotEmpty() }
            }
            .joinToString("\n")
        state = state.copy(
            voiceoverDraftScript = translated,
            activeSheet = VideoStudioSheet.VOICEOVER,
        )
    }

    fun refreshImportedFonts() {
        scope.launch {
            val fonts = withContext(Dispatchers.IO) { VideoFontLibrary.listFonts(appContext) }
            state = state.copy(importedFonts = fonts)
        }
    }

    fun importCaptionFont(uri: Uri) {
        if (state.isImportingFont) return
        state = state.copy(isImportingFont = true, errorMessage = null)
        scope.launch {
            val imported = withContext(Dispatchers.IO) { VideoFontLibrary.importFont(appContext, uri) }
            val fonts = withContext(Dispatchers.IO) { VideoFontLibrary.listFonts(appContext) }
            imported.onSuccess { font ->
                state = state.copy(
                    importedFonts = fonts,
                    isImportingFont = false,
                    syncBannerMessage = "已导入字体 · ${font.displayName}",
                )
                if (state.plan != null) {
                    selectCaptionFont(font.fontId)
                }
            }.onFailure { err ->
                state = state.copy(
                    importedFonts = fonts,
                    isImportingFont = false,
                    errorMessage = err.message ?: "导入字体失败，请检查文件格式",
                )
            }
        }
    }

    fun selectCaptionFont(fontId: String?) {
        val clean = fontId?.trim()?.takeIf { it.isNotEmpty() }
        applyPatch(
            patch = if (clean == null) {
                EditPatch(clearCaptionFontId = true)
            } else {
                EditPatch(captionFontId = clean)
            },
        )
    }

    fun deleteCaptionFont(fontId: String) {
        scope.launch {
            val remaining = withContext(Dispatchers.IO) { VideoFontLibrary.deleteFont(appContext, fontId) }
            val wasActive = state.plan?.captionFontId == fontId || state.request.captionFontId == fontId
            state = state.copy(importedFonts = remaining)
            if (wasActive && state.plan != null) {
                applyPatch(EditPatch(clearCaptionFontId = true))
            }
        }
    }

    fun setApplyFontToTitles(enabled: Boolean) {
        applyPatch(EditPatch(applyFontToTitles = enabled))
    }

    fun setCaptionStyle(style: CaptionStyleConfig) {
        val autoEnable = state.request.captionPreset == CaptionPreset.OFF && style.background != null
        applyPatch(
            EditPatch(
                captionPreset = if (autoEnable) CaptionPreset.CLEAN else null,
                captionStyle = style,
            ),
        )
    }

    fun setStyle(style: EditStyle) {
        applyPatch(
            patch = EditPatch(style = style),
        )
    }

    fun setRemovePauses(enabled: Boolean) {
        applyPatch(
            patch = EditPatch(removePauses = enabled),
        )
    }

    fun setRemoveFillers(enabled: Boolean) {
        applyPatch(
            patch = EditPatch(removeFillers = enabled),
        )
    }

    fun setRemoveRetakes(enabled: Boolean) {
        applyPatch(
            patch = EditPatch(removeRetakes = enabled),
        )
    }

    fun setPunchIn(enabled: Boolean) {
        applyPatch(
            patch = EditPatch(punchIn = enabled),
        )
    }

    fun setWorkspaceTab(tab: VideoStudioWorkspaceTab) {
        state = state.copy(workspaceTab = tab)
    }

    fun setShortFormPreset(preset: ShortFormPreset) {
        applyPatch(EditPatch(shortFormPreset = preset))
    }

    fun setDuckingEnabled(enabled: Boolean) {
        applyPatch(EditPatch(ducking = state.request.ducking.copy(enabled = enabled)))
    }

    fun setVoiceDenoiseEnabled(enabled: Boolean) {
        applyPatch(EditPatch(voiceDenoise = enabled))
    }

    fun setVoiceDenoiseStrength(strength: Float) {
        applyPatch(EditPatch(voiceDenoise = true, voiceDenoiseStrength = strength.coerceIn(0f, 1f)))
    }

    fun downloadSpleeterModel(useMirror: Boolean = false) {
        if (state.isDownloadingSpleeter) return
        state = state.copy(
            isDownloadingSpleeter = true,
            spleeterDownloadProgress = 0,
            stemSeparationStatus = "正在下载 Spleeter 分离模型（约 38 MB）…",
            errorMessage = null,
        )
        scope.launch {
            val ok = AppVoiceModels.ensureSpleeterModel(
                context = appContext,
                useMirror = useMirror,
                onProgress = { pct, _, _ ->
                    state = state.copy(
                        spleeterDownloadProgress = pct,
                        stemSeparationStatus = "正在下载分离模型 $pct%…",
                    )
                },
            )
            state = state.copy(
                isSpleeterInstalled = AppVoiceModels.isSpleeterInstalled(appContext),
                isDownloadingSpleeter = false,
                spleeterDownloadProgress = null,
                stemSeparationStatus = if (ok) "分离模型已就绪，可离线拆人声与伴奏" else null,
                errorMessage = if (ok) null else "下载 Spleeter 模型失败，请检查网络或稍后重试",
            )
        }
    }

    fun removeSpleeterModel() {
        if (state.isDownloadingSpleeter || state.isSeparatingStems) return
        scope.launch {
            AppVoiceModels.removeSpleeterModel(appContext)
            state = state.copy(
                isSpleeterInstalled = false,
                stemSeparationStatus = "已清理分离模型（释放约 38 MB）",
            )
        }
    }

    fun separatePrimaryStems(mode: StemApplyMode) {
        val currentPlan = state.plan ?: return
        val sourceUri = state.sourceUri ?: return
        val previous = sessionScope ?: return
        if (state.isSeparatingStems || state.isDownloadingSpleeter) return
        if (!AppVoiceModels.isSpleeterInstalled(appContext)) {
            state = state.copy(errorMessage = "请先下载 Spleeter 人声/伴奏分离模型")
            return
        }
        val revision = beginOperation()
        state = state.copy(
            isSeparatingStems = true,
            isApplyingPatch = true,
            stemSeparationProgress = 0.02f,
            stemSeparationStatus = "正在端侧分离人声与伴奏…",
            errorMessage = null,
        )
        activeJob = scope.launch {
            try {
                val owner = selectedScope(previous)
                if (!operations.isCurrent(revision)) return@launch
                val separated = pipeline.separateStems(
                    planId = currentPlan.planId,
                    sourceUri = sourceUri,
                    scope = owner,
                    onProgress = { frac ->
                        scope.launch {
                            if (current(revision, owner) && state.isSeparatingStems) {
                                state = state.copy(
                                    stemSeparationProgress = frac,
                                    stemSeparationStatus = "正在分离人声与伴奏 ${(frac * 100f).toInt()}%…",
                                )
                            }
                        }
                    },
                )
                if (!operations.isCurrent(revision)) return@launch
                check(pipeline.isCurrentScope(owner)) { "剪辑工程所属连接已切换，请重新打开工程。" }
                val clips = mutableListOf<com.agclio.core.video.AudioTrackClip>()
                if (mode == StemApplyMode.KEEP_VOCALS_ONLY || mode == StemApplyMode.SPLIT_BOTH_TRACKS) {
                    clips += com.agclio.core.video.AudioTrackClip(
                        clipId = "stem_vocals",
                        assetId = separated.vocalsAssetId,
                        role = com.agclio.core.video.AudioTrackRole.DETACHED_VOICE,
                        srcStartMs = 0L,
                        srcEndMs = separated.durationMs,
                        outStartMs = 0L,
                        outEndMs = separated.durationMs,
                        volume = 1f,
                        looping = false,
                        fadeInMs = 20,
                        fadeOutMs = 20,
                        duckUnderSpeech = false,
                    )
                }
                if (mode == StemApplyMode.KEEP_BGM_ONLY || mode == StemApplyMode.SPLIT_BOTH_TRACKS) {
                    clips += com.agclio.core.video.AudioTrackClip(
                        clipId = "stem_accompaniment",
                        assetId = separated.accompanimentAssetId,
                        role = com.agclio.core.video.AudioTrackRole.BGM,
                        srcStartMs = 0L,
                        srcEndMs = separated.durationMs,
                        outStartMs = 0L,
                        outEndMs = separated.durationMs,
                        volume = if (mode == StemApplyMode.SPLIT_BOTH_TRACKS) 0.65f else 1f,
                        looping = false,
                        fadeInMs = 30,
                        fadeOutMs = 40,
                        duckUnderSpeech = mode == StemApplyMode.SPLIT_BOTH_TRACKS,
                    )
                }
                val snapshot = pipeline.applyPatchSnapshot(
                    currentPlan.planId,
                    EditPatch(
                        addClipOps = listOf(
                            ClipEditOp.SetClipAudio(segmentIndex = null, muted = true),
                        ),
                        removeAudioTrackIds = listOf("stem_vocals", "stem_accompaniment"),
                        addAudioTracks = clips,
                    ),
                    scope = owner,
                )
                if (!operations.isCurrent(revision)) return@launch
                check(pipeline.isCurrentScope(owner) && snapshot.plan.planId == currentPlan.planId) {
                    "剪辑工程已切换，请刷新。"
                }
                val label = when (mode) {
                    StemApplyMode.KEEP_VOCALS_ONLY -> "已提取纯人声并静音原背景音"
                    StemApplyMode.KEEP_BGM_ONLY -> "已提取纯伴奏并消除原人声"
                    StemApplyMode.SPLIT_BOTH_TRACKS -> "已拆分为纯人声 + 纯伴奏双轨，可在音轨里独立调音量"
                }
                state = state.copy(
                    isSeparatingStems = false,
                    stemSeparationProgress = null,
                    stemSeparationStatus = label,
                )
                publish(snapshot, owner, sourceUri, replaceSource = false, syncNotice = label)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                if (operations.isCurrent(revision)) {
                    state = state.copy(
                        isSeparatingStems = false,
                        isApplyingPatch = false,
                        stemSeparationProgress = null,
                        stemSeparationStatus = null,
                        errorMessage = err.message ?: "人声/伴奏分离失败",
                    )
                }
            }
        }
    }

    fun setCropPreset(preset: CropPreset, fitMode: CropFitMode? = null) {
        val rect = VideoStudioUiLogic.cropRectForPreset(preset)
        applyPatch(
            EditPatch(
                addClipOps = listOf(
                    ClipEditOp.SetClipCrop(
                        segmentIndex = null,
                        cropRect = rect,
                        cropFitMode = fitMode,
                    ),
                ),
            ),
        )
    }

    fun setCropFitMode(fitMode: CropFitMode) {
        val currentCrop = state.plan?.keptSegments?.firstOrNull()?.cropRect
        applyPatch(
            EditPatch(
                addClipOps = listOf(
                    ClipEditOp.SetClipCrop(
                        segmentIndex = null,
                        cropRect = currentCrop,
                        cropFitMode = fitMode,
                    ),
                ),
            ),
        )
    }

    fun runAutoReframe(targetAspect: AspectRatio = AspectRatio.PORTRAIT_9X16) {
        val plan = state.plan ?: return
        val uri = state.sourceUri ?: return
        val previous = sessionScope ?: return
        if (state.isAutoReframing || state.isApplyingPatch) return
        val revision = beginOperation()
        state = state.copy(isAutoReframing = true, errorMessage = null)
        activeJob = scope.launch {
            try {
                val owner = selectedScope(previous)
                if (!operations.isCurrent(revision)) return@launch
                val reframe = pipeline.analyzeAutoReframe(uri, plan, targetAspect)
                if (!operations.isCurrent(revision)) return@launch
                val ops = buildList<ClipEditOp> {
                    val primaryIndices = plan.keptSegments.mapIndexedNotNull { idx, seg ->
                        if (seg.isPrimaryAsset) idx to seg else null
                    }
                    if (primaryIndices.isEmpty()) {
                        add(
                            ClipEditOp.SetClipCrop(
                                segmentIndex = null,
                                cropRect = reframe.cropRect,
                                cropFitMode = CropFitMode.FILL,
                            ),
                        )
                        if (reframe.keyframes.isNotEmpty()) {
                            add(
                                ClipEditOp.SetClipKeyframes(
                                    segmentIndex = null,
                                    keyframes = reframe.keyframes,
                                ),
                            )
                        }
                    } else {
                        val baseStartMs = primaryIndices.minOf { it.second.srcStartMs }
                        for ((idx, seg) in primaryIndices) {
                            add(
                                ClipEditOp.SetClipCrop(
                                    segmentIndex = idx,
                                    cropRect = reframe.cropRect,
                                    cropFitMode = CropFitMode.FILL,
                                ),
                            )
                            if (reframe.keyframes.isNotEmpty()) {
                                val segRelStart = (seg.srcStartMs - baseStartMs).coerceAtLeast(0L)
                                val segRelEnd = (seg.srcEndMs - baseStartMs).coerceAtLeast(segRelStart + 1L)
                                val segKfs = buildList {
                                    val startState = KeyframeInterpolator.evaluate(reframe.keyframes, segRelStart)
                                    add(
                                        TransformKeyframe(
                                            timeMs = 0L,
                                            scale = startState.scale,
                                            translateX = startState.translateX,
                                            translateY = startState.translateY,
                                            rotationDegrees = startState.rotationDegrees,
                                            opacity = startState.opacity,
                                            easing = EasingKind.EASE_IN_OUT,
                                        ),
                                    )
                                    for (kf in reframe.keyframes) {
                                        if (kf.timeMs in (segRelStart + 1L)..segRelEnd) {
                                            add(kf.copy(timeMs = kf.timeMs - segRelStart))
                                        }
                                    }
                                }
                                add(
                                    ClipEditOp.SetClipKeyframes(
                                        segmentIndex = idx,
                                        keyframes = segKfs,
                                    ),
                                )
                            }
                        }
                    }
                }
                val snapshot = pipeline.applyPatchSnapshot(
                    planId = plan.planId,
                    patch = EditPatch(aspectRatio = targetAspect, addClipOps = ops),
                    scope = owner,
                )
                if (!operations.isCurrent(revision)) return@launch
                check(pipeline.isCurrentScope(owner) && snapshot.plan.planId == plan.planId) { "剪辑工程已切换，请刷新。" }
                publish(
                    snapshot = snapshot,
                    owner = owner,
                    uri = uri,
                    replaceSource = false,
                    syncNotice = "已完成主体追踪裁切 · ${reframe.keyframes.size} 个关键帧",
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (operations.isCurrent(revision)) {
                    state = state.copy(
                        isAutoReframing = false,
                        errorMessage = failure.message ?: "自动追踪裁切失败",
                    )
                }
            }
        }
    }

    fun addAuxiliaryAsset(uri: Uri, kind: AssetKind, useAsVoiceover: Boolean = false) {
        val plan = state.plan ?: return
        val primaryUri = state.sourceUri ?: return
        val previous = sessionScope ?: return
        if (state.isAddingAsset) return
        val revision = beginOperation()
        runCatching {
            appContext.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val asrSettings = state
        state = state.copy(isAddingAsset = true, errorMessage = null)
        activeJob = scope.launch {
            try {
                val owner = selectedScope(previous)
                if (!operations.isCurrent(revision)) return@launch
                val (primaryAsr, fallbackAsr, shouldTranscribe) = withContext(Dispatchers.IO) {
                    val localReady = LocalSenseVoiceAsrTranscriber(appContext).takeIf { it.isAvailable() }
                    if (kind == AssetKind.AUDIO || useAsVoiceover) {
                        val (pref, backup) = buildAsrPair(asrSettings)
                        Triple(pref, backup, true)
                    } else if (kind == AssetKind.VIDEO && localReady != null) {
                        // Transcribe auxiliary video clips locally for free so multi-clip talking-head edits have full dialogue.
                        Triple(localReady, null, true)
                    } else {
                        Triple(null, null, false)
                    }
                }
                val added = withContext(Dispatchers.IO) {
                    pipeline.addAssetFromUri(
                        planId = plan.planId,
                        uri = uri,
                        kind = if (useAsVoiceover) AssetKind.AUDIO else kind,
                        transcribeAudio = shouldTranscribe,
                        useAsVoiceover = useAsVoiceover,
                        asrTranscriber = primaryAsr,
                        fallbackAsrTranscriber = fallbackAsr,
                        scope = owner,
                    )
                }
                if (!operations.isCurrent(revision)) return@launch
                check(pipeline.isCurrentScope(owner) && added.snapshot.plan.planId == plan.planId) { "剪辑工程已切换，请刷新。" }
                val label = added.asset.label ?: added.asset.assetId
                val notice = when {
                    useAsVoiceover -> "已导入主配音并完成本地转写 · $label"
                    kind == AssetKind.AUDIO -> "已导入音频并完成本地转写 · $label"
                    else -> "已加入素材池 · $label"
                }
                publish(
                    snapshot = added.snapshot,
                    owner = owner,
                    uri = primaryUri,
                    replaceSource = false,
                    syncNotice = notice,
                )
                if (kind == AssetKind.VIDEO) {
                    indexAssetPool(onlyAssetId = added.asset.assetId)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (operations.isCurrent(revision)) {
                    state = state.copy(
                        isAddingAsset = false,
                        errorMessage = failure.message ?: "添加素材失败",
                    )
                }
            }
        }
    }

    fun saveCustomTtsConfig(
        baseUrl: String,
        apiKey: String,
        model: String,
        voice: String,
        instructions: String,
    ) {
        val saved = OpenAiCompatibleTtsClient.saveConfig(appContext, baseUrl, apiKey, model, voice, instructions)
        VideoVoiceoverSynthesizer.savePreferredProvider(appContext, VoiceoverProvider.CUSTOM_OPENAI)
        state = state.copy(
            voiceoverProvider = VoiceoverProvider.CUSTOM_OPENAI,
            customTtsConfig = saved,
            syncBannerMessage = if (saved.isConfigured) {
                "已保存通用配音配置 · ${saved.voice}"
            } else {
                "已更新通用配音配置"
            },
        )
    }

    fun saveAzureTtsConfig(
        region: String,
        apiKey: String,
        voice: String,
        style: String = "",
        pitchSemitones: Float = 0f,
    ) {
        val saved = AzureSpeechTtsClient.saveConfig(appContext, region, apiKey, voice, style, pitchSemitones)
        VideoVoiceoverSynthesizer.savePreferredProvider(appContext, VoiceoverProvider.AZURE)
        state = state.copy(
            voiceoverProvider = VoiceoverProvider.AZURE,
            azureTtsConfig = saved,
            syncBannerMessage = if (saved.isConfigured) {
                "已保存微软语音配置 · ${saved.region}"
            } else {
                "已更新微软语音配置"
            },
        )
    }

    internal fun synthesizeVoiceover(req: VoiceoverSubmitRequest) {
        val plan = state.plan ?: return
        val uri = state.sourceUri ?: return
        val previous = sessionScope ?: return
        if (state.isSynthesizingVoiceover || state.isApplyingPatch) return
        val cleanScript = req.script.trim()
        if (cleanScript.isEmpty()) return

        VideoVoiceoverSynthesizer.savePreferredProvider(appContext, req.provider)
        val savedCustom = if (req.provider == VoiceoverProvider.CUSTOM_OPENAI) {
            OpenAiCompatibleTtsClient.saveConfig(
                appContext,
                req.customBaseUrl,
                req.customApiKey,
                req.customModel,
                req.customVoice,
                req.customInstructions,
            )
        } else {
            state.customTtsConfig
        }
        val savedAzure = if (req.provider == VoiceoverProvider.AZURE) {
            AzureSpeechTtsClient.saveConfig(
                appContext,
                req.azureRegion,
                req.azureApiKey,
                req.azureVoice,
                req.azureStyle,
                req.azurePitchSemitones,
            )
        } else {
            state.azureTtsConfig
        }

        val voiceForProvider = when (req.provider) {
            VoiceoverProvider.CUSTOM_OPENAI -> savedCustom.voice
            VoiceoverProvider.AZURE -> savedAzure.voice
            VoiceoverProvider.LOCAL_KOKORO, VoiceoverProvider.AUTO -> req.localVoice
        }

        val revision = beginOperation()
        state = state.copy(
            voiceoverProvider = req.provider,
            customTtsConfig = savedCustom,
            azureTtsConfig = savedAzure,
            isSynthesizingVoiceover = true,
            errorMessage = null,
        )
        activeJob = scope.launch {
            try {
                val owner = selectedScope(previous)
                if (!operations.isCurrent(revision)) return@launch
                val added = pipeline.synthesizeAndAttachVoiceover(
                    planId = plan.planId,
                    script = cleanScript,
                    voice = voiceForProvider,
                    speed = req.speed,
                    provider = req.provider,
                    pitchSemitones = if (req.provider == VoiceoverProvider.AZURE) savedAzure.pitchSemitones else null,
                    style = if (req.provider == VoiceoverProvider.AZURE) savedAzure.style.ifBlank { null } else null,
                    instructions = if (req.provider == VoiceoverProvider.CUSTOM_OPENAI) savedCustom.instructions.ifBlank { null } else null,
                    customConfig = savedCustom,
                    azureConfig = savedAzure,
                    scope = owner,
                )
                if (!operations.isCurrent(revision)) return@launch
                check(pipeline.isCurrentScope(owner) && added.snapshot.plan.planId == plan.planId) {
                    "剪辑工程已切换，请刷新。"
                }
                state = state.copy(activeSheet = VideoStudioSheet.NONE)
                publish(
                    snapshot = added.snapshot,
                    owner = owner,
                    uri = uri,
                    replaceSource = false,
                    syncNotice = "已合成并挂载配音 · ${added.asset.label ?: added.asset.assetId} · v${added.snapshot.activeVersion}",
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (operations.isCurrent(revision)) {
                    state = state.copy(
                        isSynthesizingVoiceover = false,
                        errorMessage = failure.message ?: "AI 配音合成失败",
                    )
                }
            }
        }
    }

    fun clearOverlays() {
        applyPatch(EditPatch(clearOverlays = true))
    }

    fun clearPipTracks() {
        applyPatch(EditPatch(clearPipTracks = true))
    }

    fun clearAudioTracks() {
        applyPatch(EditPatch(clearAudioTracks = true))
    }

    fun addBuiltinSfx(sfx: com.agclio.core.video.BuiltinSfx) {
        val plan = state.plan ?: return
        val outStartMs = mapSourceToOutputMs(plan, state.currentSourceMs)
        val clipId = "${sfx.assetId}_${System.currentTimeMillis() % 100_000}"
        val clip = com.agclio.core.video.AudioTrackClip(
            clipId = clipId,
            assetId = sfx.assetId,
            role = com.agclio.core.video.AudioTrackRole.SFX,
            srcStartMs = 0L,
            srcEndMs = sfx.durationMs,
            outStartMs = outStartMs,
            outEndMs = outStartMs + sfx.durationMs,
            volume = 0.85f,
            looping = false,
            fadeInMs = 0,
            fadeOutMs = 60,
            duckUnderSpeech = false,
        )
        applyPatch(EditPatch(addAudioTracks = listOf(clip)))
        state = state.copy(
            activeSheet = VideoStudioSheet.NONE,
            syncBannerMessage = "已添加音效 · ${sfx.titleZh}",
        )
    }

    fun refreshPersonalBgms(syncToBridge: Boolean = false) {
        scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                com.agclio.core.video.VideoBgmLibrary.listAll(appContext)
            }
            state = state.copy(personalBgms = loaded)
            if (syncToBridge && loaded.isNotEmpty()) {
                val captured = runCatching { pipeline.captureScope() }.getOrNull() ?: return@launch
                for (entry in loaded) {
                    runCatching { pipeline.upsertPersonalBgm(entry, captured) }
                }
            }
        }
    }

    fun importPersonalBgm(
        uri: Uri,
        sourceLabel: String? = null,
        deleteTempSourceFile: Boolean = false,
    ) {
        if (state.isImportingBgm) return
        state = state.copy(isImportingBgm = true, errorMessage = null)
        scope.launch {
            try {
                val tempFile = if (deleteTempSourceFile && uri.scheme.equals("file", ignoreCase = true)) {
                    uri.path?.let { java.io.File(it) }
                } else {
                    null
                }
                val entry = com.agclio.core.video.VideoBgmLibrary.importFromMediaUri(
                    context = appContext,
                    uri = uri,
                    sourceLabel = sourceLabel,
                    deleteSourceFileAfter = tempFile,
                )
                runCatching { pipeline.upsertPersonalBgm(entry) }
                val updated = withContext(Dispatchers.IO) {
                    com.agclio.core.video.VideoBgmLibrary.listAll(appContext)
                }
                state = state.copy(
                    personalBgms = updated,
                    isImportingBgm = false,
                    activeSheet = VideoStudioSheet.BGM_LIBRARY,
                    syncBannerMessage = "已存入 BGM 曲库 · ${entry.title}",
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                state = state.copy(
                    isImportingBgm = false,
                    errorMessage = err.message ?: "提取 BGM 失败",
                )
            }
        }
    }

    fun mountPersonalBgm(entry: com.agclio.core.video.PersonalBgmEntry, startFromPeak: Boolean = false) {
        if (state.plan == null) return
        val startMs = if (startFromPeak) entry.peakTimesMs.firstOrNull() ?: 0L else 0L
        val clip = com.agclio.core.video.AudioTrackClip(
            clipId = "bgm_main",
            assetId = entry.assetId,
            role = com.agclio.core.video.AudioTrackRole.BGM,
            srcStartMs = startMs,
            srcEndMs = null,
            outStartMs = 0L,
            outEndMs = null,
            volume = 0.35f,
            looping = true,
            fadeInMs = 300,
            fadeOutMs = 600,
            duckUnderSpeech = true,
        )
        applyPatch(EditPatch(addAudioTracks = listOf(clip)))
        val suffix = if (startFromPeak && startMs > 0L) "（从高潮切入）" else ""
        state = state.copy(
            activeSheet = VideoStudioSheet.NONE,
            syncBannerMessage = "已挂载 BGM · ${entry.title}$suffix",
        )
    }

    fun deletePersonalBgm(assetId: String) {
        scope.launch {
            val removed = withContext(Dispatchers.IO) {
                com.agclio.core.video.VideoBgmLibrary.delete(appContext, assetId)
            }
            if (removed) {
                runCatching { pipeline.deletePersonalBgm(assetId) }
                val updated = withContext(Dispatchers.IO) {
                    com.agclio.core.video.VideoBgmLibrary.listAll(appContext)
                }
                state = state.copy(
                    personalBgms = updated,
                    syncBannerMessage = "已从个人曲库移除 BGM",
                )
            }
        }
    }

    private fun mapSourceToOutputMs(plan: EditPlan, sourceMs: Long): Long {
        for (seg in plan.keptSegments) {
            if (sourceMs in seg.srcStartMs..seg.srcEndMs) {
                val delta = (sourceMs - seg.srcStartMs).coerceAtLeast(0L)
                val speed = seg.speed.coerceIn(0.25f, 4f)
                return seg.outStartMs + (delta / speed).toLong()
            }
        }
        return plan.keptSegments.lastOrNull { it.srcEndMs <= sourceMs }?.outEndMs ?: 0L
    }

    fun replaceTranscriptTerm(from: String, to: String) {
        val src = from.trim()
        val dst = to.trim()
        if (src.isEmpty() || dst.isEmpty() || src == dst) return
        applyPatch(EditPatch(mergeReplaceTerms = mapOf(src to dst)))
    }

    fun setCustomCrop(cropRect: CropRect?, scale: Float, fitMode: CropFitMode? = null) {
        val ops = mutableListOf<ClipEditOp>(
            ClipEditOp.SetClipCrop(
                segmentIndex = null,
                cropRect = cropRect,
                cropFitMode = fitMode,
            ),
            ClipEditOp.SetClipTransform(
                segmentIndex = null,
                scale = scale.coerceIn(0.5f, 3.0f),
            ),
        )
        applyPatch(EditPatch(addClipOps = ops))
    }

    fun setFlipTransform(flipHorizontal: Boolean? = null, flipVertical: Boolean? = null) {
        applyPatch(
            EditPatch(
                addClipOps = listOf(
                    ClipEditOp.SetClipTransform(
                        segmentIndex = null,
                        flipHorizontal = flipHorizontal,
                        flipVertical = flipVertical,
                    ),
                ),
            ),
        )
    }

    fun setPrimaryAudio(volume: Float?, muted: Boolean?) {
        applyPatch(
            EditPatch(
                addClipOps = listOf(
                    ClipEditOp.SetClipAudio(
                        segmentIndex = null,
                        volume = volume?.coerceIn(0f, 2f),
                        muted = muted,
                    ),
                ),
            ),
        )
    }

    fun applySpeedCurvePreset(preset: String?, intensity: Float = 0.8f) {
        val plan = state.plan ?: return
        val activeSeg = VideoStudioUiLogic.findActiveSegment(plan, state.currentSourceMs)
            ?: plan.keptSegments.firstOrNull()
            ?: return
        val op: ClipEditOp = if (preset.isNullOrBlank()) {
            ClipEditOp.SetClipSpeed(segmentIndex = activeSeg.index, speed = 1f)
        } else {
            ClipEditOp.SetSpeedCurve(
                segmentIndex = activeSeg.index,
                preset = preset,
                intensity = intensity.coerceIn(0.3f, 1f),
            )
        }
        applyPatch(EditPatch(addClipOps = listOf(op)))
    }

    fun updateAudioTrack(updated: AudioTrackClip) {
        val plan = state.plan ?: return
        val next = plan.audioTracks.map { if (it.clipId == updated.clipId) updated else it }
        applyPatch(EditPatch(audioTracks = next))
    }

    fun removeAudioTrack(clipId: String) {
        applyPatch(EditPatch(removeAudioTrackIds = listOf(clipId)))
    }

    fun updateOverlay(updated: OverlayItem) {
        val plan = state.plan ?: return
        val next = plan.overlays.map { if (it.overlayId == updated.overlayId) updated else it }
        applyPatch(EditPatch(overlays = next))
    }

    fun removeOverlay(overlayId: String) {
        applyPatch(EditPatch(removeOverlayIds = listOf(overlayId)))
    }

    fun updatePipTrack(updated: PipTrackItem) {
        val plan = state.plan ?: return
        val next = plan.pipTracks.map { if (it.pipId == updated.pipId) updated else it }
        applyPatch(EditPatch(pipTracks = next))
    }

    fun removePipTrack(pipId: String) {
        applyPatch(EditPatch(removePipTrackIds = listOf(pipId)))
    }

    fun setVisualEffect(kind: VisualEffectKind?, intensity: Float = 0.6f) {
        val effects = if (kind == null) {
            emptyList()
        } else {
            listOf(VisualEffectSpec(kind = kind, intensity = intensity.coerceIn(0.1f, 1f)))
        }
        applyPatch(
            EditPatch(
                addClipOps = listOf(
                    ClipEditOp.SetClipEffects(
                        segmentIndex = null,
                        effects = effects,
                    ),
                ),
            ),
        )
    }

    fun setClipTransition(kind: TransitionKind, durationMs: Int = 280) {
        val transition = if (kind == TransitionKind.NONE) {
            null
        } else {
            ClipTransition(kind = kind, durationMs = durationMs.coerceIn(100, 1200))
        }
        applyPatch(
            EditPatch(
                addClipOps = listOf(
                    ClipEditOp.SetClipTransition(
                        segmentIndex = null,
                        transitionIn = transition,
                    ),
                ),
            ),
        )
    }

    fun setColorGrade(grade: ColorGrade?) {
        applyPatch(
            EditPatch(
                addClipOps = listOf(
                    ClipEditOp.SetClipColor(
                        segmentIndex = null,
                        colorGrade = grade,
                    ),
                ),
            ),
        )
    }

    fun setShotSamplingMode(mode: ShotSamplingMode) {
        state = state.copy(shotSamplingMode = mode)
    }

    fun cancelIndexAssetPool() {
        pendingIndexAssetIds.clear()
        indexJob?.cancel()
        indexJob = null
        if (state.isIndexingShots || state.indexProgressLabel != null) {
            state = state.copy(isIndexingShots = false, indexProgressLabel = null)
        }
    }

    fun indexAssetPool(onlyAssetId: String? = null) {
        val plan = state.plan ?: return
        val previous = sessionScope ?: return
        if (state.isIndexingShots) {
            // Queue rapid back-to-back imported clips instead of silently dropping their scan.
            if (onlyAssetId != null && onlyAssetId !in pendingIndexAssetIds) {
                pendingIndexAssetIds.addLast(onlyAssetId)
            }
            return
        }
        val mode = state.shotSamplingMode
        state = state.copy(
            isIndexingShots = true,
            indexProgressLabel = "正在准备镜头扫描…",
            errorMessage = null,
        )
        indexJob?.cancel()
        indexJob = scope.launch {
            try {
                val owner = selectedScope(previous)
                val summary = pipeline.indexAssetShots(
                    plan = plan,
                    mode = mode,
                    onlyAssetId = onlyAssetId,
                    scope = owner,
                    onProgress = { current, total, assetLabel ->
                        scope.launch {
                            if (state.plan?.planId == plan.planId && state.isIndexingShots) {
                                state = state.copy(
                                    indexProgressLabel = "正在扫描 $current/$total · $assetLabel",
                                )
                            }
                        }
                    },
                )
                if (state.plan?.planId == plan.planId && pipeline.isCurrentScope(owner)) {
                    state = state.copy(
                        isIndexingShots = false,
                        indexProgressLabel = null,
                        shotCards = summary.storyboard.shotCards,
                        shotSheet = summary.storyboard.shotSheet,
                        contactSheetCount = summary.storyboard.contactSheetCount,
                        syncBannerMessage = "已索引 ${summary.shotCount} 个镜头 · 生成 ${summary.contactSheetCount} 张 3×3 拼图",
                    )
                    val nextQueued = pendingIndexAssetIds.removeFirstOrNull()
                    if (nextQueued != null) {
                        indexAssetPool(onlyAssetId = nextQueued)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (state.plan?.planId == plan.planId) {
                    state = state.copy(
                        isIndexingShots = false,
                        indexProgressLabel = null,
                        errorMessage = failure.message ?: "素材镜头扫描失败",
                    )
                    val nextQueued = pendingIndexAssetIds.removeFirstOrNull()
                    if (nextQueued != null) {
                        indexAssetPool(onlyAssetId = nextQueued)
                    }
                }
            }
        }
    }

    fun batchExportLosslessSlices() {
        val plan = state.plan ?: return
        if (state.isSlicingExport) return
        val cards = state.shotCards
        if (cards.isEmpty()) return
        state = state.copy(isSlicingExport = true, errorMessage = null)
        sliceJob?.cancel()
        sliceJob = scope.launch {
            try {
                val res = pipeline.exportLosslessSlices(plan, cards)
                if (state.plan?.planId == plan.planId) {
                    val destHint = if (res.savedToGallery) "已存入相册 Movies/AgclioSlices" else "已保存到本地缓存"
                    val msg = if (res.exportedCount > 0) {
                        "无损切出 ${res.exportedCount} 个独立素材 · $destHint"
                    } else {
                        "暂无可导出的保留切片，请先扫描素材"
                    }
                    state = state.copy(
                        isSlicingExport = false,
                        syncBannerMessage = msg,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (state.plan?.planId == plan.planId) {
                    state = state.copy(
                        isSlicingExport = false,
                        errorMessage = failure.message ?: "批量无损切素材失败",
                    )
                }
            }
        }
    }

    fun openShotPickerForEntry(entryId: String) {
        state = state.copy(
            replacingEntryId = entryId,
            activeSheet = VideoStudioSheet.SHOT_PICKER,
        )
    }

    fun updateShotEntryStatus(entryId: String, status: ShotEntryStatus) {
        val plan = state.plan ?: return
        val sheet = state.shotSheet ?: return
        val previous = sessionScope ?: return
        val updatedSheet = sheet.copy(
            entries = sheet.entries.map { entry ->
                if (entry.entryId == entryId) entry.copy(status = status) else entry
            },
        )
        saveShotSheetInternal(plan.planId, previous, updatedSheet)
    }

    fun replaceShotEntryWithCard(entryId: String, card: ShotCard) {
        val plan = state.plan ?: return
        val sheet = state.shotSheet ?: return
        val previous = sessionScope ?: return
        val updatedSheet = sheet.copy(
            entries = sheet.entries.map { entry ->
                if (entry.entryId == entryId) {
                    entry.copy(
                        assetId = card.assetId,
                        shotId = card.shotId,
                        srcStartMs = card.startMs,
                        srcEndMs = card.endMs,
                        status = ShotEntryStatus.REPLACED,
                    )
                } else {
                    entry
                }
            },
        )
        state = state.copy(replacingEntryId = null, activeSheet = VideoStudioSheet.NONE)
        saveShotSheetInternal(plan.planId, previous, updatedSheet)
    }

    private fun saveShotSheetInternal(
        planId: String,
        previous: VideoBridgeClient.Scope,
        updatedSheet: ShotSheet,
    ) {
        val previousSheet = state.shotSheet
        val revision = beginOperation()
        state = state.copy(shotSheet = updatedSheet, isApplyingPatch = true, errorMessage = null)
        activeJob = scope.launch {
            try {
                val owner = selectedScope(previous)
                if (!operations.isCurrent(revision)) return@launch
                val saved = pipeline.setShotSheet(planId, updatedSheet, scope = owner)
                if (operations.isCurrent(revision) && state.plan?.planId == planId && pipeline.isCurrentScope(owner)) {
                    state = state.copy(shotSheet = saved, isApplyingPatch = false)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (operations.isCurrent(revision) && state.plan?.planId == planId) {
                    state = state.copy(
                        shotSheet = previousSheet,
                        isApplyingPatch = false,
                        errorMessage = failure.message ?: "更新分镜表失败",
                    )
                }
            }
        }
    }

    fun compileShotSheet() {
        val plan = state.plan ?: return
        val uri = state.sourceUri ?: return
        val previous = sessionScope ?: return
        if (state.shotSheet == null || state.isApplyingPatch) return
        val revision = beginOperation()
        state = state.copy(isApplyingPatch = true, errorMessage = null)
        activeJob = scope.launch {
            try {
                val owner = selectedScope(previous)
                if (!operations.isCurrent(revision)) return@launch
                val snapshot = pipeline.compileShotSheetSnapshot(plan.planId, scope = owner)
                if (!operations.isCurrent(revision)) return@launch
                check(pipeline.isCurrentScope(owner) && snapshot.plan.planId == plan.planId) { "剪辑工程已切换，请刷新。" }
                publish(
                    snapshot = snapshot,
                    owner = owner,
                    uri = uri,
                    replaceSource = false,
                    syncNotice = "已编译分镜 · v${snapshot.activeVersion}",
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (operations.isCurrent(revision)) {
                    state = state.copy(
                        isApplyingPatch = false,
                        errorMessage = failure.message ?: "编译分镜表失败",
                    )
                }
            }
        }
    }

    fun startExport(aiInterpolation: Boolean = false) {
        val uri = state.sourceUri ?: return
        val plan = state.plan ?: return
        val previous = sessionScope ?: return
        if (state.isExporting) return
        exportJob?.cancel()
        val revision = ++exportRevision
        val resolution = state.exportResolution
        val includeSrt = state.exportIncludeSrt
        val exportDir = File(appContext.cacheDir, "video_exports").apply { mkdirs() }
        val outputFile = File(exportDir, "agclio_${plan.planId}_v${plan.version}.mp4")
        fun stillSelected() = revision == exportRevision && state.sourceUri == uri &&
            state.plan?.planId == plan.planId && state.activeVersion == plan.version
        state = state.copy(exportState = Media3VideoEngine.ExportState.Preparing,
            savedToGalleryMessage = null, errorMessage = null)
        exportJob = scope.launch {
            try {
                val owner = selectedScope(previous)
                if (!stillSelected()) return@launch
                pipeline.export(sourceUri = uri, plan = plan, outputFile = outputFile,
                    resolution = resolution, includeSrt = includeSrt, scope = owner,
                    aiInterpolation = aiInterpolation).collect { next ->
                    if (stillSelected()) {
                        check(pipeline.isCurrentScope(owner)) { "视频服务所属环境已切换。" }
                        state = state.copy(exportState = next)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (stillSelected()) state = state.copy(exportState =
                    Media3VideoEngine.ExportState.Failed(failure.message ?: "硬件导出失败"))
            }
        }
    }

    fun saveExportedToGallery(file: File) {
        if (saveGalleryJob?.isActive == true) return
        val revision = exportRevision
        saveGalleryJob = scope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    val values = ContentValues().apply {
                        put(MediaStore.Video.Media.DISPLAY_NAME, file.name)
                        put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                        put(
                            MediaStore.Video.Media.RELATIVE_PATH,
                            "${Environment.DIRECTORY_MOVIES}/Agclio",
                        )
                        put(MediaStore.Video.Media.IS_PENDING, 1)
                    }
                    val resolver = appContext.contentResolver
                    val targetUri = resolver.insert(
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                        values,
                    ) ?: error("无法创建相册视频条目")
                    try {
                        val out = resolver.openOutputStream(targetUri) ?: error("无法写入相册")
                        out.use { stream ->
                            file.inputStream().use { input -> input.copyTo(stream) }
                        }
                        values.clear()
                        values.put(MediaStore.Video.Media.IS_PENDING, 0)
                        resolver.update(targetUri, values, null, null)
                    } catch (err: Exception) {
                        runCatching { resolver.delete(targetUri, null, null) }
                        throw err
                    }
                }
            }
            if (revision != exportRevision) return@launch
            state = state.copy(
                savedToGalleryMessage = if (saved.isSuccess) {
                    "已保存到相册 Movies/Agclio"
                } else {
                    saved.exceptionOrNull()?.message ?: "保存相册失败"
                },
            )
        }
    }

    fun hasIntroCover(plan: EditPlan? = state.plan): Boolean =
        plan != null && pipeline.hasIntroCoverSegment(plan)

    fun setCoverCustomImage(uri: Uri?) {
        state = state.copy(coverCustomImageUri = uri, coverStatusMessage = null)
    }

    fun saveCoverToGallery(spec: CoverSpec, sourceBitmap: Bitmap) {
        val plan = state.plan ?: return
        if (state.isSavingCover) return
        state = state.copy(isSavingCover = true, coverStatusMessage = null, errorMessage = null)
        scope.launch {
            try {
                val rendered = withContext(Dispatchers.Default) {
                    VideoCoverRenderer.renderCoverBitmap(sourceBitmap, spec, previewScale = 1f)
                }
                try {
                    val fileName = "agclio_cover_${plan.planId.take(8)}_${System.currentTimeMillis()}.png"
                    VideoCoverRenderer.saveCoverToGallery(appContext, rendered, fileName)
                } finally {
                    if (!rendered.isRecycled) rendered.recycle()
                }
                state = state.copy(
                    isSavingCover = false,
                    coverStatusMessage = "已保存高清封面到相册 Pictures/AgclioCovers",
                    syncBannerMessage = "高清封面已保存到相册",
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                state = state.copy(
                    isSavingCover = false,
                    coverStatusMessage = null,
                    errorMessage = failure.message ?: "保存封面失败",
                )
            }
        }
    }

    fun applyCoverAsIntroFrame(spec: CoverSpec, sourceBitmap: Bitmap, durationMs: Long) {
        val plan = state.plan ?: return
        val uri = state.sourceUri ?: return
        val previous = sessionScope ?: return
        if (state.isSavingCover || state.isApplyingPatch) return
        val revision = beginOperation()
        state = state.copy(isSavingCover = true, isApplyingPatch = true, coverStatusMessage = null, errorMessage = null)
        activeJob = scope.launch {
            try {
                val owner = selectedScope(previous)
                if (!operations.isCurrent(revision)) return@launch
                val rendered = withContext(Dispatchers.Default) {
                    VideoCoverRenderer.renderCoverBitmap(sourceBitmap, spec, previewScale = 1f)
                }
                val coverDir = File(appContext.filesDir, "video-covers").apply { mkdirs() }
                val coverFile = File(coverDir, "cover_${plan.planId.take(8)}_${System.currentTimeMillis()}.png")
                val coverW = rendered.width
                val coverH = rendered.height
                try {
                    VideoCoverRenderer.saveCoverToFile(rendered, coverFile)
                } finally {
                    if (!rendered.isRecycled) rendered.recycle()
                }
                if (!operations.isCurrent(revision)) return@launch
                val snapshot = pipeline.applyCoverIntroFrame(
                    planId = plan.planId,
                    plan = plan,
                    coverFile = coverFile,
                    coverWidth = coverW,
                    coverHeight = coverH,
                    durationMs = durationMs,
                    scope = owner,
                )
                if (!operations.isCurrent(revision)) return@launch
                check(pipeline.isCurrentScope(owner) && snapshot.plan.planId == plan.planId) {
                    "剪辑工程已切换，请刷新。"
                }
                val secLabel = String.format(Locale.US, "%.2f 秒", durationMs / 1000.0)
                state = state.copy(
                    isSavingCover = false,
                    coverStatusMessage = "已写入视频首帧（$secLabel）· 导出时自动生效",
                )
                publish(
                    snapshot = snapshot,
                    owner = owner,
                    uri = uri,
                    replaceSource = false,
                    syncNotice = "已写入视频首帧封面 · v${snapshot.activeVersion}",
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (operations.isCurrent(revision)) {
                    state = state.copy(
                        isSavingCover = false,
                        isApplyingPatch = false,
                        errorMessage = failure.message ?: "写入视频首帧失败",
                    )
                }
            }
        }
    }

    fun setPreviewEngine(engine: PreviewRenderEngine) {
        prefs.edit().putString(KEY_PREVIEW_ENGINE, engine.prefValue).apply()
        state = state.copy(
            previewEngine = engine,
            syncBannerMessage = if (engine == PreviewRenderEngine.COMPOSITION_WYSIWYG) {
                "已切换为 Media3 同源硬件预览（所见即所得）"
            } else {
                "已切换为轻量兼容预览模式"
            },
        )
    }

    fun fallbackPreviewToCompat(reason: String) {
        if (state.previewEngine == PreviewRenderEngine.EXOPLAYER_COMPAT) return
        prefs.edit().putString(KEY_PREVIEW_ENGINE, PreviewRenderEngine.EXOPLAYER_COMPAT.prefValue).apply()
        state = state.copy(
            previewEngine = PreviewRenderEngine.EXOPLAYER_COMPAT,
            syncBannerMessage = "当前机型同源预览受限，已自动回退轻量兼容预览（$reason）",
        )
    }

    fun saveBrollConfig(pexelsKey: String, pixabayKey: String) {
        val saved = VideoBrollLibrary.saveConfig(appContext, pexelsKey, pixabayKey)
        state = state.copy(
            brollConfig = saved,
            syncBannerMessage = if (saved.hasLiveProvider) {
                "已保存免费在线空镜 Key 并同步给智能体"
            } else {
                "已清除在线空镜 Key，使用内置 CC0 精选空镜"
            },
        )
    }

    fun insertStockBroll(item: BrollCatalogItem, asPip: Boolean) {
        val plan = state.plan ?: return
        val uri = state.sourceUri ?: return
        val previous = sessionScope ?: return
        if (state.isInsertingBroll || state.isApplyingPatch) return
        val revision = beginOperation()
        state = state.copy(isInsertingBroll = true, errorMessage = null)
        activeJob = scope.launch {
            try {
                val owner = selectedScope(previous)
                if (!operations.isCurrent(revision)) return@launch
                val cached = VideoBrollLibrary.ensureDownloaded(appContext, item)
                    ?: error("下载空镜「${item.title}」失败，请检查网络后重试")
                if (!operations.isCurrent(revision)) return@launch
                val added = withContext(Dispatchers.IO) {
                    pipeline.addAssetFromUri(
                        planId = plan.planId,
                        uri = Uri.fromFile(cached),
                        kind = item.kind,
                        label = item.title,
                        transcribeAudio = false,
                        useAsVoiceover = false,
                        scope = owner,
                    )
                }
                if (!operations.isCurrent(revision)) return@launch
                val outTotal = plan.stats.outputDurationMs.coerceAtLeast(1000L)
                val outStart = VideoStudioUiLogic.mapSourceToOutputMs(plan, state.currentSourceMs)
                    .coerceIn(0L, (outTotal - 500L).coerceAtLeast(0L))
                val clipDur = item.durationMs.coerceIn(2000L, 4000L)
                val outEnd = (outStart + clipDur).coerceAtMost(outTotal)
                val patch = if (asPip) {
                    EditPatch(
                        addPipTracks = listOf(
                            PipTrackItem(
                                pipId = "pip_broll_${System.currentTimeMillis()}",
                                assetId = added.asset.assetId,
                                outStartMs = outStart,
                                outEndMs = outEnd,
                                x = 0.72f,
                                y = 0.26f,
                                scale = 0.36f,
                                muted = true,
                            ),
                        ),
                    )
                } else {
                    EditPatch(
                        addClipOps = listOf(
                            ClipEditOp.InsertBroll(
                                assetId = added.asset.assetId,
                                outStartMs = outStart,
                                outEndMs = outEnd,
                                keepPrimaryAudio = true,
                            ),
                        ),
                    )
                }
                val snapshot = withContext(Dispatchers.IO) {
                    pipeline.applyPatchSnapshot(plan.planId, patch, scope = owner)
                }
                if (!operations.isCurrent(revision)) return@launch
                check(pipeline.isCurrentScope(owner) && snapshot.plan.planId == plan.planId) {
                    "剪辑工程已切换，请刷新。"
                }
                state = state.copy(isInsertingBroll = false, activeSheet = VideoStudioSheet.NONE)
                publish(
                    snapshot = snapshot,
                    owner = owner,
                    uri = uri,
                    replaceSource = false,
                    syncNotice = if (asPip) {
                        "已叠入空镜画中画 · ${item.title}"
                    } else {
                        "已插入空镜切镜（保留原声）· ${item.title}"
                    },
                )
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                if (operations.isCurrent(revision)) {
                    state = state.copy(
                        isInsertingBroll = false,
                        errorMessage = e.message ?: "插入空镜失败",
                    )
                }
            }
        }
    }

    fun addCatalogSticker(entry: StickerCatalogEntry) {
        val plan = state.plan ?: return
        val uri = state.sourceUri ?: return
        val previous = sessionScope ?: return
        if (state.isApplyingPatch) return
        val revision = beginOperation()
        state = state.copy(isApplyingPatch = true, errorMessage = null)
        activeJob = scope.launch {
            try {
                val owner = selectedScope(previous)
                if (!operations.isCurrent(revision)) return@launch
                val cached = VideoStickerLibrary.ensureDownloaded(appContext, entry.assetId)
                    ?: error("下载贴纸「${entry.title}」失败，请检查网络后重试")
                check(cached.isFile)
                if (!operations.isCurrent(revision)) return@launch
                val outTotal = plan.stats.outputDurationMs.coerceAtLeast(1000L)
                val outStart = VideoStudioUiLogic.mapSourceToOutputMs(plan, state.currentSourceMs)
                    .coerceIn(0L, (outTotal - 500L).coerceAtLeast(0L))
                val outEnd = (outStart + 2500L).coerceAtMost(outTotal)
                val overlay = OverlayItem(
                    overlayId = "stk_${System.currentTimeMillis()}",
                    kind = OverlayKind.STICKER,
                    text = entry.title,
                    outStartMs = outStart,
                    outEndMs = outEnd,
                    position = OverlayPosition.CENTER,
                    assetId = entry.assetId,
                    x = 0.5f,
                    y = 0.36f,
                    scale = 0.28f,
                    entranceAnim = OverlayEntranceAnim.POP,
                )
                val snapshot = pipeline.applyPatchSnapshot(
                    planId = plan.planId,
                    patch = EditPatch(addOverlays = listOf(overlay)),
                    scope = owner,
                )
                if (!operations.isCurrent(revision)) return@launch
                check(pipeline.isCurrentScope(owner) && snapshot.plan.planId == plan.planId) {
                    "剪辑工程已切换，请刷新。"
                }
                publish(
                    snapshot = snapshot,
                    owner = owner,
                    uri = uri,
                    replaceSource = false,
                    syncNotice = "已添加贴纸「${entry.title}」· v${snapshot.activeVersion}",
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (operations.isCurrent(revision)) {
                    state = state.copy(
                        isApplyingPatch = false,
                        errorMessage = failure.message ?: "添加贴纸失败",
                    )
                }
            }
        }
    }

    fun attachRecordedVoiceover(wavFile: File, durationMs: Long) {
        val plan = state.plan ?: return
        val uri = state.sourceUri ?: return
        val previous = sessionScope ?: return
        if (state.isSynthesizingVoiceover || state.isApplyingPatch) return
        val revision = beginOperation()
        state = state.copy(isSynthesizingVoiceover = true, isApplyingPatch = true, errorMessage = null)
        activeJob = scope.launch {
            try {
                val owner = selectedScope(previous)
                if (!operations.isCurrent(revision)) return@launch
                val outStart = VideoStudioUiLogic.mapSourceToOutputMs(plan, state.currentSourceMs).coerceAtLeast(0L)
                val snapshot = pipeline.attachRecordedVoiceover(
                    planId = plan.planId,
                    wavFile = wavFile,
                    durationMs = durationMs,
                    outStartMs = outStart,
                    scope = owner,
                )
                if (!operations.isCurrent(revision)) return@launch
                check(pipeline.isCurrentScope(owner) && snapshot.plan.planId == plan.planId) {
                    "剪辑工程已切换，请刷新。"
                }
                state = state.copy(isSynthesizingVoiceover = false, activeSheet = VideoStudioSheet.NONE)
                publish(
                    snapshot = snapshot,
                    owner = owner,
                    uri = uri,
                    replaceSource = false,
                    syncNotice = "已挂载现场录音配音 · v${snapshot.activeVersion}",
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (operations.isCurrent(revision)) {
                    state = state.copy(
                        isSynthesizingVoiceover = false,
                        isApplyingPatch = false,
                        errorMessage = failure.message ?: "挂载录音配音失败",
                    )
                }
            }
        }
    }

    fun removeCoverIntroFrame() {
        val plan = state.plan ?: return
        val uri = state.sourceUri ?: return
        val previous = sessionScope ?: return
        if (state.isSavingCover || state.isApplyingPatch) return
        val revision = beginOperation()
        state = state.copy(isSavingCover = true, isApplyingPatch = true, coverStatusMessage = null, errorMessage = null)
        activeJob = scope.launch {
            try {
                val owner = selectedScope(previous)
                if (!operations.isCurrent(revision)) return@launch
                val snapshot = pipeline.removeCoverIntroFrame(plan.planId, plan, scope = owner)
                if (!operations.isCurrent(revision)) return@launch
                if (snapshot == null) {
                    state = state.copy(isSavingCover = false, isApplyingPatch = false)
                    return@launch
                }
                check(pipeline.isCurrentScope(owner) && snapshot.plan.planId == plan.planId) {
                    "剪辑工程已切换，请刷新。"
                }
                state = state.copy(isSavingCover = false, coverStatusMessage = "已移除视频首帧封面")
                publish(
                    snapshot = snapshot,
                    owner = owner,
                    uri = uri,
                    replaceSource = false,
                    syncNotice = "已移除视频首帧封面 · v${snapshot.activeVersion}",
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (operations.isCurrent(revision)) {
                    state = state.copy(
                        isSavingCover = false,
                        isApplyingPatch = false,
                        errorMessage = failure.message ?: "移除首帧封面失败",
                    )
                }
            }
        }
    }

    fun buildShareIntent(file: File): Intent? = runCatching {
        val authority = "${appContext.packageName}.fileprovider"
        val contentUri = FileProvider.getUriForFile(appContext, authority, file)
        Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, contentUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }.getOrNull()

    fun saveAsrConfig(
        endpoint: String,
        apiKey: String,
        model: String,
        preferCloud: Boolean = state.preferCloudAsr,
    ) {
        val cleanEndpoint = endpoint.trim()
        val cleanKey = apiKey.trim()
        val cleanModel = model.trim().ifEmpty { "whisper-1" }
        val cleanPreferCloud = preferCloud && cleanEndpoint.isNotBlank() && cleanKey.isNotBlank()
        KeystoreSecretPrefs.set(appContext, SECRET_NAMESPACE, KEY_ASR_API_KEY, cleanKey)
        prefs.edit()
            .putString(KEY_ASR_ENDPOINT, cleanEndpoint)
            .remove(KEY_ASR_API_KEY)
            .putString(KEY_ASR_MODEL, cleanModel)
            .putBoolean(KEY_PREFER_CLOUD_ASR, cleanPreferCloud)
            .apply()
        state = state.copy(
            asrEndpoint = cleanEndpoint,
            asrApiKey = cleanKey,
            asrModel = cleanModel,
            preferCloudAsr = cleanPreferCloud,
            activeSheet = VideoStudioSheet.NONE,
        )
    }

    fun setTranscriptFilter(filter: TranscriptFilter) {
        state = state.copy(transcriptFilter = filter)
    }

    fun openSheet(sheet: VideoStudioSheet) {
        state = state.copy(
            activeSheet = sheet,
            cloudSyncTarget = if (sheet == VideoStudioSheet.DRAFTS) {
                pipeline.cloudSyncTargetInfo()
            } else {
                state.cloudSyncTarget
            },
            cloudSyncStatus = if (sheet == VideoStudioSheet.DRAFTS) null else state.cloudSyncStatus,
        )
    }

    fun refreshRemoteDrafts() {
        val target = pipeline.cloudSyncTargetInfo()
        state = state.copy(cloudSyncTarget = target, cloudSyncStatus = null)
        if (target == null || state.isCloudSyncing) return
        state = state.copy(isCloudSyncing = true, errorMessage = null)
        scope.launch {
            try {
                val items = pipeline.listRemoteDrafts()
                state = state.copy(
                    isCloudSyncing = false,
                    remoteDrafts = items,
                    cloudSyncStatus = if (items.isEmpty()) "云端暂无视频草稿" else null,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                state = state.copy(
                    isCloudSyncing = false,
                    cloudSyncStatus = failure.message ?: "读取云端草稿失败",
                )
            }
        }
    }

    fun uploadDraftToCloud(planId: String, includePrimaryVideo: Boolean) {
        if (state.isCloudSyncing) return
        val previous = recentScope ?: sessionScope
        val target = pipeline.cloudSyncTargetInfo()
        if (target == null) {
            state = state.copy(
                cloudSyncTarget = null,
                cloudSyncStatus = "请先前往「设置 → 备份与云端」配置 S3 / R2 或 WebDAV",
            )
            return
        }
        state = state.copy(
            cloudSyncTarget = target,
            isCloudSyncing = true,
            cloudSyncStatus = if (includePrimaryVideo) "正在打包原视频并上传云端…" else "正在上传轻工程包…",
            errorMessage = null,
        )
        scope.launch {
            try {
                val owner = if (previous != null) selectedScope(previous) else pipeline.captureScope()
                check(pipeline.isCurrentScope(owner)) { "视频服务所属环境已切换，请重试。" }
                val res = pipeline.uploadDraftToCloud(
                    planId = planId,
                    includePrimaryVideo = includePrimaryVideo,
                    scope = owner,
                )
                val sizeMb = String.format(Locale.US, "%.1f MB", res.sizeBytes / (1024.0 * 1024.0))
                val modeLabel = if (res.mode == "full") "完整包" else "轻工程包"
                state = state.copy(
                    isCloudSyncing = false,
                    cloudSyncStatus = "已上传到 ${res.target.providerLabel} · $modeLabel ($sizeMb)",
                    syncBannerMessage = "已同步草稿到 ${res.target.providerLabel} · ${res.title}",
                )
                refreshRemoteDrafts()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                state = state.copy(
                    isCloudSyncing = false,
                    cloudSyncStatus = failure.message ?: "上传云端草稿失败",
                )
            }
        }
    }

    fun restoreDraftFromCloud(remoteName: String) {
        if (state.isCloudSyncing) return
        val previous = recentScope ?: sessionScope
        state = state.copy(
            isCloudSyncing = true,
            cloudSyncStatus = "正在从云端下载并恢复草稿…",
            errorMessage = null,
        )
        scope.launch {
            try {
                val owner = if (previous != null) selectedScope(previous) else pipeline.captureScope()
                check(pipeline.isCurrentScope(owner)) { "视频服务所属环境已切换，请重试。" }
                val restored = pipeline.restoreDraftFromCloud(remoteName = remoteName, scope = owner)
                val refreshed = runCatching { pipeline.listSessions(scope = owner) }.getOrDefault(state.recentSessions)
                val primaryUriStr = restored.snapshot.plan.probe.contentUri
                val note = if (restored.missingPrimarySource) {
                    "已恢复轻工程草稿（不含原视频），请重新关联原视频后导出。"
                } else {
                    "已从云端恢复草稿并可直接继续剪辑"
                }
                state = state.copy(
                    isCloudSyncing = false,
                    recentSessions = refreshed,
                    cloudSyncStatus = note,
                )
                if (!restored.missingPrimarySource && !primaryUriStr.isNullOrBlank()) {
                    publish(
                        snapshot = restored.snapshot,
                        owner = owner,
                        uri = Uri.parse(primaryUriStr),
                        replaceSource = true,
                        syncNotice = note,
                    )
                    state = state.copy(activeSheet = VideoStudioSheet.NONE)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                state = state.copy(
                    isCloudSyncing = false,
                    cloudSyncStatus = failure.message ?: "恢复云端草稿失败",
                )
            }
        }
    }

    fun deleteRemoteDraft(remoteName: String) {
        if (state.isCloudSyncing) return
        state = state.copy(isCloudSyncing = true, cloudSyncStatus = null)
        scope.launch {
            try {
                pipeline.deleteRemoteDraft(remoteName)
                state = state.copy(
                    isCloudSyncing = false,
                    remoteDrafts = state.remoteDrafts.filterNot { it.remoteName == remoteName },
                    cloudSyncStatus = "已删除云端草稿",
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                state = state.copy(
                    isCloudSyncing = false,
                    cloudSyncStatus = failure.message ?: "删除云端草稿失败",
                )
            }
        }
    }

    fun dismissSheet() {
        state = state.copy(activeSheet = VideoStudioSheet.NONE)
    }

    fun setShowSafeZone(show: Boolean) {
        state = state.copy(showSafeZone = show)
    }

    fun setComparingOriginal(comparing: Boolean) {
        state = state.copy(isComparingOriginal = comparing)
    }

    fun updatePlaybackState(planId: String, version: Int, uri: Uri, sourceMs: Long, playing: Boolean) {
        val plan = state.plan ?: return
        if (plan.planId != planId || plan.version != version || state.sourceUri != uri) return
        state = state.copy(currentSourceMs = sourceMs.coerceIn(0L, plan.probe.durationMs), isPlaying = playing)
    }

    fun setExportResolution(resolution: Media3VideoEngine.ExportResolution) {
        state = state.copy(exportResolution = resolution)
    }

    fun setExportIncludeSrt(include: Boolean) {
        state = state.copy(exportIncludeSrt = include)
    }

    fun clearError() {
        state = state.copy(errorMessage = null)
    }

    private fun buildAsrPair(state: VideoStudioUiState): Pair<AsrTranscriber?, AsrTranscriber?> {
        val local = LocalSenseVoiceAsrTranscriber(appContext).takeIf { it.isAvailable() }
        val cloud = if (state.hasCloudAsrConfig) {
            CloudAsrClient(
                endpointUrl = state.asrEndpoint,
                apiKey = state.asrApiKey,
                model = state.asrModel,
            )
        } else {
            null
        }
        return when {
            state.preferCloudAsr && cloud != null -> cloud to local
            local != null -> local to cloud
            else -> cloud to null
        }
    }

    companion object {
        private const val PREFS_NAME = "agclio_video_studio_ui"
        private const val SECRET_NAMESPACE = "video_studio"
        private const val KEY_ASR_ENDPOINT = "asr_endpoint"
        private const val KEY_ASR_API_KEY = "asr_api_key"
        private const val KEY_ASR_MODEL = "asr_model"
        private const val KEY_PREFER_CLOUD_ASR = "prefer_cloud_asr"
        private const val KEY_PREVIEW_ENGINE = "preview_render_engine"
    }
}


