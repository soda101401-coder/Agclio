package com.agclio.ui.video

import com.agclio.core.resources.R
import android.content.Intent
import android.net.Uri
import com.agclio.core.video.AssetKind
import com.agclio.core.video.AudioTrackRole
import com.agclio.core.video.BrollCatalogItem
import com.agclio.core.video.ClipEditOp
import com.agclio.core.video.EditPatch
import com.agclio.core.video.LocalSenseVoiceAsrTranscriber
import com.agclio.core.video.OverlayEntranceAnim
import com.agclio.core.video.OverlayItem
import com.agclio.core.video.OverlayKind
import com.agclio.core.video.OverlayPosition
import com.agclio.core.video.PipTrackItem
import com.agclio.core.video.StickerCatalogEntry
import com.agclio.core.video.VideoBrollLibrary
import com.agclio.core.video.VideoStickerLibrary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun VideoStudioController.addAuxiliaryAsset(uri: Uri, kind: AssetKind, useAsVoiceover: Boolean = false) {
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
                val visualPool = plan.referenceAudio ||
                    asrSettings.request.scriptSource in setOf("user_text", "visual", "voiceover") ||
                    plan.audioTracks.any { it.role == AudioTrackRole.VOICEOVER && it.volume > 0.01f }
                val localReady = if (kind == AssetKind.VIDEO && !visualPool) {
                    LocalSenseVoiceAsrTranscriber(appContext).takeIf { it.isAvailable() }
                } else null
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
            check(pipeline.isCurrentScope(owner) && added.snapshot.plan.planId == plan.planId) { str(R.string.video_err_project_switched_refresh) }
            val label = added.asset.label ?: added.asset.assetId
            val notice = when {
                useAsVoiceover -> str(R.string.video_asset_imported_voiceover_fmt, label)
                kind == AssetKind.AUDIO -> str(R.string.video_asset_imported_audio_fmt, label)
                else -> str(R.string.video_asset_added_to_pool_fmt, label)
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
                    errorMessage = failure.message ?: str(R.string.video_asset_add_failed),
                )
            }
        }
    }
}

internal fun VideoStudioController.saveBrollConfig(pexelsKey: String, pixabayKey: String) {
    val saved = VideoBrollLibrary.saveConfig(appContext, pexelsKey, pixabayKey)
    state = state.copy(
        brollConfig = saved,
        syncBannerMessage = if (saved.hasLiveProvider) {
            str(R.string.video_asset_broll_key_saved)
        } else {
            str(R.string.video_asset_broll_key_cleared)
        },
    )
}

internal fun VideoStudioController.insertStockBroll(item: BrollCatalogItem, asPip: Boolean) {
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
                ?: error(str(R.string.video_asset_broll_download_failed_fmt, item.title))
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
                pipeline.applyPatchSnapshot(plan.planId, patch.copy(expectedVersion = added.snapshot.activeVersion), scope = owner)
            }
            if (!operations.isCurrent(revision)) return@launch
            check(pipeline.isCurrentScope(owner) && snapshot.plan.planId == plan.planId) {
                str(R.string.video_err_project_switched_refresh)
            }
            state = state.copy(isInsertingBroll = false, activeSheet = VideoStudioSheet.NONE)
            publish(
                snapshot = snapshot,
                owner = owner,
                uri = uri,
                replaceSource = false,
                syncNotice = if (asPip) {
                    str(R.string.video_asset_broll_pip_added_fmt, item.title)
                } else {
                    str(R.string.video_asset_broll_cutaway_added_fmt, item.title)
                },
            )
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            if (operations.isCurrent(revision)) {
                state = state.copy(
                    isInsertingBroll = false,
                    errorMessage = e.message ?: str(R.string.video_asset_broll_insert_failed),
                )
            }
        }
    }
}

internal fun VideoStudioController.addCatalogSticker(entry: StickerCatalogEntry) {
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
                ?: error(str(R.string.video_asset_sticker_download_failed_fmt, entry.title))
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
                patch = EditPatch(expectedVersion = plan.version, addOverlays = listOf(overlay)),
                scope = owner,
            )
            if (!operations.isCurrent(revision)) return@launch
            check(pipeline.isCurrentScope(owner) && snapshot.plan.planId == plan.planId) {
                str(R.string.video_err_project_switched_refresh)
            }
            publish(
                snapshot = snapshot,
                owner = owner,
                uri = uri,
                replaceSource = false,
                syncNotice = str(R.string.video_asset_sticker_added_fmt, entry.title, snapshot.activeVersion),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (operations.isCurrent(revision)) {
                state = state.copy(
                    isApplyingPatch = false,
                    errorMessage = failure.message ?: str(R.string.video_asset_sticker_add_failed),
                )
            }
        }
    }
}


