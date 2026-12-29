package com.agclio.core.video

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Materialize references from this snapshot only. Never substitute the main video for a missing layer. */
object VideoPlanSources {
    suspend fun resolve(context: Context, plan: EditPlan, source: Uri): Map<String, Uri> = withContext(Dispatchers.IO) {
        val assets = plan.assets.associateBy { it.assetId }
        val ids = buildSet {
            plan.keptSegments.forEach { add(it.assetId) }
            plan.pipTracks.forEach { add(it.assetId) }
            plan.audioTracks.forEach { add(it.assetId) }
            plan.overlays.filter { it.kind == OverlayKind.IMAGE || it.kind == OverlayKind.STICKER }
                .forEach { add(requireNotNull(it.assetId) { "图层 ${it.overlayId} 缺少素材" }) }
        }
        buildMap {
            put(PRIMARY_ASSET_ID, source)
            for (id in ids) {
                if (id.isEmpty() || id == PRIMARY_ASSET_ID) continue
                val raw = assets[id]?.probe?.contentUri
                val uri = if (!raw.isNullOrBlank()) {
                    VideoSourceAccess.authorizedRegisteredAsset(context, raw)
                } else {
                    VideoSfxLibrary.resolveUriIfBuiltin(context, id)
                        ?: VideoBgmLibrary.resolveUriIfPersonalBgm(context, id)
                        ?: VideoStickerLibrary.ensureDownloaded(context, id)?.let(Uri::fromFile)
                        ?: VideoBrollLibrary.resolveStock(context, id)
                }
                put(id, checkNotNull(uri) { "无法读取素材 $id，请检查下载、素材库或原文件授权" })
            }
        }
    }
}
