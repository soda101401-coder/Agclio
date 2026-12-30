package com.agclio.core.video

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/** Register user-selected Android media in the same Rust plan used by Video Studio and its MCP.
 * The original bytes remain in SAF (or the existing durable import directory), never in model input.
 */
class VideoRoomMediaImporter(context: Context) {
    private val app = context.applicationContext
    private val bridge = VideoBridgeClient(app)

    data class Registered(
        val planId: String,
        val assetId: String,
        val version: Int,
        val profile: String,
        val previewUri: String,
        val warning: String?,
    )

    suspend fun register(
        uri: Uri,
        kind: AssetKind,
        label: String,
        existingPlanId: String?,
        importId: String,
        expectedProfile: String,
    ): Registered {
        val owner = bridge.captureScope()
        check(owner.profile == expectedProfile) { "视频工程所属账号已切换，请重新选择素材。" }
        val durable = VideoSourceAccess.ensureDurableSourceUri(app, uri)
        val source = VideoSourceAccess.authorized(app, durable.uri.toString())
        val probe = SafMediaProber.probe(app, source).copy(fileName = label)
        require(probe.durationMs > 0L && when (kind) {
            AssetKind.VIDEO -> probe.width > 0 && probe.height > 0
            AssetKind.AUDIO -> probe.hasAudio
            AssetKind.IMAGE -> false
        }) { "无法读取所选音视频素材。" }

        // Target the exact active room project; any native missing-project/error receipt
        // is surfaced rather than silently starting a replacement project.
        val target = existingPlanId
        val (snapshot, assetId) = if (target == null) {
            require(kind == AssetKind.VIDEO) { "请先导入主视频，再添加音频素材。" }
            val created = bridge.createSessionSnapshot(
                probe = probe, transcript = Transcript(), planId = "dot-video-$importId",
                scope = owner,
            )
            require(created.plan.planId == "dot-video-$importId" && created.plan.probe.contentUri == source.toString()) { "视频项目源文件回执不一致。" }
            created to PRIMARY_ASSET_ID
        } else {
            val added = bridge.addAsset(target, probe, kind, assetId = "dot-$importId",
                label = label, scope = owner)
            require(added.snapshot.plan.planId == target &&
                added.asset.probe.contentUri == source.toString() && added.asset.kind == kind &&
                added.snapshot.plan.assets.any { it.assetId == added.asset.assetId && it.probe.contentUri == source.toString() }
            ) { "视频素材注册回执不一致。" }
            added.snapshot to added.asset.assetId
        }
        check(bridge.isCurrentScope(owner) && snapshot.activeVersion == snapshot.plan.version) {
            "视频工程所属连接或版本已切换，请重新选择素材。"
        }
        val preview = if (source.scheme == "file") FileProvider.getUriForFile(
            app, "${app.packageName}.fileprovider", File(requireNotNull(source.path)),
        ) else source
        return Registered(snapshot.plan.planId, assetId, snapshot.activeVersion, owner.profile,
            preview.toString(), durable.warning)
    }
}

/** Existing route navigation can hand off one exact project without keeping another project store. */
object VideoStudioProjectHandoff {
    data class Request(val planId: String, val profile: String)
    private val pending = AtomicReference<Request?>(null)

    fun open(planId: String, profile: String) { pending.set(Request(planId, profile)) }
    fun consume(profile: String): Request? = pending.getAndSet(null)?.takeIf { it.profile == profile }
}
