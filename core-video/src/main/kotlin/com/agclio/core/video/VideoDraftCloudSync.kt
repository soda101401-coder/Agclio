package com.agclio.core.video

import android.content.Context
import com.agclio.data.backup.remote.RemoteBackupFiles
import com.agclio.data.backup.remote.RemoteBackupItem
import com.agclio.data.backup.remote.RemoteBackupProfile
import com.agclio.data.backup.remote.RemoteBackupProvider
import com.agclio.data.backup.remote.RemoteBackupStore
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Zero-server video draft cloud sync using the same passphrase-encrypted archive format as [RemoteBackupStore].
 * Legacy unencrypted ZIPs remain readable; new uploads are encrypted before any storage request.
 * (S3 / Cloudflare R2 / OSS / MinIO + WebDAV / Jianguoyun / Alist-mounted Google Drive / NAS).
 */
object VideoDraftCloudSync {
    private const val REMOTE_PREFIX = "vstudio_"
    private const val REMOTE_SUFFIX = ".agclio-video.zip"

    data class RemoteTargetInfo(
        val providerLabel: String,
        val locationLabel: String,
    )

    /** Own the exact listed remote object and memory-only target profile. No credentials in toString. */
    class RemoteDraftItem internal constructor(
        private val nativeItem: RemoteBackupItem,
        val planId: String,
        val mode: String, // "full" or "light"
        private val targetOwner: RemoteBackupProfile,
    ) {
        val remoteName: String get() = nativeItem.name
        val remoteId: String get() = nativeItem.remoteId
        val sizeBytes: Long get() = nativeItem.sizeBytes
        val lastModifiedMs: Long get() = nativeItem.lastModifiedMs
        val encrypted: Boolean get() = RemoteBackupFiles.expectsEncryption(remoteName)

        internal fun itemFor(profile: RemoteBackupProfile): RemoteBackupItem {
            check(targetOwner == profile) { "云端存储配置已切换，请刷新草稿列表" }
            return nativeItem
        }

        fun sameSelection(other: RemoteDraftItem): Boolean =
            targetOwner == other.targetOwner && remoteId == other.remoteId
    }

    data class UploadDraftResult(
        val remoteName: String,
        val planId: String,
        val title: String,
        val mode: String,
        val sizeBytes: Long,
        val bundledMediaCount: Int,
        val skippedMediaCount: Int,
        val target: RemoteTargetInfo,
    )

    data class RestoreDraftResult(
        val remoteName: String,
        val snapshot: VideoBridgeClient.SessionSnapshot,
        val mode: String,
        val restoredMediaCount: Int,
        val missingPrimarySource: Boolean,
    )

    fun targetInfo(context: Context): RemoteTargetInfo? {
        val profile = RemoteBackupStore.load(context.applicationContext) ?: return null
        if (!profile.isConfigured()) return null
        val label = when (profile.provider) {
            RemoteBackupProvider.S3 -> if (profile.endpoint.contains("r2.cloudflarestorage.com", ignoreCase = true)) {
                "Cloudflare R2"
            } else {
                "S3 对象存储"
            }
            RemoteBackupProvider.WEBDAV -> "WebDAV 云盘"
            RemoteBackupProvider.GOOGLE_DRIVE -> "Google Drive"
        }
        val location = buildString {
            if (profile.provider == RemoteBackupProvider.S3 && profile.bucket.isNotBlank()) {
                append(profile.bucket)
                if (profile.directory.isNotBlank()) append("/").append(profile.directory)
            } else if (profile.provider == RemoteBackupProvider.GOOGLE_DRIVE) {
                append(profile.directory.ifBlank { "Agclio" })
            } else {
                append(profile.directory.ifBlank { "/" })
            }
        }
        return RemoteTargetInfo(providerLabel = label, locationLabel = location)
    }

    internal fun buildRemoteFileName(planId: String, includePrimaryVideo: Boolean): String {
        val safeId = planId.trim().filter { it.isLetterOrDigit() || it == '_' || it == '-' }.take(64)
        require(safeId.isNotEmpty()) { "无效草稿 planId" }
        val mode = if (includePrimaryVideo) "full" else "light"
        return "$REMOTE_PREFIX${safeId}_$mode$REMOTE_SUFFIX.agclbk"
    }

    internal fun parseRemoteFileName(name: String): Pair<String, String>? {
        if (!RemoteBackupFiles.isBasename(name)) return null
        val archiveName = if (RemoteBackupFiles.expectsEncryption(name)) name.dropLast(".agclbk".length) else name
        if (!archiveName.startsWith(REMOTE_PREFIX) || !archiveName.endsWith(REMOTE_SUFFIX)) return null
        val stem = archiveName.removePrefix(REMOTE_PREFIX).removeSuffix(REMOTE_SUFFIX)
        return when {
            stem.endsWith("_full") && stem.length > "_full".length -> stem.removeSuffix("_full") to "full"
            stem.endsWith("_light") && stem.length > "_light".length -> stem.removeSuffix("_light") to "light"
            stem.isNotBlank() -> stem to "light"
            else -> null
        }
    }

