package com.agclio.ui.video

import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.agclio.core.video.CoverSpec
import com.agclio.core.video.EditPlan
import com.agclio.core.video.Media3VideoEngine
import com.agclio.core.video.VideoCoverRenderer
import com.agclio.core.video.VideoMediaFolder
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun VideoStudioController.startExport(aiInterpolation: Boolean = false) {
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
                resolution = resolution, includeSrt = includeSrt, scope = owner,
                aiInterpolation = aiInterpolation).collect { next ->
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

internal fun VideoStudioController.saveExportedToGallery(file: File) {
    if (saveGalleryJob?.isActive == true) return
    val revision = exportRevision
    saveGalleryJob = scope.launch {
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
                try {
                    val out = resolver.openOutputStream(targetUri) ?: error("无法写入相册")
                    out.use { stream ->
                        file.inputStream().use { input -> input.copyTo(stream) }
                    }
                    values.clear()
                    values.put(MediaStore.Video.Media.IS_PENDING, 0)
                    resolver.update(targetUri, values, null, null)
                } catch (err: Exception) {
                    runCatching { resolver.delete(targetUri, null, null) }
                    throw err
                }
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

internal fun VideoStudioController.hasIntroCover(plan: EditPlan? = state.plan): Boolean =
    plan != null && pipeline.hasIntroCoverSegment(plan)

internal fun VideoStudioController.setCoverCustomImage(uri: Uri?) {
    state = state.copy(coverCustomImageUri = uri, coverStatusMessage = null)
}

internal fun VideoStudioController.saveCoverToGallery(spec: CoverSpec, sourceBitmap: Bitmap) {
    val plan = state.plan ?: return
    if (state.isSavingCover) return
    state = state.copy(isSavingCover = true, coverStatusMessage = null, errorMessage = null)
    scope.launch {
        try {
            val rendered = withContext(Dispatchers.Default) {
                VideoCoverRenderer.renderCoverBitmap(sourceBitmap, spec, previewScale = 1f)
            }
            try {
                val fileName = "agclio_cover_${plan.planId.take(8)}_${System.currentTimeMillis()}.png"
                VideoCoverRenderer.saveCoverToGallery(appContext, rendered, fileName)
            } finally {
                if (!rendered.isRecycled) rendered.recycle()
            }
            state = state.copy(
                isSavingCover = false,
                coverStatusMessage = "已保存高清封面到相册 Pictures/AgclioCovers",
                syncBannerMessage = "高清封面已保存到相册",
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            state = state.copy(
                isSavingCover = false,
                coverStatusMessage = null,
                errorMessage = failure.message ?: "保存封面失败",
            )
        }
    }
}

internal fun VideoStudioController.applyCoverAsIntroFrame(spec: CoverSpec, sourceBitmap: Bitmap, durationMs: Long) {
    val plan = state.plan ?: return
    val uri = state.sourceUri ?: return
    val previous = sessionScope ?: return
    if (state.isSavingCover || state.isApplyingPatch) return
    val revision = beginOperation()
    state = state.copy(isSavingCover = true, isApplyingPatch = true, coverStatusMessage = null, errorMessage = null)
    activeJob = scope.launch {
        try {
            val owner = selectedScope(previous)
            if (!operations.isCurrent(revision)) return@launch
            val rendered = withContext(Dispatchers.Default) {
                VideoCoverRenderer.renderCoverBitmap(sourceBitmap, spec, previewScale = 1f)
            }
            val coverDir = VideoMediaFolder.COVER.directory(appContext).apply { mkdirs() }
            val coverFile = File(coverDir, "cover_${plan.planId.take(8)}_${System.currentTimeMillis()}.png")
            val coverW = rendered.width
            val coverH = rendered.height
            try {
                VideoCoverRenderer.saveCoverToFile(rendered, coverFile)
            } finally {
                if (!rendered.isRecycled) rendered.recycle()
            }
            if (!operations.isCurrent(revision)) return@launch
            val snapshot = pipeline.applyCoverIntroFrame(
                planId = plan.planId,
                plan = plan,
                coverFile = coverFile,
                coverWidth = coverW,
                coverHeight = coverH,
                durationMs = durationMs,
                scope = owner,
            )
            if (!operations.isCurrent(revision)) return@launch
            check(pipeline.isCurrentScope(owner) && snapshot.plan.planId == plan.planId) {
                "剪辑工程已切换，请刷新。"
            }
            val secLabel = String.format(Locale.US, "%.2f 秒", durationMs / 1000.0)
            state = state.copy(
                isSavingCover = false,
                coverStatusMessage = "已写入视频首帧（$secLabel）· 导出时自动生效",
            )
            publish(
                snapshot = snapshot,
                owner = owner,
                uri = uri,
                replaceSource = false,
                syncNotice = "已写入视频首帧封面 · v${snapshot.activeVersion}",
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (operations.isCurrent(revision)) {
                state = state.copy(
                    isSavingCover = false,
                    isApplyingPatch = false,
                    errorMessage = failure.message ?: "写入视频首帧失败",
                )
            }
        }
    }
}

internal fun VideoStudioController.removeCoverIntroFrame() {
    val plan = state.plan ?: return
    val uri = state.sourceUri ?: return
    val previous = sessionScope ?: return
    if (state.isSavingCover || state.isApplyingPatch) return
    val revision = beginOperation()
    state = state.copy(isSavingCover = true, isApplyingPatch = true, coverStatusMessage = null, errorMessage = null)
    activeJob = scope.launch {
        try {
            val owner = selectedScope(previous)
            if (!operations.isCurrent(revision)) return@launch
            val snapshot = pipeline.removeCoverIntroFrame(plan.planId, plan, scope = owner)
            if (!operations.isCurrent(revision)) return@launch
            if (snapshot == null) {
                state = state.copy(isSavingCover = false, isApplyingPatch = false)
                return@launch
            }
            check(pipeline.isCurrentScope(owner) && snapshot.plan.planId == plan.planId) {
                "剪辑工程已切换，请刷新。"
            }
            state = state.copy(isSavingCover = false, coverStatusMessage = "已移除视频首帧封面")
            publish(
                snapshot = snapshot,
                owner = owner,
                uri = uri,
                replaceSource = false,
                syncNotice = "已移除视频首帧封面 · v${snapshot.activeVersion}",
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (operations.isCurrent(revision)) {
                state = state.copy(
                    isSavingCover = false,
                    isApplyingPatch = false,
                    errorMessage = failure.message ?: "移除首帧封面失败",
                )
            }
        }
    }
}

internal fun VideoStudioController.buildShareIntent(file: File): Intent? = runCatching {
    val authority = "${appContext.packageName}.fileprovider"
    val contentUri = FileProvider.getUriForFile(appContext, authority, file)
    Intent(Intent.ACTION_SEND).apply {
        type = "video/mp4"
        putExtra(Intent.EXTRA_STREAM, contentUri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}.getOrNull()
