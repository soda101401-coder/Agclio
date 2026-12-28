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

enum class VideoStudioSheet {
    NONE,
    ASPECT,
    CAPTION,
    PACING,
    EXPORT,
    ASR_CONFIG,
    LINK_IMPORT,
    AI_EDIT,
    TREND_BROWSER,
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
    private var refreshJob: Job? = null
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
        ),
    )
        private set


    private fun beginOperation(): Long {
        val revision = operations.advance()
        activeJob?.cancel()
        refreshJob?.cancel()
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
        )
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
                val asr = withContext(Dispatchers.IO) { buildAsrTranscriberOrNull(asrSettings) }
                val result = pipeline.ingestVideo(videoUri = uri, asrTranscriber = asr, initialRequest = initialRequest,
                    scope = owner, onStage = { stage ->
                        scope.launch { if (current(revision, owner) && state.ingestStage != null) state = state.copy(ingestStage = stage) }
                    })
                if (!operations.isCurrent(revision)) return@launch
                check(pipeline.isCurrentScope(owner)) { "视频服务所属环境已切换，请重试。" }
                publish(result.snapshot, owner, uri, replaceSource = true, audioNote = result.audioSkippedReason)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (operations.isCurrent(revision)) state = state.copy(ingestStage = null,
                    errorMessage = failure.message ?: "视频解析失败，请重试")
            }
        }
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
                sessionScope = null
                state = state.copy(sourceUri = null, plan = null, activeVersion = 0, versionCount = 0, parentVersion = null,
                    request = EditRequest(), currentSourceMs = 0L, isPlaying = false, isComparingOriginal = false,
                    ingestStage = null, isApplyingPatch = false, quotedTokenIds = emptySet(), activeSheet = VideoStudioSheet.NONE,
                    exportState = null, savedToGalleryMessage = null, audioSkippedReason = null, errorMessage = null, syncBannerMessage = null)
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

    fun startExport() {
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
                    resolution = resolution, includeSrt = includeSrt, scope = owner).collect { next ->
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
        val revision = exportRevision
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

    private fun buildAsrTranscriberOrNull(state: VideoStudioUiState): AsrTranscriber? {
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