internal fun VideoStudioController.renameAuxiliaryAsset(assetId: String, newLabel: String?) {
    val plan = state.plan ?: return
    val primaryUri = state.sourceUri ?: return
    val previous = sessionScope ?: return
    if (state.isAddingAsset) return
    val revision = beginOperation()
    state = state.copy(isAddingAsset = true, errorMessage = null)
    activeJob = scope.launch {
        try {
            val owner = selectedScope(previous)
            if (!operations.isCurrent(revision)) return@launch
            val renamed = withContext(Dispatchers.IO) {
                pipeline.renameAsset(plan.planId, assetId, newLabel, scope = owner)
            }
            if (!operations.isCurrent(revision)) return@launch
            val display = renamed.asset.label?.takeIf { it.isNotBlank() } ?: renamed.asset.probe.fileName.ifBlank { assetId }
            publish(
                snapshot = renamed.snapshot,
                owner = owner,
                uri = primaryUri,
                replaceSource = false,
                syncNotice = str(R.string.video_assets_renamed_fmt, display),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (operations.isCurrent(revision)) {
                state = state.copy(
                    isAddingAsset = false,
                    errorMessage = failure.message ?: str(R.string.video_assets_rename_failed),
                )
            }
        }
    }
}

internal fun VideoStudioController.removeAuxiliaryAsset(assetId: String, force: Boolean) {
    val plan = state.plan ?: return
    val primaryUri = state.sourceUri ?: return
    val previous = sessionScope ?: return
    if (state.isAddingAsset) return
    val display = plan.assets.firstOrNull { it.assetId == assetId }?.let {
        it.label?.takeIf { l -> l.isNotBlank() } ?: it.probe.fileName.ifBlank { it.assetId }
    } ?: assetId
    val revision = beginOperation()
    state = state.copy(isAddingAsset = true, errorMessage = null)
    activeJob = scope.launch {
        try {
            val owner = selectedScope(previous)
            if (!operations.isCurrent(revision)) return@launch
            val snap = withContext(Dispatchers.IO) {
                pipeline.removeAsset(plan.planId, assetId, force = force, scope = owner)
            }
            if (!operations.isCurrent(revision)) return@launch
            publish(
                snapshot = snap,
                owner = owner,
                uri = primaryUri,
                replaceSource = false,
                syncNotice = str(R.string.video_assets_removed_fmt, display),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (operations.isCurrent(revision)) {
                state = state.copy(
                    isAddingAsset = false,
                    errorMessage = failure.message ?: str(R.string.video_assets_remove_failed),
                )
            }
        }
    }
}

internal fun VideoStudioController.refreshAssetMemory() {
    if (state.isLoadingAssetMemory) return
    state = state.copy(isLoadingAssetMemory = true)
    scope.launch {
        try {
            val entries = withContext(Dispatchers.IO) {
                pipeline.listAssetMemory()
            }
            state = state.copy(assetMemoryEntries = entries, isLoadingAssetMemory = false)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            state = state.copy(isLoadingAssetMemory = false)
        }
    }
}

internal fun VideoStudioController.deleteAssetMemoryEntry(fingerprint: String) {
    scope.launch {
        try {
            withContext(Dispatchers.IO) {
                pipeline.deleteAssetMemoryEntry(fingerprint)
            }
            state = state.copy(
                assetMemoryEntries = state.assetMemoryEntries.filterNot { it.fingerprint == fingerprint },
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            state = state.copy(errorMessage = failure.message)
        }
    }
}

internal fun VideoStudioController.clearAssetMemory() {
    scope.launch {
        try {
            val cleared = withContext(Dispatchers.IO) {
                pipeline.clearAssetMemory()
            }
            state = state.copy(
                assetMemoryEntries = emptyList(),
                syncBannerMessage = str(R.string.video_asset_memory_cleared_fmt, cleared),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            state = state.copy(errorMessage = failure.message)
        }
    }
}
