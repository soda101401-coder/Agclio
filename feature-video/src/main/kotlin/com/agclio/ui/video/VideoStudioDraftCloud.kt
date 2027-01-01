package com.agclio.ui.video

import com.agclio.core.resources.R
import android.net.Uri
import com.agclio.core.video.VideoDraftCloudSync
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal fun VideoStudioController.refreshRemoteDrafts() {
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
                cloudSyncStatus = if (items.isEmpty()) str(R.string.video_cloud_no_drafts) else null,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            state = state.copy(
                isCloudSyncing = false,
                cloudSyncStatus = failure.message ?: str(R.string.video_cloud_load_failed),
            )
        }
    }
}

internal fun VideoStudioController.uploadDraftToCloud(planId: String, includePrimaryVideo: Boolean, passphrase: CharArray) {
    if (state.isCloudSyncing) { passphrase.fill('\u0000'); return }
    val previous = recentScope ?: sessionScope
    val target = pipeline.cloudSyncTargetInfo()
    if (target == null) {
        state = state.copy(
            cloudSyncTarget = null,
            cloudSyncStatus = str(R.string.video_cloud_config_required),
        )
        passphrase.fill('\u0000')
        return
    }
    state = state.copy(
        cloudSyncTarget = target,
        isCloudSyncing = true,
        cloudSyncStatus = if (includePrimaryVideo) str(R.string.video_cloud_uploading_full) else str(R.string.video_cloud_uploading_lite),
        errorMessage = null,
    )
    scope.launch {
        try {
            val owner = if (previous != null) selectedScope(previous) else pipeline.captureScope()
            check(pipeline.isCurrentScope(owner)) { str(R.string.video_err_service_env_switched_retry) }
            val res = pipeline.uploadDraftToCloud(
                planId = planId,
                includePrimaryVideo = includePrimaryVideo,
                passphrase = passphrase,
                scope = owner,
            )
            val sizeMb = String.format(Locale.US, "%.1f MB", res.sizeBytes / (1024.0 * 1024.0))
            val modeLabel = if (res.mode == "full") str(R.string.video_cloud_mode_full) else str(R.string.video_cloud_mode_lite)
            state = state.copy(
                isCloudSyncing = false,
                cloudSyncStatus = str(R.string.video_cloud_uploaded_status_fmt, res.target.providerLabel, modeLabel, sizeMb),
                syncBannerMessage = str(R.string.video_cloud_synced_banner_fmt, res.target.providerLabel, res.title),
            )
            refreshRemoteDrafts()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            state = state.copy(
                isCloudSyncing = false,
                cloudSyncStatus = failure.message ?: str(R.string.video_cloud_upload_failed),
            )
        }
    }.invokeOnCompletion { passphrase.fill('\u0000') }
}

internal fun VideoStudioController.restoreDraftFromCloud(remoteItem: VideoDraftCloudSync.RemoteDraftItem, passphrase: CharArray) {
    if (state.isCloudSyncing) { passphrase.fill('\u0000'); return }
    val previous = recentScope ?: sessionScope
    state = state.copy(
        isCloudSyncing = true,
        cloudSyncStatus = str(R.string.video_cloud_restoring),
        errorMessage = null,
    )
    scope.launch {
        try {
            val owner = if (previous != null) selectedScope(previous) else pipeline.captureScope()
            check(pipeline.isCurrentScope(owner)) { str(R.string.video_err_service_env_switched_retry) }
            val restored = pipeline.restoreDraftFromCloud(remoteItem = remoteItem, passphrase = passphrase, scope = owner)
            val refreshed = runCatching { pipeline.listSessions(scope = owner) }.getOrDefault(state.recentSessions)
            val primaryUriStr = restored.snapshot.plan.probe.contentUri
            val note = if (restored.missingPrimarySource) {
                str(R.string.video_cloud_restored_lite)
            } else {
                str(R.string.video_cloud_restored_full)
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
                cloudSyncStatus = failure.message ?: str(R.string.video_cloud_restore_failed),
            )
        }
    }.invokeOnCompletion { passphrase.fill('\u0000') }
}

internal fun VideoStudioController.deleteRemoteDraft(remoteItem: VideoDraftCloudSync.RemoteDraftItem) {
    if (state.isCloudSyncing) return
    state = state.copy(isCloudSyncing = true, cloudSyncStatus = null)
    scope.launch {
        try {
            pipeline.deleteRemoteDraft(remoteItem)
            state = state.copy(
                isCloudSyncing = false,
                remoteDrafts = state.remoteDrafts.filterNot { it.sameSelection(remoteItem) },
                cloudSyncStatus = str(R.string.video_cloud_deleted),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            state = state.copy(
                isCloudSyncing = false,
                cloudSyncStatus = failure.message ?: str(R.string.video_cloud_delete_failed),
            )
        }
    }
}
