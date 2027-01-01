package com.agclio.ui.video

import com.agclio.core.resources.R
import com.agclio.core.video.ShotCard
import com.agclio.core.video.ShotEntryStatus
import com.agclio.core.video.ShotSamplingMode
import com.agclio.core.video.ShotSheet
import com.agclio.core.video.VideoBridgeClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal fun VideoStudioController.setShotSamplingMode(mode: ShotSamplingMode) {
    state = state.copy(shotSamplingMode = mode)
}

internal fun VideoStudioController.cancelIndexAssetPool() {
    pendingIndexAssetIds.clear()
    indexJob?.cancel()
    indexJob = null
    if (state.isIndexingShots || state.indexProgressLabel != null) {
        state = state.copy(isIndexingShots = false, indexProgressLabel = null)
    }
}

internal fun VideoStudioController.indexAssetPool(onlyAssetId: String? = null) {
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
        indexProgressLabel = str(R.string.video_shots_scan_preparing),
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
                                indexProgressLabel = str(R.string.video_shots_scan_progress_fmt, current, total, assetLabel),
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
                    syncBannerMessage = str(R.string.video_shots_scan_done_fmt, summary.shotCount, summary.contactSheetCount),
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
                    errorMessage = failure.message ?: str(R.string.video_shots_scan_failed),
                )
                val nextQueued = pendingIndexAssetIds.removeFirstOrNull()
                if (nextQueued != null) {
                    indexAssetPool(onlyAssetId = nextQueued)
                }
            }
        }
    }
}

internal fun VideoStudioController.batchExportLosslessSlices() {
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
                val destHint = if (res.savedToGallery) str(R.string.video_shots_slice_dest_gallery) else str(R.string.video_shots_slice_dest_cache)
                val msg = if (res.exportedCount > 0) {
                    str(R.string.video_shots_slice_done_fmt, res.exportedCount, destHint)
                } else {
                    str(R.string.video_shots_slice_empty)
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
                    errorMessage = failure.message ?: str(R.string.video_shots_slice_failed),
                )
            }
        }
    }
}

internal fun VideoStudioController.openShotPickerForEntry(entryId: String) {
    state = state.copy(
        replacingEntryId = entryId,
        activeSheet = VideoStudioSheet.SHOT_PICKER,
    )
}

internal fun VideoStudioController.updateShotEntryStatus(entryId: String, status: ShotEntryStatus) {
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

internal fun VideoStudioController.replaceShotEntryWithCard(entryId: String, card: ShotCard) {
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

private fun VideoStudioController.saveShotSheetInternal(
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
                    errorMessage = failure.message ?: str(R.string.video_shots_update_sheet_failed),
                )
            }
        }
    }
}

internal fun VideoStudioController.compileShotSheet() {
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
            check(pipeline.isCurrentScope(owner) && snapshot.plan.planId == plan.planId) { str(R.string.video_err_project_switched_refresh) }
            publish(
                snapshot = snapshot,
                owner = owner,
                uri = uri,
                replaceSource = false,
                syncNotice = str(R.string.video_shots_compiled_fmt, snapshot.activeVersion),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (operations.isCurrent(revision)) {
                state = state.copy(
                    isApplyingPatch = false,
                    errorMessage = failure.message ?: str(R.string.video_shots_compile_failed),
                )
            }
        }
    }
}