    suspend fun listRemoteDrafts(context: Context): List<RemoteDraftItem> = withContext(Dispatchers.IO) {
        val profile = requireProfile(context)
        val storage = profile.toStorage()
        val rawItems = storage.list().getOrElse { err ->
            throw IOException("读取云端草稿列表失败：${err.message ?: err.javaClass.simpleName}", err)
        }
        rawItems.mapNotNull { item ->
            val parsed = parseRemoteFileName(item.name) ?: return@mapNotNull null
            RemoteDraftItem(
                nativeItem = item,
                planId = parsed.first,
                mode = parsed.second,
                targetOwner = profile,
            )
        }.sortedByDescending { it.lastModifiedMs }
    }

    suspend fun uploadDraft(
        context: Context,
        bridgeClient: VideoBridgeClient,
        planId: String,
        includePrimaryVideo: Boolean = false,
        passphrase: CharArray,
        scope: VideoBridgeClient.Scope? = null,
    ): UploadDraftResult = withContext(Dispatchers.IO) {
        require(passphrase.size >= 8) { "备份口令至少 8 位字符" }
        val appContext = context.applicationContext
        val profile = requireProfile(appContext)
        val target = targetInfo(appContext) ?: throw IllegalStateException("未配置云端存储")
        val bundleJson = bridgeClient.exportSessionBundleJson(planId, scope)

        val scratchDir = File(appContext.cacheDir, "video_cloud_sync").apply { mkdirs() }
        val tempZip = File(scratchDir, "upload_${System.nanoTime()}.agclio-video.zip")
        try {
            val packed = VideoDraftBundleCodec.packBundle(
                context = appContext,
                bundleEnvelopeJson = bundleJson,
                outputZip = tempZip,
                includePrimaryVideo = includePrimaryVideo,
            )
            val remoteName = RemoteBackupStore.uploadEncrypted(
                storage = profile.toStorage(),
                sourceArchive = packed.archiveFile,
                remoteName = buildRemoteFileName(packed.planId, includePrimaryVideo),
                passphrase = passphrase,
                scratchDir = scratchDir,
            ).getOrElse { err ->
                throw IOException("上传云端草稿失败：${err.message ?: err.javaClass.simpleName}", err)
            }
            UploadDraftResult(
                remoteName = remoteName,
                planId = packed.planId,
                title = packed.title,
                mode = packed.mode,
                sizeBytes = packed.archiveSizeBytes,
                bundledMediaCount = packed.bundledMediaCount,
                skippedMediaCount = packed.skippedMediaCount,
                target = target,
            )
        } finally {
            runCatching { tempZip.delete() }
        }
    }

    suspend fun downloadAndRestoreDraft(
        context: Context,
        bridgeClient: VideoBridgeClient,
        remoteItem: RemoteDraftItem,
        passphrase: CharArray,
        scope: VideoBridgeClient.Scope? = null,
    ): RestoreDraftResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val profile = requireProfile(appContext)
        val selected = remoteItem.itemFor(profile)

        val scratchDir = File(appContext.cacheDir, "video_cloud_sync").apply { mkdirs() }
        val tempZip = File(scratchDir, "download_${System.nanoTime()}.agclio-video.zip")
        try {
            RemoteBackupStore.downloadAndDecrypt(
                storage = profile.toStorage(),
                remoteItem = selected,
                targetArchive = tempZip,
                passphrase = passphrase,
                scratchDir = scratchDir,
            ).getOrElse { err ->
                throw IOException("下载云端草稿失败：${err.message ?: err.javaClass.simpleName}", err)
            }
            val unpacked = VideoDraftBundleCodec.unpackBundle(appContext, tempZip)
            val snapshot = bridgeClient.importSessionBundleJson(unpacked.recordJson, scope)
            RestoreDraftResult(
                remoteName = selected.name,
                snapshot = snapshot,
                mode = unpacked.mode,
                restoredMediaCount = unpacked.restoredMediaCount,
                missingPrimarySource = unpacked.missingPrimarySource,
            )
        } finally {
            runCatching { tempZip.delete() }
        }
    }

    suspend fun deleteRemoteDraft(context: Context, remoteItem: RemoteDraftItem) = withContext(Dispatchers.IO) {
        val profile = requireProfile(context)
        val selected = remoteItem.itemFor(profile)
        profile.toStorage().delete(selected).getOrElse { err ->
            throw IOException("删除云端草稿失败：${err.message ?: err.javaClass.simpleName}", err)
        }
    }

    private fun requireProfile(context: Context) =
        RemoteBackupStore.load(context.applicationContext)?.takeIf { it.isConfigured() }
            ?: throw IllegalStateException(
                "尚未配置远端云存储。请先前往「设置 → 备份与云端」配置 Google Drive、S3 / Cloudflare R2 或 WebDAV。",
            )
}
