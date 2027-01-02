package com.agclio.core.video

import android.content.Context
import android.net.Uri
import com.agclio.data.local.AndroidVoiceInference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import java.io.File
import java.util.Locale

/**
 * End-to-end Android video studio orchestrator bridging:
 * SAF zero-copy probe -> 16 kHz mono audio extract (+ silence guard) ->
 * On-device SenseVoice / Cloud ASR -> Rust `local-bridge` versioned `EditPlan` ->
 * Media3 hardware export.
 */
class VideoStudioPipeline(
    context: Context,
    private val bridgeClient: VideoBridgeClient = VideoBridgeClient(context),
) {
    private val appContext = context.applicationContext

    init {
        // Warm up the cached batch SenseVoice ONNX session as soon as Video Studio opens
        // so model loading overlaps with the user picking a video from storage.
        AndroidVoiceInference.prewarmBatchStt(appContext)
    }

    sealed interface IngestStage {
        data object Probing : IngestStage
        data object ExtractingAudio : IngestStage
        data object Transcribing : IngestStage
        data object Planning : IngestStage
    }

    data class IngestResult(
        val probe: MediaProbe,
        val snapshot: VideoBridgeClient.SessionSnapshot,
        val audioSkippedReason: String? = null,
        val resolvedUri: Uri = Uri.parse(probe.contentUri.orEmpty()),
    ) {
        val plan: EditPlan get() = snapshot.plan
    }

    /**
     * Ingests a SAF [videoUri] into a versioned `EditPlan v1` stored in Rust `local-bridge`.
     * Gracefully handles silent recordings, transient picker URIs, and ASR fallbacks.
     */
    suspend fun ingestVideo(
        videoUri: Uri,
        asrTranscriber: AsrTranscriber? = null,
        fallbackAsrTranscriber: AsrTranscriber? = null,
        language: String = "zh",
        initialRequest: EditRequest = EditRequest(),
        scope: VideoBridgeClient.Scope? = null,
        onStage: (IngestStage) -> Unit = {},
    ): IngestResult {
        val captured = scope ?: bridgeClient.captureScope()
        onStage(IngestStage.Probing)
        val durable = VideoSourceAccess.ensureDurableSourceUri(appContext, videoUri)
        val effectiveUri = durable.uri
        val probe = SafMediaProber.probe(appContext, effectiveUri)

        var skippedReason: String? = null
        val transcript = if (!probe.hasAudio) {
            skippedReason = "源视频无音轨，已跳过语音转写。"
            Transcript(language = language, tokens = emptyList())
        } else withContext(Dispatchers.IO) {
            val cacheDir = VideoTranscriptCache.cacheDir(appContext)
            // Only identical local-only decoder semantics may join import pre-transcription.
            // Explicit cloud/custom engines must not silently receive a different engine's result.
            val local = (asrTranscriber as? LocalSenseVoiceAsrTranscriber)?.takeIf { it.usesDefaultCacheContract }
            val fingerprint = if (local != null) {
                VideoTranscriptCache.resolveFingerprint(appContext, effectiveUri, probe.durationMs, language)
            } else null
            VideoTranscriptCache.shareLocalResult(
                dir = cacheDir,
                fingerprint = fingerprint,
                accept = { it.engine == "local_sensevoice" },
                fromCache = { it.transcript },
                stillCurrent = { VideoTranscriptCache.resolveFingerprint(appContext, effectiveUri, probe.durationMs, language) == fingerprint },
            ) {
                if (local != null || fallbackAsrTranscriber is LocalSenseVoiceAsrTranscriber) {
                    AndroidVoiceInference.prewarmBatchStt(appContext, language)
                }
                onStage(IngestStage.ExtractingAudio)
                val tempWav = File.createTempFile("agclio_video_asr_", ".wav", appContext.cacheDir)
                try {
                    when (val extracted = AudioTrackExtractor.extractTo16kMonoWav(appContext, effectiveUri, tempWav, sourceDurationMs = probe.durationMs)) {
                        AudioTrackExtractor.Result.NoAudioTrack -> {
                            skippedReason = "未检测到有效音轨，已跳过语音转写。"
                            Transcript(language = language, tokens = emptyList()) to null
                        }
                        is AudioTrackExtractor.Result.Silent -> {
                            skippedReason = "音轨峰值为 %.1f dBFS（判定为静音），已跳过转写。".format(Locale.US, extracted.peakDbfs)
                            Transcript(language = language, tokens = emptyList()) to null
                        }
                        is AudioTrackExtractor.Result.Extracted -> {
                            onStage(IngestStage.Transcribing)
                            val (resolvedTranscript, note) = transcribeWithFallback(
                                wavFile = extracted.wavFile,
                                sampleRate = extracted.sampleRate,
                                preferredTranscriber = asrTranscriber,
                                fallbackTranscriber = fallbackAsrTranscriber,
                                language = language,
                            )
                            skippedReason = note
                            val entry = if (fingerprint != null && note == null &&
                                VideoTranscriptCache.resolveFingerprint(appContext, effectiveUri, probe.durationMs, language) == fingerprint) {
                                CachedMediaTranscript(
                                    fingerprint = fingerprint,
                                    language = language,
                                    durationMs = extracted.durationMs,
                                    peakDbfs = extracted.peakDbfs,
                                    engine = "local_sensevoice",
                                    transcript = resolvedTranscript,
                                )
                            } else null
                            resolvedTranscript to entry
                        }
                    }
                } finally {
                    tempWav.delete()
                }
            }
        }

        onStage(IngestStage.Planning)
        val snapshot = bridgeClient.createSessionSnapshot(
            probe = probe,
            transcript = transcript,
            initialRequest = initialRequest,
            scope = captured,
        )
        val combinedNote = listOfNotNull(skippedReason, durable.warning)
            .joinToString(" ")
            .ifBlank { null }
        return IngestResult(
            probe = probe,
            snapshot = snapshot,
            audioSkippedReason = combinedNote,
            resolvedUri = effectiveUri,
        )
    }

    /** Eagerly pre-warms SenseVoice and populates the fingerprint cache in the background. */
    fun prewarmVideoTranscription(uri: Uri, durationMs: Long? = null, language: String = "zh") {
        VideoTranscriptCache.pretranscribeInBackground(appContext, uri, durationMs, language)
    }

    suspend fun captureScope(): VideoBridgeClient.Scope = bridgeClient.captureScope()
    fun isCurrentScope(scope: VideoBridgeClient.Scope): Boolean = bridgeClient.isCurrentScope(scope)
    fun sameScopeOwner(old: VideoBridgeClient.Scope, new: VideoBridgeClient.Scope): Boolean =
        bridgeClient.sameScopeOwner(old, new)

    suspend fun applyPatch(planId: String, patch: EditPatch): EditPlan = bridgeClient.applyPatch(planId, patch)

    suspend fun applyPatchSnapshot(planId: String, patch: EditPatch, scope: VideoBridgeClient.Scope? = null) =
        bridgeClient.applyPatchSnapshot(planId, patch, scope)

    suspend fun getSession(planId: String, scope: VideoBridgeClient.Scope? = null) = bridgeClient.getSession(planId, scope)

    suspend fun selectVersion(planId: String, version: Int): EditPlan = bridgeClient.selectVersion(planId, version)

    suspend fun selectVersionSnapshot(planId: String, version: Int, scope: VideoBridgeClient.Scope? = null) =
        bridgeClient.selectVersionSnapshot(planId, version, scope)

    suspend fun undoSession(planId: String, scope: VideoBridgeClient.Scope? = null) =
        bridgeClient.undoSession(planId, scope)

    suspend fun listSessions(scope: VideoBridgeClient.Scope? = null) = bridgeClient.listSessions(scope)

    suspend fun upsertPersonalBgm(entry: PersonalBgmEntry, scope: VideoBridgeClient.Scope? = null) =
        bridgeClient.upsertPersonalBgm(entry, scope)

    suspend fun deletePersonalBgm(assetId: String, scope: VideoBridgeClient.Scope? = null) =
        bridgeClient.deletePersonalBgm(assetId, scope)

    fun cloudSyncTargetInfo(): VideoDraftCloudSync.RemoteTargetInfo? =
        VideoDraftCloudSync.targetInfo(appContext)

    suspend fun listRemoteDrafts(): List<VideoDraftCloudSync.RemoteDraftItem> =
        VideoDraftCloudSync.listRemoteDrafts(appContext)

    suspend fun uploadDraftToCloud(
        planId: String,
        includePrimaryVideo: Boolean = false,
        passphrase: CharArray,
        scope: VideoBridgeClient.Scope? = null,
    ): VideoDraftCloudSync.UploadDraftResult = VideoDraftCloudSync.uploadDraft(
        context = appContext,
        bridgeClient = bridgeClient,
        planId = planId,
        includePrimaryVideo = includePrimaryVideo,
        passphrase = passphrase,
        scope = scope,
    )

    suspend fun restoreDraftFromCloud(
        remoteItem: VideoDraftCloudSync.RemoteDraftItem,
        passphrase: CharArray,
        scope: VideoBridgeClient.Scope? = null,
    ): VideoDraftCloudSync.RestoreDraftResult = VideoDraftCloudSync.downloadAndRestoreDraft(
        context = appContext,
        bridgeClient = bridgeClient,
        remoteItem = remoteItem,
        passphrase = passphrase,
        scope = scope,
    )

    suspend fun deleteRemoteDraft(remoteItem: VideoDraftCloudSync.RemoteDraftItem) =
        VideoDraftCloudSync.deleteRemoteDraft(appContext, remoteItem)

    suspend fun renameSession(
        planId: String,
        title: String?,
        scope: VideoBridgeClient.Scope? = null,
    ): VideoBridgeClient.SessionSummary = bridgeClient.renameSession(planId, title, scope)

    suspend fun deleteSession(
        planId: String,
        scope: VideoBridgeClient.Scope? = null,
    ): Boolean = bridgeClient.deleteSession(planId, scope)

    suspend fun renameAsset(
        planId: String,
        assetId: String,
        label: String?,
        scope: VideoBridgeClient.Scope? = null,
    ): VideoBridgeClient.AddedAssetResult = bridgeClient.renameAsset(planId, assetId, label, scope)

    suspend fun removeAsset(
        planId: String,
        assetId: String,
        force: Boolean = false,
        scope: VideoBridgeClient.Scope? = null,
    ): VideoBridgeClient.SessionSnapshot = bridgeClient.removeAsset(planId, assetId, force, scope)

    suspend fun listAssetMemory(
        scope: VideoBridgeClient.Scope? = null,
    ): List<VideoBridgeClient.AssetMemoryEntry> = bridgeClient.listAssetMemory(scope)

    suspend fun deleteAssetMemoryEntry(
        fingerprint: String,
        scope: VideoBridgeClient.Scope? = null,
    ): Boolean = bridgeClient.deleteAssetMemoryEntry(fingerprint, scope)

    suspend fun clearAssetMemory(
        scope: VideoBridgeClient.Scope? = null,
    ): Int = bridgeClient.clearAssetMemory(scope)

    suspend fun addAssetFromUri(
        planId: String,
        uri: Uri,
        kind: AssetKind = AssetKind.VIDEO,
        label: String? = null,
        transcribeAudio: Boolean = false,
        useAsVoiceover: Boolean = false,
        asrTranscriber: AsrTranscriber? = null,
        fallbackAsrTranscriber: AsrTranscriber? = null,
        language: String = "zh",
        scope: VideoBridgeClient.Scope? = null,
    ): VideoBridgeClient.AddedAssetResult {
        val captured = scope ?: bridgeClient.captureScope()
        val durable = VideoSourceAccess.ensureDurableSourceUri(appContext, uri)
        val effectiveUri = durable.uri
        val probe = if (kind == AssetKind.IMAGE) {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            appContext.contentResolver.openInputStream(effectiveUri)?.use {
                android.graphics.BitmapFactory.decodeStream(it, null, bounds)
            }
            require(bounds.outWidth > 0 && bounds.outHeight > 0) { "图片无法解码" }
            MediaProbe(0, bounds.outWidth, bounds.outHeight, hasAudio = false, contentUri = effectiveUri.toString())
        } else SafMediaProber.probe(appContext, effectiveUri)
        val shouldAnalyzeAudio = (transcribeAudio || useAsVoiceover || kind == AssetKind.AUDIO) && probe.hasAudio
        val (transcript, audioProfile) = if (shouldAnalyzeAudio) {
            analyzeAndTranscribeAudio(
                uri = effectiveUri,
                durationMs = probe.durationMs,
                runAsr = transcribeAudio || useAsVoiceover,
                preferredTranscriber = asrTranscriber,
                fallbackTranscriber = fallbackAsrTranscriber,
                language = language,
            )
        } else {
            null to null
        }
        return bridgeClient.addAsset(
            planId = planId,
            probe = probe,
            kind = kind,
            label = label ?: probe.fileName.takeIf { it.isNotBlank() },
            transcript = transcript,
            useAsVoiceover = useAsVoiceover,
            audioProfile = audioProfile,
            scope = captured,
        )
    }

    data class FootageIndexSummary(
        val shotCount: Int,
        val contactSheetCount: Int,
        val storyboard: VideoBridgeClient.StoryboardSnapshot,
    )

    private suspend fun transcribeWithFallback(
        wavFile: File,
        sampleRate: Int,
        preferredTranscriber: AsrTranscriber?,
        fallbackTranscriber: AsrTranscriber?,
        language: String,
    ): Pair<Transcript, String?> {
        if (preferredTranscriber != null) {
            try {
                return preferredTranscriber.transcribe(wavFile, language = language) to null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (primaryErr: Exception) {
                val sameLocal = (preferredTranscriber as? LocalSenseVoiceAsrTranscriber)?.usesDefaultCacheContract == true &&
                    (fallbackTranscriber as? LocalSenseVoiceAsrTranscriber)?.usesDefaultCacheContract == true
                if (fallbackTranscriber != null && fallbackTranscriber !== preferredTranscriber && !sameLocal) {
                    try {
                        val recovered = fallbackTranscriber.transcribe(wavFile, language = language)
                        return recovered to "首选语音转写暂不可用，已自动切换备用转写。"
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Fall through to local energy VAD so video import still succeeds.
                    }
                }
                val vadTranscript = LocalSilenceVadFallback.detectSpeechAndSilence(
                    wavFile = wavFile,
                    sampleRate = sampleRate,
                    language = language,
                )
                val reason = primaryErr.message?.take(60)?.takeIf { it.isNotBlank() }?.let { "（$it）" }.orEmpty()
                return vadTranscript to "语音转写暂不可用$reason，已降级为本地静音检测，不影响继续剪辑。"
            }
        }
        val vadTranscript = LocalSilenceVadFallback.detectSpeechAndSilence(
            wavFile = wavFile,
            sampleRate = sampleRate,
            language = language,
        )
        val pauseCount = vadTranscript.tokens.count { it.kind == TokenKind.SILENCE }
        val note = if (pauseCount > 0) {
            "未安装离线语音模型，已用本地音频能量 VAD 自动识别 $pauseCount 处静音停顿；安装离线模型或配置云端转写可解锁逐词文稿与字幕。"
        } else {
            "未安装离线语音模型且未配置云端转写，已创建无字幕基础工程。"
        }
        return vadTranscript to note
    }

    private suspend fun analyzeAndTranscribeAudio(
        uri: Uri,
        durationMs: Long,
        runAsr: Boolean,
        preferredTranscriber: AsrTranscriber?,
        fallbackTranscriber: AsrTranscriber?,
        language: String,
    ): Pair<Transcript?, AudioProfile?> = withContext(Dispatchers.IO) {
        val cacheDir = VideoTranscriptCache.cacheDir(appContext)
        val localFallback = LocalSenseVoiceAsrTranscriber(appContext).takeIf { it.isAvailable() }
        val primary = preferredTranscriber ?: localFallback
        val backup = fallbackTranscriber ?: localFallback.takeIf { it !== primary }
        val localPrimary = (primary as? LocalSenseVoiceAsrTranscriber)?.takeIf { it.usesDefaultCacheContract }
        val fingerprint = if (!runAsr || localPrimary != null)
            VideoTranscriptCache.resolveFingerprint(appContext, uri, durationMs, language) else null
        val cached = fingerprint?.let { VideoTranscriptCache.read(cacheDir, it) }
        if (!runAsr && cached?.audioProfile != null &&
            VideoTranscriptCache.resolveFingerprint(appContext, uri, durationMs, language) == fingerprint)
            return@withContext null to cached.audioProfile

        // Music/beat-only jobs must not await a running speech recognition job.
        VideoTranscriptCache.shareLocalResult<Pair<Transcript?, AudioProfile?>>(
            dir = cacheDir,
            fingerprint = fingerprint.takeIf { runAsr },
            accept = { it.engine == "local_sensevoice" && it.audioProfile != null },
            fromCache = { it.transcript to it.audioProfile },
            stillCurrent = { VideoTranscriptCache.resolveFingerprint(appContext, uri, durationMs, language) == fingerprint },
        ) { partial ->
            if (runAsr && partial == null && localPrimary != null) {
                AndroidVoiceInference.prewarmBatchStt(appContext, language)
            }
            val tempWav = File.createTempFile("agclio_audio_analyze_", ".wav", appContext.cacheDir)
            try {
                when (val extracted = AudioTrackExtractor.extractTo16kMonoWav(appContext, uri, tempWav, sourceDurationMs = durationMs)) {
                    is AudioTrackExtractor.Result.Extracted -> coroutineScope {
                        // A cached transcript may lack beat analysis; enrich it without decoding
                        // the speech model again. Existing beat profile is also reused.
                        val profileJob = if (partial?.audioProfile == null) async {
                            AudioBeatAnalyzer.analyzeWav(extracted.wavFile)
                        } else null
                        val transcriptJob = if (runAsr && partial == null) async {
                            transcribeWithFallback(
                                wavFile = extracted.wavFile,
                                sampleRate = extracted.sampleRate,
                                preferredTranscriber = primary,
                                fallbackTranscriber = backup,
                                language = language,
                            )
                        } else null
                        val profile = partial?.audioProfile ?: profileJob?.await()
                        val transcriptResult = transcriptJob?.await()
                        val transcript = partial?.transcript ?: transcriptResult?.first
                        val entry = if (fingerprint != null && localPrimary != null && transcript != null &&
                            transcriptResult?.second == null &&
                            VideoTranscriptCache.resolveFingerprint(appContext, uri, durationMs, language) == fingerprint) {
                            CachedMediaTranscript(
                                fingerprint = fingerprint,
                                language = language,
                                durationMs = extracted.durationMs,
                                peakDbfs = extracted.peakDbfs,
                                engine = "local_sensevoice",
                                transcript = transcript,
                                audioProfile = profile,
                                savedAudioPath = partial?.savedAudioPath,
                            )
                        } else null
                        (transcript to profile) to entry
                    }
                    else -> (null to null) to null
                }
            } finally {
                tempWav.delete()
            }
        }
    }

        suspend fun synthesizeAndAttachVoiceover(
        planId: String,
        script: String,
        voice: String? = null,
        speed: Float = 1.05f,
        provider: VoiceoverProvider? = null,
        pitchSemitones: Float? = null,
        style: String? = null,
        instructions: String? = null,
        customConfig: OpenAiCompatibleTtsConfig? = null,
        azureConfig: AzureSpeechTtsConfig? = null,
        alignPlan: EditPlan? = null,
        scope: VideoBridgeClient.Scope? = null,
    ): VideoBridgeClient.AddedAssetResult {
        val captured = scope ?: bridgeClient.captureScope()
        val dir = VideoMediaFolder.VOICEOVER.directory(appContext).apply { mkdirs() }
        val wavFile = File(dir, "vo_${planId}_${System.currentTimeMillis()}.wav")
        val synthesized = try {
            VideoVoiceoverSynthesizer.synthesizeScriptAuto(
                context = appContext,
                script = script,
                alignPlan = alignPlan,
                outputFile = wavFile,
                voice = voice,
                speed = speed,
                provider = provider,
                pitchSemitones = pitchSemitones,
                style = style,
                instructions = instructions,
                customConfig = customConfig,
                azureConfig = azureConfig,
            )
        } catch (err: Exception) {
            runCatching { wavFile.delete() }
            throw err
        }
        val audioProfile = runCatching { AudioBeatAnalyzer.analyzeWav(synthesized.wavFile) }.getOrNull()
        val voiceLabel = synthesized.providerLabel
        return try {
            bridgeClient.addAsset(
                planId = planId,
                probe = synthesized.probe,
                dubVersion = alignPlan?.version,
                kind = AssetKind.AUDIO,
                label = voiceLabel,
                transcript = synthesized.transcript,
                useAsVoiceover = true,
                audioProfile = audioProfile,
                scope = captured,
            )
        } catch (err: Exception) {
            runCatching { wavFile.delete() }
            throw err
        }
    }

    data class SeparatedStemAssets(
        val vocalsAssetId: String,
        val accompanimentAssetId: String,
        val activeVersion: Int,
        val durationMs: Long,
    )

    suspend fun separateStems(
        planId: String,
        sourceUri: Uri,
        scope: VideoBridgeClient.Scope? = null,
        onProgress: (Float) -> Unit = {},
    ): SeparatedStemAssets {
        val captured = scope ?: bridgeClient.captureScope()
        val result = StemSeparatorEngine.separate(
            context = appContext,
            sourceUri = sourceUri,
            onProgress = onProgress,
        )
        val vocalsAdded = bridgeClient.addAsset(
            planId = planId,
            probe = result.vocalsProbe,
            kind = AssetKind.AUDIO,
            label = "纯人声（Spleeter）",
            scope = captured,
        )
        val accAdded = bridgeClient.addAsset(
            planId = planId,
            probe = result.accompanimentProbe,
            kind = AssetKind.AUDIO,
            label = "纯伴奏（Spleeter）",
            scope = captured,
        )
        return SeparatedStemAssets(
            vocalsAssetId = vocalsAdded.asset.assetId,
            accompanimentAssetId = accAdded.asset.assetId,
            activeVersion = accAdded.snapshot.activeVersion,
            durationMs = result.durationMs,
        )
    }

    fun hasIntroCoverSegment(plan: EditPlan): Boolean {
        val first = plan.keptSegments.firstOrNull() ?: return false
        val asset = plan.assets.firstOrNull { it.assetId == first.assetId } ?: return false
        return asset.kind == AssetKind.IMAGE &&
            asset.label == VideoCoverRenderer.INTRO_COVER_ASSET_LABEL
    }

    suspend fun applyCoverIntroFrame(
        planId: String,
        plan: EditPlan,
        coverFile: File,
        coverWidth: Int,
        coverHeight: Int,
        durationMs: Long,
        scope: VideoBridgeClient.Scope? = null,
    ): VideoBridgeClient.SessionSnapshot {
        val captured = scope ?: bridgeClient.captureScope()
        val safeDurationMs = durationMs.coerceIn(100L, 3000L)
        val probe = MediaProbe(
            durationMs = safeDurationMs,
            width = coverWidth,
            height = coverHeight,
            fps = 30f,
            hasAudio = false,
            isHdr = false,
            rotationDegrees = 0,
            fileName = coverFile.name,
            contentUri = Uri.fromFile(coverFile).toString(),
        )
        val added = bridgeClient.addAsset(
            planId = planId,
            probe = probe,
            kind = AssetKind.IMAGE,
            label = VideoCoverRenderer.INTRO_COVER_ASSET_LABEL,
            scope = captured,
        )
        val replaceExisting = hasIntroCoverSegment(added.snapshot.plan)
        val baseCount = added.snapshot.plan.keptSegments.size
        val ops = buildList<ClipEditOp> {
            if (replaceExisting && baseCount > 0) {
                add(ClipEditOp.DeleteSegment(segmentIndex = 0))
            }
            add(
                ClipEditOp.AppendClip(
                    assetId = added.asset.assetId,
                    srcStartMs = 0L,
                    srcEndMs = safeDurationMs,
                    speed = 1f,
                    volume = 0f,
                    muted = true,
                ),
            )
            val afterDeleteCount = if (replaceExisting && baseCount > 0) baseCount - 1 else baseCount
            val appendedIndex = afterDeleteCount
            if (appendedIndex > 0) {
                add(ClipEditOp.ReorderSegments(order = listOf(appendedIndex) + (0 until appendedIndex)))
            }
        }
        return bridgeClient.applyPatchSnapshot(
            planId = planId,
            patch = EditPatch(expectedVersion = added.snapshot.activeVersion, addClipOps = ops),
            scope = captured,
        )
    }

    suspend fun attachRecordedVoiceover(
        planId: String,
        wavFile: File,
        durationMs: Long,
        sampleRate: Int,
        outStartMs: Long,
        label: String = "现场录音配音",
        scope: VideoBridgeClient.Scope? = null,
    ): VideoBridgeClient.SessionSnapshot {
        val captured = scope ?: bridgeClient.captureScope()
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val bytes = wavFile.length() - 44L
            require(sampleRate > 0 && validateVoiceoverWav(wavFile, sampleRate, bytes) &&
                durationMs == bytes * 1000L / (sampleRate * 2L)) { "录音文件不完整，请重新录制" }
        }
        val probe = MediaProbe(
            durationMs = durationMs,
            width = 0,
            height = 0,
            fps = 0f,
            hasAudio = true,
            isHdr = false,
            rotationDegrees = 0,
            fileName = wavFile.name,
            contentUri = Uri.fromFile(wavFile).toString(),
        )
        val stableId = "mic_${java.util.UUID.nameUUIDFromBytes(wavFile.canonicalPath.toByteArray(Charsets.UTF_8))}"
        return mountRecordedVoiceover(
            planId = planId,
            assetId = stableId,
            probe = probe,
            outStartMs = outStartMs,
            read = { bridgeClient.getSession(planId, captured) },
            plan = { it.plan },
            register = {
                bridgeClient.addAsset(planId, probe, AssetKind.AUDIO, assetId = stableId,
                    label = label, useAsVoiceover = false, scope = captured).snapshot
            },
            patch = { version, clip ->
                bridgeClient.applyPatchSnapshot(planId,
                    EditPatch(expectedVersion = version, addAudioTracks = listOf(clip)), captured)
            },
        )
    }

    suspend fun removeCoverIntroFrame(
        planId: String,
        plan: EditPlan,
        scope: VideoBridgeClient.Scope? = null,
    ): VideoBridgeClient.SessionSnapshot? {
        if (!hasIntroCoverSegment(plan)) return null
        val captured = scope ?: bridgeClient.captureScope()
        return bridgeClient.applyPatchSnapshot(
            planId = planId,
            patch = EditPatch(expectedVersion = plan.version, addClipOps = listOf(ClipEditOp.DeleteSegment(segmentIndex = 0))),
            scope = captured,
        )
    }

    suspend fun getStoryboard(
        planId: String,
        scope: VideoBridgeClient.Scope? = null,
    ): VideoBridgeClient.StoryboardSnapshot = bridgeClient.getStoryboard(planId, scope)

    /**
     * Scans all video assets (primary + auxiliary video clips) in [plan] on-device using
     * [mode], uploads physical [ShotCard]s + 3x3 numbered [ContactSheetArtifact]s to Rust
     * `local-bridge`, and returns the updated [VideoBridgeClient.StoryboardSnapshot].
     */
    suspend fun indexAssetShots(
        plan: EditPlan,
        mode: ShotSamplingMode = ShotSamplingMode.AUTO,
        onlyAssetId: String? = null,
        scope: VideoBridgeClient.Scope? = null,
        onProgress: (current: Int, total: Int, assetLabel: String) -> Unit = { _, _, _ -> },
    ): FootageIndexSummary {
        val captured = scope ?: bridgeClient.captureScope()
        val targets = buildList {
            if (onlyAssetId == null || onlyAssetId == PRIMARY_ASSET_ID) {
                add(Triple(PRIMARY_ASSET_ID, plan.probe, plan.probe.fileName.ifBlank { "主视频" }))
            }
            for (asset in plan.assets) {
                if (asset.kind != AssetKind.VIDEO) continue
                if (onlyAssetId != null && asset.assetId != onlyAssetId) continue
                if (asset.assetId != PRIMARY_ASSET_ID) {
                    val label = asset.label?.takeIf { it.isNotBlank() }
                        ?: asset.probe.fileName.ifBlank { asset.assetId }
                    add(Triple(asset.assetId, asset.probe, label))
                }
            }
        }
        val allShots = mutableListOf<ShotCard>()
        val allSheets = mutableListOf<ContactSheetArtifact>()
        var nextLabel = 1
        targets.forEachIndexed { idx, (assetId, probe, label) ->
            currentCoroutineContext().ensureActive()
            onProgress(idx + 1, targets.size, label)
            val res = VideoShotIndexer.indexAsset(
                context = appContext,
                assetId = assetId,
                probe = probe,
                mode = mode,
                labelStartIndex = nextLabel,
            )
            allShots.addAll(res.shots)
            allSheets.addAll(res.contactSheets)
            nextLabel = res.nextLabelIndex
        }
        val replaceAll = onlyAssetId == null
        val shotCount = if (allShots.isNotEmpty() || replaceAll) {
            bridgeClient.upsertShots(plan.planId, allShots, replaceAll = replaceAll, scope = captured)
        } else {
            0
        }
        val sheetCount = if (allSheets.isNotEmpty() || replaceAll) {
            bridgeClient.saveContactSheets(plan.planId, allSheets, replaceAll = replaceAll, scope = captured)
        } else {
            0
        }
        val refreshed = bridgeClient.getStoryboard(plan.planId, scope = captured)
        return FootageIndexSummary(
            shotCount = shotCount,
            contactSheetCount = sheetCount,
            storyboard = refreshed,
        )
    }

    suspend fun exportLosslessSlices(
        plan: EditPlan,
        shotCards: List<ShotCard>,
    ): LosslessClipSlicer.BatchSliceResult =
        LosslessClipSlicer.exportSlicesToGallery(appContext, plan, shotCards)

    suspend fun setShotSheet(
        planId: String,
        sheet: ShotSheet,
        scope: VideoBridgeClient.Scope? = null,
    ): ShotSheet = bridgeClient.setShotSheet(planId, sheet, scope)

    suspend fun compileShotSheetSnapshot(
        planId: String,
        scope: VideoBridgeClient.Scope? = null,
    ): VideoBridgeClient.SessionSnapshot = bridgeClient.compileShotSheetSnapshot(planId, scope)

    suspend fun analyzeAutoReframe(
        sourceUri: Uri,
        plan: EditPlan,
        targetAspect: AspectRatio = AspectRatio.PORTRAIT_9X16,
    ): ReframeResult {
        val primarySegs = plan.keptSegments.filter { it.isPrimaryAsset }
        val startMs = primarySegs.minOfOrNull { it.srcStartMs } ?: 0L
        val endMs = primarySegs.maxOfOrNull { it.srcEndMs } ?: plan.probe.durationMs.coerceAtLeast(1L)
        return VideoAutoReframer.analyzeClip(
            context = appContext,
            sourceUri = sourceUri,
            srcWidth = plan.probe.width,
            srcHeight = plan.probe.height,
            startMs = startMs,
            endMs = endMs,
            targetAspect = targetAspect,
        )
    }

    suspend fun export(
        sourceUri: Uri,
        plan: EditPlan,
        outputFile: File,
        resolution: Media3VideoEngine.ExportResolution = Media3VideoEngine.ExportResolution.P1080,
        includeSrt: Boolean = true,
        scope: VideoBridgeClient.Scope? = null,
        aiInterpolation: Boolean = false,
    ): Flow<Media3VideoEngine.ExportState> {
        val captured = scope ?: bridgeClient.captureScope()
        check(bridgeClient.isCurrentScope(captured)) { "视频工程所属连接已变更" }
        check(plan.probe.contentUri == sourceUri.toString()) { "源视频与剪辑方案不一致" }
        val srt = if (includeSrt && plan.captionPreset != CaptionPreset.OFF) {
            bridgeClient.getSrt(plan.planId, plan.version, captured)
        } else {
            null
        }
        val resolved = VideoPlanSources.resolve(appContext, plan, sourceUri)
        return Media3VideoEngine.exportPlan(
            context = appContext,
            sourceUri = sourceUri,
            plan = plan,
            outputFile = outputFile,
            resolution = resolution,
            srtContent = srt,
            assetUris = resolved,
            aiInterpolation = aiInterpolation,
        )
    }
}
