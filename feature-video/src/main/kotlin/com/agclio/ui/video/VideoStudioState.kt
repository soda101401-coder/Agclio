package com.agclio.ui.video

import android.content.ContentValues
import android.content.Context
import android.content.Intent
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
import com.agclio.data.local.KeystoreSecretPrefs
import com.agclio.core.video.CaptionEvent
import com.agclio.core.video.CaptionPreset
import com.agclio.core.video.CloudAsrClient
import com.agclio.core.video.LocalSenseVoiceAsrTranscriber
import com.agclio.core.video.EditPatch
import com.agclio.core.video.EditPlan
import com.agclio.core.video.EditRequest
import com.agclio.core.video.EditStyle
import com.agclio.core.video.KeptSegment
import com.agclio.core.video.Media3VideoEngine
import com.agclio.core.video.TokenKind
import com.agclio.core.video.VideoBridgeClient
import com.agclio.core.video.VideoStudioPipeline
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

enum class VideoStudioSheet {
    NONE,
    ASPECT,
    CAPTION,
    PACING,
    EXPORT,
    ASR_CONFIG,
    LINK_IMPORT,
    AI_EDIT,
}

@Immutable
data class VideoStudioUiState(
    val sourceUri: Uri? = null,
    val plan: EditPlan? = null,
    val request: EditRequest = EditRequest(),
    val activeVersion: Int = 0,
    val versionCount: Int = 0,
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
) {
    val isBusyIngesting: Boolean get() = ingestStage != null
    val isExporting: Boolean
        get() = exportState is Media3VideoEngine.ExportState.Preparing ||
            exportState is Media3VideoEngine.ExportState.Progress
    val canUndo: Boolean get() = activeVersion > 1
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
                return seg.outStartMs + (srcMs - seg.srcStartMs)
            }
        }
        return plan.keptSegments.last().outEndMs
    }

    fun mapOutputToSourceMs(plan: EditPlan, outMs: Long): Long {
        if (plan.keptSegments.isEmpty()) return outMs.coerceAtLeast(0L)
        val clamped = outMs.coerceAtLeast(0L)
        for (seg in plan.keptSegments) {
            if (clamped <= seg.outEndMs) {
                val offset = (clamped - seg.outStartMs).coerceAtLeast(0L)
                return (seg.srcStartMs + offset).coerceAtMost(seg.srcEndMs)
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

    var state by mutableStateOf(
        VideoStudioUiState(
            asrEndpoint = prefs.getString(KEY_ASR_ENDPOINT, "") ?: "",
            asrApiKey = KeystoreSecretPrefs.getOrMigratePlaintext(appContext, prefs, KEY_ASR_API_KEY, SECRET_NAMESPACE, KEY_ASR_API_KEY),
            asrModel = prefs.getString(KEY_ASR_MODEL, "whisper-1") ?: "whisper-1",
            preferCloudAsr = prefs.getBoolean(KEY_PREFER_CLOUD_ASR, false),
        ),
    )
        private set

    fun ingestVideo(uri: Uri) {
        activeJob?.cancel()
        exportJob?.cancel()
        runCatching {
            appContext.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        }
        state = state.copy(
            sourceUri = uri,
            ingestStage = VideoStudioPipeline.IngestStage.Probing,
            errorMessage = null,
            audioSkippedReason = null,
            exportState = null,
            savedToGalleryMessage = null,
            quotedTokenIds = emptySet(),
            activeSheet = VideoStudioSheet.NONE,
        )
        activeJob = scope.launch {
            runCatching {
                val asr = withContext(Dispatchers.IO) { buildAsrTranscriberOrNull() }
                pipeline.ingestVideo(
                    videoUri = uri,
                    asrTranscriber = asr,
                    initialRequest = state.request,
                    onStage = { stage ->
                        state = state.copy(ingestStage = stage)
                    },
                )
            }.onSuccess { result ->
                val initialStartMs = result.plan.keptSegments.firstOrNull()?.srcStartMs ?: 0L
                state = state.copy(
                    plan = result.plan,
                    activeVersion = result.plan.version,
                    versionCount = result.plan.version,
                    ingestStage = null,
                    audioSkippedReason = result.audioSkippedReason,
                    currentSourceMs = initialStartMs,
                    isPlaying = false,
                )
            }.onFailure { err ->
                state = state.copy(
                    ingestStage = null,
                    errorMessage = err.message ?: "视频解析失败，请重试",
                )
            }
        }
    }

    fun applyPatch(patch: EditPatch, updatedRequest: EditRequest? = null) {
        val plan = state.plan ?: return
        activeJob?.cancel()
        state = state.copy(
            isApplyingPatch = true,
            errorMessage = null,
            request = updatedRequest ?: state.request,
        )
        activeJob = scope.launch {
            runCatching {
                pipeline.applyPatch(plan.planId, patch)
            }.onSuccess { nextPlan ->
                state = state.copy(
                    plan = nextPlan,
                    activeVersion = nextPlan.version,
                    versionCount = maxOf(state.versionCount, nextPlan.version),
                    isApplyingPatch = false,
                )
            }.onFailure { err ->
                state = state.copy(
                    isApplyingPatch = false,
                    errorMessage = err.message ?: "更新剪辑方案失败",
                )
            }
        }
    }

    fun undoVersion() {
        val plan = state.plan ?: return
        val targetVersion = state.activeVersion - 1
        if (targetVersion < 1) return
        activeJob?.cancel()
        state = state.copy(isApplyingPatch = true, errorMessage = null)
        activeJob = scope.launch {
            runCatching {
                pipeline.selectVersion(plan.planId, targetVersion)
                pipeline.getSession(plan.planId)
            }.onSuccess { snapshot ->
                state = state.copy(
                    plan = snapshot.plan,
                    request = snapshot.request,
                    activeVersion = snapshot.activeVersion,
                    versionCount = snapshot.versionCount,
                    isApplyingPatch = false,
                )
            }.onFailure { err ->
                state = state.copy(
                    isApplyingPatch = false,
                    errorMessage = err.message ?: "回滚版本失败",
                )
            }
        }
    }

    /**
     * Pulls the latest authoritative session snapshot from Rust `local-bridge`
     * (e.g. after an agent edits the plan via `/api/mcp/video` while user was in Chat).
     */
    fun refreshActiveSession() {
        val planId = state.plan?.planId ?: return
        if (state.isBusyIngesting || state.isApplyingPatch) return
        scope.launch {
            runCatching {
                pipeline.getSession(planId)
            }.onSuccess { snapshot ->
                val versionChanged = snapshot.activeVersion != state.activeVersion
                if (versionChanged ||
                    snapshot.versionCount != state.versionCount ||
                    snapshot.plan != state.plan
                ) {
                    val validTokenIds = snapshot.plan.tokens.mapTo(HashSet()) { it.id }
                    state = state.copy(
                        plan = snapshot.plan,
                        request = snapshot.request,
                        activeVersion = snapshot.activeVersion,
                        versionCount = snapshot.versionCount,
                        quotedTokenIds = state.quotedTokenIds.filterTo(LinkedHashSet()) { it in validTokenIds },
                        syncBannerMessage = if (versionChanged) {
                            "已同步智能体修改 · v${snapshot.activeVersion}"
                        } else {
                            state.syncBannerMessage
                        },
                    )
                }
            }
        }
    }

    fun loadRecentSessions() {
        scope.launch {
            runCatching {
                pipeline.listSessions()
            }.onSuccess { sessions ->
                state = state.copy(recentSessions = sessions)
            }
        }
    }

    fun openSession(summary: VideoBridgeClient.SessionSummary) {
        activeJob?.cancel()
        exportJob?.cancel()
        state = state.copy(
            isApplyingPatch = true,
            errorMessage = null,
            exportState = null,
            savedToGalleryMessage = null,
            quotedTokenIds = emptySet(),
        )
        activeJob = scope.launch {
            runCatching {
                pipeline.getSession(summary.planId)
            }.onSuccess { snapshot ->
                val rawUri = summary.contentUri?.takeIf { it.isNotBlank() }
                    ?: snapshot.plan.probe.contentUri?.takeIf { it.isNotBlank() }
                val parsedUri = rawUri?.let { runCatching { Uri.parse(it) }.getOrNull() }
                if (parsedUri == null) {
                    state = state.copy(
                        isApplyingPatch = false,
                        errorMessage = "该历史工程缺少源视频访问权限，请重新选择视频文件。",
                    )
                    return@onSuccess
                }
                val initialStartMs = snapshot.plan.keptSegments.firstOrNull()?.srcStartMs ?: 0L
                state = state.copy(
                    sourceUri = parsedUri,
                    plan = snapshot.plan,
                    request = snapshot.request,
                    activeVersion = snapshot.activeVersion,
                    versionCount = snapshot.versionCount,
                    isApplyingPatch = false,
                    currentSourceMs = initialStartMs,
                    isPlaying = false,
                    audioSkippedReason = null,
                )
            }.onFailure { err ->
                state = state.copy(
                    isApplyingPatch = false,
                    errorMessage = err.message ?: "恢复剪辑工程失败",
                )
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
            updatedRequest = state.request.copy(removeFillers = false),
        )
    }

    fun resetEdits() {
        state = state.copy(quotedTokenIds = emptySet())
        val defaultReq = EditRequest()
        applyPatch(
            patch = EditPatch(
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
            ),
            updatedRequest = defaultReq,
        )
    }

    fun setAspectRatio(ratio: AspectRatio) {
        applyPatch(
            patch = EditPatch(aspectRatio = ratio),
            updatedRequest = state.request.copy(aspectRatio = ratio),
        )
    }

    fun setCaptionPreset(preset: CaptionPreset) {
        applyPatch(
            patch = EditPatch(captionPreset = preset),
            updatedRequest = state.request.copy(captionPreset = preset),
        )
    }

    fun setStyle(style: EditStyle) {
        applyPatch(
            patch = EditPatch(style = style),
            updatedRequest = state.request.copy(style = style),
        )
    }

    fun setRemovePauses(enabled: Boolean) {
        applyPatch(
            patch = EditPatch(removePauses = enabled),
            updatedRequest = state.request.copy(removePauses = enabled),
        )
    }

    fun setRemoveFillers(enabled: Boolean) {
        applyPatch(
            patch = EditPatch(removeFillers = enabled),
            updatedRequest = state.request.copy(removeFillers = enabled),
        )
    }

    fun setRemoveRetakes(enabled: Boolean) {
        applyPatch(
            patch = EditPatch(removeRetakes = enabled),
            updatedRequest = state.request.copy(removeRetakes = enabled),
        )
    }

    fun setPunchIn(enabled: Boolean) {
        applyPatch(
            patch = EditPatch(punchIn = enabled),
            updatedRequest = state.request.copy(punchIn = enabled),
        )
    }

    fun startExport() {
        val uri = state.sourceUri ?: return
        val plan = state.plan ?: return
        if (state.isExporting) return
        exportJob?.cancel()
        val exportDir = File(appContext.cacheDir, "video_exports").apply { mkdirs() }
        val outputFile = File(exportDir, "agclio_${plan.planId}_v${plan.version}.mp4")
        state = state.copy(
            exportState = Media3VideoEngine.ExportState.Preparing,
            savedToGalleryMessage = null,
            errorMessage = null,
        )
        exportJob = scope.launch {
            runCatching {
                pipeline.export(
                    sourceUri = uri,
                    plan = plan,
                    outputFile = outputFile,
                    resolution = state.exportResolution,
                    includeSrt = state.exportIncludeSrt,
                ).collect { next ->
                    state = state.copy(exportState = next)
                }
            }.onFailure { err ->
                state = state.copy(
                    exportState = Media3VideoEngine.ExportState.Failed(
                        err.message ?: "硬件导出失败",
                    ),
                )
            }
        }
    }

    fun saveExportedToGallery(file: File) {
        scope.launch {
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
                    resolver.openOutputStream(targetUri)?.use { out ->
                        file.inputStream().use { input -> input.copyTo(out) }
                    } ?: error("无法写入相册")
                    values.clear()
                    values.put(MediaStore.Video.Media.IS_PENDING, 0)
                    resolver.update(targetUri, values, null, null)
                }
            }
            state = state.copy(
                savedToGalleryMessage = if (saved.isSuccess) {
                    "已保存到相册 Movies/Agclio"
                } else {
                    saved.exceptionOrNull()?.message ?: "保存相册失败"
                },
            )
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
        state = state.copy(activeSheet = sheet)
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

    fun updatePlaybackState(sourceMs: Long, playing: Boolean) {
        state = state.copy(currentSourceMs = sourceMs, isPlaying = playing)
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

    private fun buildAsrTranscriberOrNull(): AsrTranscriber? {
        val local = LocalSenseVoiceAsrTranscriber(appContext)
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
            state.preferCloudAsr && cloud != null -> cloud
            local.isAvailable() -> local
            else -> cloud
        }
    }

    companion object {
        private const val PREFS_NAME = "agclio_video_studio_ui"
        private const val SECRET_NAMESPACE = "video_studio"
        private const val KEY_ASR_ENDPOINT = "asr_endpoint"
        private const val KEY_ASR_API_KEY = "asr_api_key"
        private const val KEY_ASR_MODEL = "asr_model"
        private const val KEY_PREFER_CLOUD_ASR = "prefer_cloud_asr"
    }
}
