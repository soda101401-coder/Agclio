package com.agclio.ui.video

import android.net.Uri
import com.agclio.core.video.AudioTrackClip
import com.agclio.core.video.AzureSpeechTtsClient
import com.agclio.core.video.ClipEditOp
import com.agclio.core.video.EditPatch
import com.agclio.core.video.OpenAiCompatibleTtsClient
import com.agclio.core.video.StemApplyMode
import com.agclio.core.video.VideoVoiceoverSynthesizer
import com.agclio.core.video.VoiceoverProvider
import com.agclio.data.local.AppVoiceModels
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun VideoStudioController.downloadSpleeterModel(useMirror: Boolean = false) {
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

internal fun VideoStudioController.removeSpleeterModel() {
    if (state.isDownloadingSpleeter || state.isSeparatingStems) return
    scope.launch {
        AppVoiceModels.removeSpleeterModel(appContext)
        state = state.copy(
            isSpleeterInstalled = false,
            stemSeparationStatus = "已清理分离模型（释放约 38 MB）",
        )
    }
}

internal fun VideoStudioController.separatePrimaryStems(mode: StemApplyMode) {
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
                    expectedVersion = separated.activeVersion,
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

internal fun VideoStudioController.saveCustomTtsConfig(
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

internal fun VideoStudioController.saveAzureTtsConfig(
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

internal fun VideoStudioController.synthesizeVoiceover(req: VoiceoverSubmitRequest) {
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
                alignPlan = plan.takeIf { state.voiceoverDraftScript.trim() == cleanScript },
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

internal fun VideoStudioController.clearOverlays() {
    applyPatch(EditPatch(clearOverlays = true))
}

internal fun VideoStudioController.clearPipTracks() {
    applyPatch(EditPatch(clearPipTracks = true))
}

internal fun VideoStudioController.clearAudioTracks() {
    applyPatch(EditPatch(clearAudioTracks = true))
}

internal fun VideoStudioController.addBuiltinSfx(sfx: com.agclio.core.video.BuiltinSfx) {
    val plan = state.plan ?: return
    val outStartMs = VideoStudioUiLogic.mapSourceToOutputMs(plan, state.currentSourceMs)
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
    state = state.copy(activeSheet = VideoStudioSheet.NONE)
}

internal fun VideoStudioController.refreshPersonalBgms(syncToBridge: Boolean = false) {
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

internal fun VideoStudioController.importPersonalBgm(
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

internal fun VideoStudioController.mountPersonalBgm(entry: com.agclio.core.video.PersonalBgmEntry, startFromPeak: Boolean = false) {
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
    state = state.copy(activeSheet = VideoStudioSheet.NONE)
}

internal fun VideoStudioController.deletePersonalBgm(assetId: String) {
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

internal fun VideoStudioController.attachRecordedVoiceover(
    key: VideoStudioController.VoiceoverDraftKey,
    clip: com.agclio.core.video.VideoVoiceoverRecorder.RecordedClip,
) {
    if (voiceoverDraftKey() != key || recordedVoiceoverDraft(key) != clip) return
    val plan = state.plan ?: return
    val uri = state.sourceUri ?: return
    val previous = sessionScope ?: return
    if (state.isSynthesizingVoiceover || state.isApplyingPatch) return
    val revision = beginOperation()
    recordedVoiceoverMountRevision = revision
    state = state.copy(isSynthesizingVoiceover = true, isApplyingPatch = true, errorMessage = null)
    activeJob = scope.launch {
        try {
            val owner = selectedScope(previous)
            if (!operations.isCurrent(revision)) return@launch
            val outStart = VideoStudioUiLogic.mapSourceToOutputMs(plan, state.currentSourceMs).coerceAtLeast(0L)
            val snapshot = pipeline.attachRecordedVoiceover(
                planId = plan.planId,
                wavFile = clip.file,
                durationMs = clip.durationMs,
                sampleRate = clip.sampleRate,
                outStartMs = outStart,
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
                syncNotice = "已挂载现场录音配音 · v${snapshot.activeVersion}",
            )
            if (recordedVoiceoverDraft(key) == clip) saveRecordedVoiceoverDraft(key, null)
            state = state.copy(activeSheet = VideoStudioSheet.NONE)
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
        } finally {
            if (recordedVoiceoverMountRevision == revision) {
                recordedVoiceoverMountRevision = null
                if (operations.isCurrent(revision)) {
                    state = state.copy(isSynthesizingVoiceover = false, isApplyingPatch = false)
                }
            }
        }
    }
}
