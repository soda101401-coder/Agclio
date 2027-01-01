package com.agclio.ui.video

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.setValue
import com.agclio.core.video.AsrTranscriber
import com.agclio.core.video.AzureSpeechTtsClient
import com.agclio.core.video.CloudAsrClient
import com.agclio.core.video.EditPatch
import com.agclio.core.video.EditPlan
import com.agclio.core.video.EditRequest
import com.agclio.core.video.LocalSenseVoiceAsrTranscriber
import com.agclio.core.video.Media3VideoEngine
import com.agclio.core.video.OpenAiCompatibleTtsClient
import com.agclio.core.video.VideoBridgeClient
import com.agclio.core.video.VideoBrollLibrary
import com.agclio.core.video.VideoStudioPipeline
import com.agclio.core.video.VideoVoiceoverSynthesizer
import com.agclio.data.local.AppVoiceModels
import com.agclio.data.local.KeystoreSecretPrefs
import com.agclio.core.resources.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Thin Compose state controller forwarding all editing mutations to Rust `local-bridge`
 * via [VideoStudioPipeline] and rendering authoritative `EditPlan` snapshots.
 */
class VideoStudioController(
    context: Context,
    internal val scope: CoroutineScope,
    internal val pipeline: VideoStudioPipeline = VideoStudioPipeline(context),
) {
    internal val appContext = context.applicationContext
    internal fun str(@StringRes resId: Int, vararg formatArgs: Any): String =
        if (formatArgs.isEmpty()) appContext.getString(resId)
        else appContext.getString(resId, *formatArgs)
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    internal var activeJob: Job? = null
    internal var exportJob: Job? = null
    private var refreshJob: Job? = null
    private var storyboardJob: Job? = null
    internal var indexJob: Job? = null
    internal val pendingIndexAssetIds = ArrayDeque<String>()
    internal var sliceJob: Job? = null
    internal var saveGalleryJob: Job? = null
    internal var sessionScope: VideoBridgeClient.Scope? = null
    internal data class VoiceoverDraftKey(val owner: String, val planId: String)
    private val voiceoverDrafts = mutableStateMapOf<VoiceoverDraftKey, com.agclio.core.video.VideoVoiceoverRecorder.RecordedClip?>()
    private fun voiceoverDraftPref(key: VoiceoverDraftKey): String =
        "pending_voiceover_" + java.util.UUID.nameUUIDFromBytes(
            "${key.owner}\n${key.planId}".toByteArray(Charsets.UTF_8),
        )

    internal fun recordedVoiceoverDraft(key: VoiceoverDraftKey): com.agclio.core.video.VideoVoiceoverRecorder.RecordedClip? {
        if (voiceoverDrafts.containsKey(key)) return voiceoverDrafts[key]
        // Reopen the same project after leaving the screen; no directory scan or inferred owner.
        return runCatching {
            val raw = prefs.getString(voiceoverDraftPref(key), null) ?: return null
            val data = org.json.JSONObject(raw)
            val name = data.getString("file")
            require(java.io.File(name).name == name && name.isNotBlank())
            val file = java.io.File(com.agclio.core.video.VideoMediaFolder.RECORDING.directory(appContext), name)
            com.agclio.core.video.VideoVoiceoverRecorder.RecordedClip(
                file, data.getLong("durationMs"), data.getInt("sampleRate"),
            )
        }.getOrNull()
    }

    internal fun saveRecordedVoiceoverDraft(
        key: VoiceoverDraftKey,
        clip: com.agclio.core.video.VideoVoiceoverRecorder.RecordedClip?,
    ) {
        voiceoverDrafts[key] = clip
        val editor = prefs.edit()
        if (clip == null) editor.remove(voiceoverDraftPref(key))
        else editor.putString(voiceoverDraftPref(key), org.json.JSONObject()
            .put("file", clip.file.name)
            .put("durationMs", clip.durationMs)
            .put("sampleRate", clip.sampleRate).toString())
        editor.apply()
    }
    internal fun voiceoverDraftKey(): VoiceoverDraftKey? {
        val owner = sessionScope?.owner ?: return null
        val planId = state.plan?.planId ?: return null
        return VoiceoverDraftKey(owner, planId)
    }
    internal var recentScope: VideoBridgeClient.Scope? = null
    private var recentRevision = 0L
    internal val operations = VideoOperationEpoch()
    internal var recordedVoiceoverMountRevision: Long? = null
    internal var exportRevision = 0L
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
        internal set

    init {
        refreshImportedFonts()
    }


    internal fun beginOperation(): Long {
        val revision = operations.advance()
        // Retire the exact mounting lane before another project operation owns the busy flags.
        if (recordedVoiceoverMountRevision != null) {
            recordedVoiceoverMountRevision = null
            state = state.copy(isSynthesizingVoiceover = false, isApplyingPatch = false)
        }
        activeJob?.cancel()
        refreshJob?.cancel()
        if (state.isSeparatingStems) {
            state = state.copy(isSeparatingStems = false, isApplyingPatch = false, stemSeparationProgress = null, stemSeparationStatus = null)
        }
        return revision
    }

    internal fun current(revision: Long, owner: VideoBridgeClient.Scope): Boolean =
        operations.isCurrent(revision) && pipeline.isCurrentScope(owner)

    /** A successful source, URI, native plan, actual request and version are one projection. */
    internal fun publish(snapshot: VideoBridgeClient.SessionSnapshot, owner: VideoBridgeClient.Scope, uri: Uri,
        replaceSource: Boolean, audioNote: String? = state.audioSkippedReason, syncNotice: String? = null) {
        require(snapshot.plan.probe.contentUri == uri.toString() &&
            snapshot.activeVersion == snapshot.plan.version && snapshot.versionCount >= snapshot.activeVersion) {
            str(R.string.video_err_plan_mismatch)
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
            voiceoverDraftScript = if (replaceSource || changedVersion) "" else previous.voiceoverDraftScript,
            sourceUri = uri, plan = snapshot.plan, request = snapshot.request,
            previewEngine = if (replaceSource || changedVersion) {
                // Automatic fallback belongs to the failed version. A new native version may
                // be renderable; preserve an explicitly chosen compatibility preference.
                PreviewRenderEngine.fromPref(prefs.getString(KEY_PREVIEW_ENGINE, null))
            } else previous.previewEngine,
            activeVersion = snapshot.activeVersion, versionCount = snapshot.versionCount, parentVersion = snapshot.parentVersion,
            ingestStage = null, isApplyingPatch = false, errorMessage = null, audioSkippedReason = audioNote,
            currentSourceMs = if (replaceSource) startMs else previous.currentSourceMs.coerceIn(0L, snapshot.plan.probe.durationMs.coerceAtLeast(0L)),
            currentOutputMs = if (replaceSource) 0L else previous.currentOutputMs.coerceIn(0L, snapshot.plan.stats.outputDurationMs.coerceAtLeast(0L)),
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

    internal suspend fun selectedScope(previous: VideoBridgeClient.Scope): VideoBridgeClient.Scope {
        val owner = if (pipeline.isCurrentScope(previous)) previous else pipeline.captureScope()
        require(owner.owner == previous.owner) { str(R.string.video_err_storage_switched_reselect) }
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
                check(pipeline.isCurrentScope(owner)) { str(R.string.video_err_service_env_switched_retry) }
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
                check(pipeline.isCurrentScope(owner)) { str(R.string.video_err_service_env_switched_retry) }
                publish(result.snapshot, owner, result.resolvedUri, replaceSource = true, audioNote = result.audioSkippedReason)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (operations.isCurrent(revision)) state = state.copy(ingestStage = null,
                    errorMessage = failure.message ?: str(R.string.video_state_parse_failed))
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
                check(pipeline.isCurrentScope(owner)) { str(R.string.video_err_service_env_switched_retry) }
                val snapshot = pipeline.applyPatchSnapshot(
                    plan.planId, patch.copy(expectedVersion = patch.expectedVersion ?: plan.version), scope = owner,
                )
                if (!operations.isCurrent(revision)) return@launch
                check(pipeline.isCurrentScope(owner) && snapshot.plan.planId == plan.planId) { str(R.string.video_err_project_switched_refresh) }
                publish(snapshot, owner, uri, replaceSource = false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (operations.isCurrent(revision)) state = state.copy(isApplyingPatch = false,
                    errorMessage = failure.message ?: str(R.string.video_state_update_plan_failed))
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
                check(pipeline.isCurrentScope(owner)) { str(R.string.video_err_service_env_switched_retry) }
                val snapshot = pipeline.undoSession(plan.planId, scope = owner)
                if (!operations.isCurrent(revision)) return@launch
                check(pipeline.isCurrentScope(owner) && snapshot.plan.planId == plan.planId) { str(R.string.video_err_project_switched_refresh) }
                publish(snapshot, owner, uri, replaceSource = false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (operations.isCurrent(revision)) state = state.copy(isApplyingPatch = false,
                    errorMessage = failure.message ?: str(R.string.video_state_rollback_failed))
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
        if (state.isBusyIngesting || state.isApplyingPatch || state.isSeparatingStems) return
        refreshJob?.cancel()
        refreshJob = scope.launch {
            try {
                val owner = selectedScope(previous)
                if (!operations.isCurrent(revision)) return@launch
                check(pipeline.isCurrentScope(owner)) { str(R.string.video_err_service_env_switched_retry) }
                val snapshot = pipeline.getSession(planId, scope = owner)
                if (!current(revision, owner) || state.plan?.planId != planId ||
                    state.sourceUri != uri || state.activeVersion != initialVersion ||
                    snapshot.plan.planId != planId) return@launch
                val versionChanged = snapshot.activeVersion != initialVersion
                if (versionChanged || snapshot.versionCount != state.versionCount || snapshot.plan != state.plan ||
                    snapshot.request != state.request || snapshot.parentVersion != state.parentVersion) {
                    publish(snapshot, owner, uri, replaceSource = false,
                        syncNotice = if (versionChanged) str(R.string.video_state_synced_agent_fmt, snapshot.activeVersion) else state.syncBannerMessage)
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
                    request = EditRequest(), currentSourceMs = 0L, currentOutputMs = 0L, isPlaying = false, isComparingOriginal = false,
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
                check(pipeline.isCurrentScope(owner)) { str(R.string.video_err_service_env_switched_retry) }
                val snapshot = pipeline.getSession(summary.planId, scope = owner)
                if (!operations.isCurrent(revision)) return@launch
                check(pipeline.isCurrentScope(owner) && snapshot.plan.planId == summary.planId) { str(R.string.video_err_project_switched_refresh) }
                // Summary URI may be stale. Only Rust's actual plan can attest the source.
                val uri = snapshot.plan.probe.contentUri?.takeIf { it.isNotBlank() }?.let(Uri::parse)
                    ?: error(str(R.string.video_state_missing_source_video))
                withContext(Dispatchers.IO) {
                    appContext.contentResolver.openFileDescriptor(uri, "r")?.use { }
                        ?: error(str(R.string.video_state_unreadable_source_video))
                }
                if (!operations.isCurrent(revision)) return@launch
                check(pipeline.isCurrentScope(owner)) { str(R.string.video_err_storage_switched) }
                publish(snapshot, owner, uri, replaceSource = true, audioNote = null)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (operations.isCurrent(revision)) state = state.copy(isApplyingPatch = false,
                    errorMessage = failure.message ?: str(R.string.video_state_restore_failed))
            }
        }
    }

    fun renameSession(planId: String, newTitle: String) {
        val previous = recentScope ?: sessionScope
        scope.launch {
            try {
                val owner = if (previous != null) selectedScope(previous) else pipeline.captureScope()
                check(pipeline.isCurrentScope(owner)) { str(R.string.video_err_service_env_switched_retry) }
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
                        syncBannerMessage = str(R.string.video_state_draft_renamed),
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                state = state.copy(errorMessage = failure.message ?: str(R.string.video_state_rename_draft_failed))
            }
        }
    }

    fun deleteSession(planId: String) {
        val previous = recentScope ?: sessionScope
        val deletingActive = state.plan?.planId == planId
        scope.launch {
            try {
                val owner = if (previous != null) selectedScope(previous) else pipeline.captureScope()
                check(pipeline.isCurrentScope(owner)) { str(R.string.video_err_service_env_switched_retry) }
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
                        currentOutputMs = 0L,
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
                        syncBannerMessage = str(R.string.video_state_draft_deleted),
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
                        syncBannerMessage = str(R.string.video_state_draft_deleted),
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                state = state.copy(errorMessage = failure.message ?: str(R.string.video_state_delete_draft_failed))
            }
        }
    }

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

    fun dismissSheet() {
        state = state.copy(activeSheet = VideoStudioSheet.NONE)
    }

    fun setPreviewEngine(engine: PreviewRenderEngine) {
        prefs.edit().putString(KEY_PREVIEW_ENGINE, engine.prefValue).apply()
        state = state.copy(
            previewEngine = engine,
            syncBannerMessage = if (engine == PreviewRenderEngine.COMPOSITION_WYSIWYG) {
                str(R.string.video_state_preview_switched_wysiwyg)
            } else {
                str(R.string.video_state_preview_switched_compat)
            },
        )
    }

    fun fallbackPreviewToCompat(planId: String, version: Int, uri: Uri, reason: String) {
        if (state.plan?.planId != planId || state.activeVersion != version || state.sourceUri != uri) return
        if (state.previewEngine == PreviewRenderEngine.EXOPLAYER_COMPAT) return
        // Automatic fallback is scoped to the current source/project; only explicit choices are saved.
        state = state.copy(
            previewEngine = PreviewRenderEngine.EXOPLAYER_COMPAT,
            syncBannerMessage = str(R.string.video_state_preview_fallback_fmt, reason),
        )
    }

    fun setShowSafeZone(show: Boolean) {
        state = state.copy(showSafeZone = show)
    }

    fun setComparingOriginal(comparing: Boolean) {
        state = state.copy(isComparingOriginal = comparing)
    }

    fun updatePlaybackState(planId: String, version: Int, uri: Uri, sourceMs: Long, outputMs: Long, playing: Boolean) {
        val plan = state.plan ?: return
        if (plan.planId != planId || plan.version != version || state.sourceUri != uri) return
        state = state.copy(currentSourceMs = sourceMs.coerceIn(0L, plan.probe.durationMs),
            currentOutputMs = if (state.isComparingOriginal) state.currentOutputMs else outputMs.coerceIn(0L, plan.stats.outputDurationMs.coerceAtLeast(0L)),
            isPlaying = playing)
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

    internal fun buildAsrPair(state: VideoStudioUiState): Pair<AsrTranscriber?, AsrTranscriber?> {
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
