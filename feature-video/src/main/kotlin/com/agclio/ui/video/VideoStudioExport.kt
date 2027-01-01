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
import com.agclio.core.resources.R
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
                    check(pipeline.isCurrentScope(owner)) { str(R.string.video_err_service_env_switched) }
                    state = state.copy(exportState = next)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (stillSelected()) state = state.copy(exportState =
                Media3VideoEngine.ExportState.Failed(failure.message ?: str(R.string.video_export_hw_failed)))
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
                ) ?: error(str(R.string.video_export_gallery_create_failed))
                try {
                    val out = resolver.openOutputStream(targetUri) ?: error(str(R.string.video_export_gallery_write_failed))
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
                str(R.string.video_export_saved_movies)
            } else {
                saved.exceptionOrNull()?.message ?: str(R.string.video_export_save_gallery_failed)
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
                coverStatusMessage = str(R.string.video_export_cover_saved_status),
                syncBannerMessage = str(R.string.video_export_cover_saved_banner),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            state = state.copy(
                isSavingCover = false,
                coverStatusMessage = null,
                errorMessage = failure.message ?: str(R.string.video_export_cover_save_failed),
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
                str(R.string.video_err_project_switched_refresh)
            }
            val secLabel = str(R.string.video_export_sec_fmt, durationMs / 1000.0)
            state = state.copy(
                isSavingCover = false,
                coverStatusMessage = str(R.string.video_export_intro_cover_set_status_fmt, secLabel),
            )
            publish(
                snapshot = snapshot,
                owner = owner,
                uri = uri,
                replaceSource = false,
                syncNotice = str(R.string.video_export_intro_cover_set_banner_fmt, snapshot.activeVersion),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (operations.isCurrent(revision)) {
                state = state.copy(
                    isSavingCover = false,
                    isApplyingPatch = false,
                    errorMessage = failure.message ?: str(R.string.video_export_intro_cover_set_failed),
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
                str(R.string.video_err_project_switched_refresh)
            }
            state = state.copy(isSavingCover = false, coverStatusMessage = str(R.string.video_export_intro_cover_removed_status))
            publish(
                snapshot = snapshot,
                owner = owner,
                uri = uri,
                replaceSource = false,
                syncNotice = str(R.string.video_export_intro_cover_removed_banner_fmt, snapshot.activeVersion),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (operations.isCurrent(revision)) {
                state = state.copy(
                    isSavingCover = false,
                    isApplyingPatch = false,
                    errorMessage = failure.message ?: str(R.string.video_export_intro_cover_remove_failed),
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
