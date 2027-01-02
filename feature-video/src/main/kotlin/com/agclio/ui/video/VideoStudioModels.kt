package com.agclio.ui.video

import android.net.Uri
import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import com.agclio.core.video.AzureSpeechTtsConfig
import com.agclio.core.video.BrollConfig
import com.agclio.core.video.CaptionEvent
import com.agclio.core.video.CropRect
import com.agclio.core.video.EditPlan
import com.agclio.core.video.EditRequest
import com.agclio.core.video.ImportedFont
import com.agclio.core.video.KeptSegment
import com.agclio.core.video.Media3VideoEngine
import com.agclio.core.video.OpenAiCompatibleTtsConfig
import com.agclio.core.video.OverlayItem
import com.agclio.core.video.PRIMARY_ASSET_ID
import com.agclio.core.video.PipTrackItem
import com.agclio.core.video.ShotCard
import com.agclio.core.video.ShotSamplingMode
import com.agclio.core.video.ShotSheet
import com.agclio.core.video.VideoBridgeClient
import com.agclio.core.video.VideoStudioPipeline
import com.agclio.core.video.VoiceoverProvider
import com.agclio.core.video.WordAnchor
import com.agclio.core.video.outputAtSource
import com.agclio.core.video.sourceAtOutput
import com.agclio.core.resources.R
import java.util.Locale

internal sealed interface VideoSeekRequest {
    data class Source(val ms: Long) : VideoSeekRequest
    data class Output(val ms: Long) : VideoSeekRequest
}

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

enum class PreviewRenderEngine(val prefValue: String, @StringRes val labelRes: Int) {
    COMPOSITION_WYSIWYG("composition_wysiwyg", R.string.video_adjust_engine_wysiwyg),
    EXOPLAYER_COMPAT("exoplayer_compat", R.string.video_adjust_engine_compat),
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
    val currentOutputMs: Long = 0L,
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
    val assetMemoryEntries: List<VideoBridgeClient.AssetMemoryEntry> = emptyList(),
    val isLoadingAssetMemory: Boolean = false,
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
            if (clamped < seg.outEndMs) {
                return seg.sourceAtOutput(clamped)
            }
        }
        return plan.keptSegments.last().srcEndMs
    }

    /** Keep the EDL sequence index: different assets may share the same source timestamps. */
    fun resolveOutputPlaylistPosition(plan: EditPlan, outMs: Long): Pair<Int, Long> {
        val segments = plan.keptSegments
        if (segments.isEmpty()) return 0 to 0L
        val position = outMs.coerceAtLeast(0L)
        val index = segments.indexOfFirst { position < it.outEndMs }.let { if (it < 0) segments.lastIndex else it }
        val segment = segments[index]
        return index to (segment.sourceAtOutput(position) - segment.srcStartMs).coerceIn(0L, segment.durationMs)
    }

    fun findActiveSegment(plan: EditPlan, srcMs: Long): KeptSegment? =
        plan.keptSegments.firstOrNull { srcMs in it.srcStartMs..it.srcEndMs }

    fun findActiveCaption(plan: EditPlan, outMs: Long): CaptionEvent? =
        plan.captions.firstOrNull { outMs in it.outStartMs until it.outEndMs }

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
        plan.overlays.filter { outMs in it.outStartMs until it.outEndMs }

    fun findActivePipTracks(plan: EditPlan, outMs: Long): List<PipTrackItem> =
        plan.pipTracks.filter { outMs in it.outStartMs until it.outEndMs }

    fun findActiveCaptionWordIndex(caption: CaptionEvent, outMs: Long): Int? {
        if (caption.words.isEmpty()) return null
        val idx = caption.words.indexOfFirst { outMs in it.outStartMs until it.outEndMs }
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
