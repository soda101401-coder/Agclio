package com.agclio.ui.video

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

internal fun VideoStudioController.uploadDraftToCloud(planId: String, includePrimaryVideo: Boolean, passphrase: CharArray) {
    if (state.isCloudSyncing) { passphrase.fill('\u0000'); return }
    val previous = recentScope ?: sessionScope
    val target = pipeline.cloudSyncTargetInfo()
    if (target == null) {
        state = state.copy(
            cloudSyncTarget = null,
            cloudSyncStatus = "请先前往「设置 → 备份与云端」配置 S3 / R2 或 WebDAV",
        )
        passphrase.fill('\u0000')
        return
    }
    state = state.copy(
        cloudSyncTarget = target,
        isCloudSyncing = true,
        cloudSyncStatus = if (includePrimaryVideo) "正在打包原视频、加密并上传…" else "正在加密并上传轻工程包…",
        errorMessage = null,
    )
    scope.launch {
        try {
            val owner = if (previous != null) selectedScope(previous) else pipeline.captureScope()
            check(pipeline.isCurrentScope(owner)) { "视频服务所属环境已切换，请重试。" }
            val res = pipeline.uploadDraftToCloud(
                planId = planId,
                includePrimaryVideo = includePrimaryVideo,
                passphrase = passphrase,
                scope = owner,
            )
            val sizeMb = String.format(Locale.US, "%.1f MB", res.sizeBytes / (1024.0 * 1024.0))
            val modeLabel = if (res.mode == "full") "完整包" else "轻工程包"
            state = state.copy(
                isCloudSyncing = false,
                cloudSyncStatus = "已加密上传到 ${res.target.providerLabel} · $modeLabel ($sizeMb)",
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
    }.invokeOnCompletion { passphrase.fill('\u0000') }
}

internal fun VideoStudioController.restoreDraftFromCloud(remoteItem: VideoDraftCloudSync.RemoteDraftItem, passphrase: CharArray) {
    if (state.isCloudSyncing) { passphrase.fill('\u0000'); return }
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
            val restored = pipeline.restoreDraftFromCloud(remoteItem = remoteItem, passphrase = passphrase, scope = owner)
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
