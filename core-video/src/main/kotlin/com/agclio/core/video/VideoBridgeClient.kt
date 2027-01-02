package com.agclio.core.video

import com.agclio.data.local.AgentPersistentStorage
import com.agclio.data.local.LocalServerManager
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.local.SharedHttpClient
import com.agclio.data.local.RustPublicServices
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Typed HTTP client talking to Agclio's local Rust bridge `/api/video/` routes.
 * Reuses the bridge's ephemeral loopback port and per-launch auth header.
 */
class VideoBridgeClient(
    private val context: Context,
    private val httpClient: OkHttpClient = defaultHttpClient(),
) {
    private val appContext = context.applicationContext

    @Serializable
    private data class CreateSessionPayload(
        val planId: String? = null,
        val probe: MediaProbe,
        val assets: List<MediaAsset> = emptyList(),
        val transcript: Transcript,
        val request: EditRequest = EditRequest(),
    )

    @Serializable
    private data class AddAssetPayload(
        val dubVersion: Int? = null,
        val assetId: String? = null,
        val kind: AssetKind = AssetKind.VIDEO,
        val probe: MediaProbe,
        val label: String? = null,
        val transcript: Transcript? = null,
        val useAsVoiceover: Boolean = false,
        val audioProfile: AudioProfile? = null,
    )

    @Serializable
    private data class AddAssetEnvelope(
        val success: Boolean = false,
        val asset: MediaAsset? = null,
        val plan: EditPlan? = null,
        val activeVersion: Int? = null,
        val versionCount: Int? = null,
        val parentVersion: Int? = null,
        val request: EditRequest? = null,
        val error: String? = null,
    )

    @Serializable
    private data class PlanEnvelope(
        val success: Boolean = false,
        val plan: EditPlan? = null,
        val activeVersion: Int? = null,
        val versionCount: Int? = null,
        val parentVersion: Int? = null,
        val request: EditRequest? = null,
        val error: String? = null,
    )

    @Serializable
    private data class PackedEnvelope(
        val success: Boolean = false,
        val packed: PackedTranscript? = null,
        val error: String? = null,
    )

    @Serializable
    private data class ExportPayload(
        val resolution: String = "1080p",
        val includeSrt: Boolean = true,
        val version: Int? = null,
    )

    @Serializable
    data class ExportReceipt(
        val success: Boolean = false,
        val status: String = "",
        val jobId: String = "",
        val planId: String = "",
        val version: Int = 0,
        val resolution: String = "1080p",
        val srt: String? = null,
        val error: String? = null,
    )

    @Serializable
    data class SessionSummary(
        val planId: String,
        val title: String? = null,
        val fileName: String = "",
        val contentUri: String? = null,
        val activeVersion: Int = 1,
        val versionCount: Int = 1,
        val sourceDurationMs: Long = 0L,
        val outputDurationMs: Long = 0L,
        val savedMs: Long = 0L,
        val savedRatio: Float = 0f,
        val segmentCount: Int = 0,
        val style: EditStyle = EditStyle.NATURAL,
        val aspectRatio: AspectRatio = AspectRatio.PORTRAIT_9X16,
        val captionPreset: CaptionPreset = CaptionPreset.CLEAN,
        val updatedAtMs: Long = 0L,
    ) {
        val displayTitle: String
            get() = title?.trim()?.takeIf { it.isNotEmpty() }
                ?: fileName.ifBlank { "工程 ${planId.take(8)}" }
    }

    @Serializable
    data class AssetMemoryEntry(
        val fingerprint: String,
        val fileName: String = "",
        val durationMs: Long = 0L,
        val width: Int = 0,
        val height: Int = 0,
        val hasAudio: Boolean = false,
        val updatedAtMs: Long = 0L,
        val hitCount: Int = 0,
        val shots: List<ShotCard> = emptyList(),
    )

    @Serializable
    private data class RenameAssetPayload(
        val label: String? = null,
    )

    @Serializable
    private data class AssetMemoryListEnvelope(
        val success: Boolean = false,
        val count: Int = 0,
        val maxEntries: Int = 512,
        val entries: List<AssetMemoryEntry> = emptyList(),
        val error: String? = null,
    )

    @Serializable
    private data class AssetMemoryDeleteEnvelope(
        val success: Boolean = false,
        val deleted: Boolean = false,
        val error: String? = null,
    )

    @Serializable
    private data class AssetMemoryClearEnvelope(
        val success: Boolean = false,
        val cleared: Int = 0,
        val error: String? = null,
    )

    @Serializable
    private data class RenameSessionPayload(
        val title: String? = null,
    )

    @Serializable
    private data class RenameSessionEnvelope(
        val success: Boolean = false,
        val session: SessionSummary? = null,
        val error: String? = null,
    )

    @Serializable
    private data class DeleteSessionEnvelope(
        val success: Boolean = false,
        val planId: String? = null,
        val deleted: Boolean = false,
        val error: String? = null,
    )

    @Serializable
    private data class SessionsEnvelope(
        val success: Boolean = false,
        val sessions: List<SessionSummary> = emptyList(),
        val error: String? = null,
    )

    @Serializable
    private data class TrendListEnvelope(
        val success: Boolean = false,
        val snapshots: List<TrendSnapshotSummary> = emptyList(),
        val error: String? = null,
    )

    @Serializable
    private data class TrendCaptureEnvelope(
        val success: Boolean = false,
        val summary: TrendSnapshotSummary? = null,
        val error: String? = null,
    )

    @Serializable
    private data class TrendDeleteEnvelope(
        val success: Boolean = false,
        val deleted: Boolean = false,
        val error: String? = null,
    )

    data class SessionSnapshot(
        val activeVersion: Int,
        val versionCount: Int,
        val request: EditRequest,
        val plan: EditPlan,
        val parentVersion: Int? = null,
    )

    data class AddedAssetResult(
        val asset: MediaAsset,
        val snapshot: SessionSnapshot,
    )

    @Serializable
    data class StoryboardSnapshot(
        val planId: String = "",
        val activeVersion: Int = 1,
        val shotCards: List<ShotCard> = emptyList(),
        val shotSheet: ShotSheet? = null,
        val contactSheetCount: Int = 0,
        val error: String? = null,
    )

    @Serializable
    private data class UpsertShotsPayload(
        val shots: List<ShotCard>,
        val replaceAll: Boolean = false,
    )

    @Serializable
    private data class UpsertShotsEnvelope(
        val planId: String = "",
        val activeVersion: Int = 1,
        val shotCount: Int = 0,
        val error: String? = null,
    )

    @Serializable
    private data class SaveContactSheetsPayload(
        val contactSheets: List<ContactSheetArtifact>,
        val replaceAll: Boolean = false,
    )

    @Serializable
    private data class SaveContactSheetsEnvelope(
        val planId: String = "",
        val activeVersion: Int = 1,
        val contactSheetCount: Int = 0,
        val error: String? = null,
    )

    @Serializable
    private data class SetShotSheetEnvelope(
        val planId: String = "",
        val activeVersion: Int = 1,
        val shotSheet: ShotSheet? = null,
        val error: String? = null,
    )

    @Serializable
    private data class CompileShotSheetEnvelope(
        val planId: String = "",
        val version: Int = 0,
        val error: String? = null,
    )

    class Scope internal constructor(
        internal val baseUrl: String,
        internal val headers: Map<String, String>,
        internal val generation: String?,
        val profile: String,
        val owner: String,
    )

    suspend fun captureScope(): Scope {
        val profile = AgentPersistentStorage.activeProfile(appContext)
        val endpoint = RustPublicServices.localVideoMcpEndpoint(appContext)
            ?: throw IOException("本地视频剪辑服务当前不可用，请确认 Rust 本地桥已启动。")
        val base = endpoint.url.removeSuffix("/api/mcp/video").trimEnd('/')
        val host = LocalServerManager.rustHostConnection()
        val generation = host.generation?.takeIf { host.baseUrl?.trimEnd('/') == base }
        val owner = if (generation != null) "local-video:$profile" else "$base:$profile"
        return Scope(base, endpoint.headers.toMap(), generation, profile, owner).also(::requireCurrent)
    }

    fun sameScopeOwner(old: Scope, new: Scope): Boolean = old.owner == new.owner

    fun isCurrentScope(scope: Scope): Boolean {
        if (AuthPreferences.isRemoteEndpoint() || AgentPersistentStorage.activeProfile(appContext) != scope.profile) return false
        val host = LocalServerManager.rustHostConnection()
        return if (scope.generation != null) {
            host.generation == scope.generation && host.baseUrl?.trimEnd('/') == scope.baseUrl
        } else host.generation == null && AuthPreferences.currentBridgeHttpUrl.trimEnd('/') == scope.baseUrl
    }

    private fun requireCurrent(scope: Scope) {
        check(isCurrentScope(scope)) { "视频工程所属连接已切换，请重新打开工程。" }
    }

    private suspend inline fun <T> scoped(scope: Scope?, crossinline action: (Scope) -> T): T {
        val captured = scope ?: captureScope()
        return withContext(Dispatchers.IO) {
            requireCurrent(captured)
            action(captured).also { requireCurrent(captured) }
        }
    }

    private fun PlanEnvelope.snapshot(): SessionSnapshot {
        val value = plan ?: throw IOException(error ?: "未找到剪辑方案")
        if (!success) throw IOException(error ?: "读取剪辑会话失败")
        return SessionSnapshot(
            activeVersion = activeVersion ?: value.version,
            versionCount = versionCount ?: value.version,
            request = request ?: throw IOException("剪辑方案缺少原生请求"),
            plan = value,
            parentVersion = parentVersion,
        )
    }

    suspend fun createSessionSnapshot(
        probe: MediaProbe,
        transcript: Transcript,
        initialRequest: EditRequest = EditRequest(),
        planId: String? = null,
        scope: Scope? = null,
        assets: List<MediaAsset> = emptyList(),
    ): SessionSnapshot = scoped(scope) { captured ->
        val payload = json.encodeToString(CreateSessionPayload(planId, probe, assets, transcript, initialRequest))
        postJson<PlanEnvelope>("${captured.baseUrl}/api/video/sessions", captured.headers, payload).snapshot()
    }

    suspend fun createSession(
        probe: MediaProbe, transcript: Transcript, initialRequest: EditRequest = EditRequest(), planId: String? = null,
    ): EditPlan = createSessionSnapshot(probe, transcript, initialRequest, planId).plan

    suspend fun addAsset(
        planId: String,
        probe: MediaProbe,
        kind: AssetKind = AssetKind.VIDEO,
        assetId: String? = null,
        label: String? = null,
        transcript: Transcript? = null,
        useAsVoiceover: Boolean = false,
        audioProfile: AudioProfile? = null,
        scope: Scope? = null,
        dubVersion: Int? = null,
    ): AddedAssetResult = scoped(scope) { captured ->
        val payload = json.encodeToString(
            AddAssetPayload(
                dubVersion = dubVersion,
                assetId = assetId,
                kind = kind,
                probe = probe,
                label = label,
                transcript = transcript,
                useAsVoiceover = useAsVoiceover,
                audioProfile = audioProfile,
            ),
        )
        val env = postJson<AddAssetEnvelope>(
            "${captured.baseUrl}/api/video/sessions/$planId/assets",
            captured.headers,
            payload,
        )
        if (!env.success || env.asset == null || env.plan == null) {
            throw IOException(env.error ?: "添加素材失败")
        }
        val snap = SessionSnapshot(
            activeVersion = env.activeVersion ?: env.plan.version,
            versionCount = env.versionCount ?: env.plan.version,
            request = env.request ?: throw IOException("剪辑方案缺少原生请求"),
            plan = env.plan,
            parentVersion = env.parentVersion,
        )
        AddedAssetResult(asset = env.asset, snapshot = snap)
    }

    suspend fun renameAsset(
        planId: String,
        assetId: String,
        label: String?,
        scope: Scope? = null,
    ): AddedAssetResult = scoped(scope) { captured ->
        val env = patchJson<AddAssetEnvelope>(
            "${captured.baseUrl}/api/video/sessions/$planId/assets/${android.net.Uri.encode(assetId)}",
            captured.headers,
            json.encodeToString(RenameAssetPayload(label = label)),
        )
        if (!env.success || env.asset == null || env.plan == null) {
            throw IOException(env.error ?: "重命名素材失败")
        }
        val snap = SessionSnapshot(
            activeVersion = env.activeVersion ?: env.plan.version,
            versionCount = env.versionCount ?: env.plan.version,
            request = env.request ?: throw IOException("剪辑方案缺少原生请求"),
            plan = env.plan,
            parentVersion = env.parentVersion,
        )
        AddedAssetResult(asset = env.asset, snapshot = snap)
    }

    suspend fun removeAsset(
        planId: String,
        assetId: String,
        force: Boolean = false,
        scope: Scope? = null,
    ): SessionSnapshot = scoped(scope) { captured ->
        val query = if (force) "?force=true" else ""
        val env = deleteJson<PlanEnvelope>(
            "${captured.baseUrl}/api/video/sessions/$planId/assets/${android.net.Uri.encode(assetId)}$query",
            captured.headers,
        )
        env.snapshot()
    }

    suspend fun listAssetMemory(scope: Scope? = null): List<AssetMemoryEntry> = scoped(scope) { captured ->
        val env = getJson<AssetMemoryListEnvelope>(
            "${captured.baseUrl}/api/video/asset-memory",
            captured.headers,
        )
        if (!env.success) throw IOException(env.error ?: "读取素材记忆失败")
        env.entries
    }

    suspend fun deleteAssetMemoryEntry(fingerprint: String, scope: Scope? = null): Boolean = scoped(scope) { captured ->
        val env = deleteJson<AssetMemoryDeleteEnvelope>(
            "${captured.baseUrl}/api/video/asset-memory/${android.net.Uri.encode(fingerprint)}",
            captured.headers,
        )
        if (!env.success) throw IOException(env.error ?: "删除素材记忆失败")
        env.deleted
    }

    suspend fun clearAssetMemory(scope: Scope? = null): Int = scoped(scope) { captured ->
        val env = deleteJson<AssetMemoryClearEnvelope>(
            "${captured.baseUrl}/api/video/asset-memory",
            captured.headers,
        )
        if (!env.success) throw IOException(env.error ?: "清空素材记忆失败")
        env.cleared
    }

    suspend fun listSessions(scope: Scope? = null): List<SessionSummary> = scoped(scope) { captured ->
        val env = getJson<SessionsEnvelope>("${captured.baseUrl}/api/video/sessions", captured.headers)
        if (!env.success) throw IOException(env.error ?: "读取剪辑会话失败")
        env.sessions
    }

    suspend fun getSession(planId: String, scope: Scope? = null): SessionSnapshot = scoped(scope) { captured ->
        getJson<PlanEnvelope>("${captured.baseUrl}/api/video/sessions/$planId", captured.headers).snapshot()
    }

    suspend fun renameSession(
        planId: String,
        title: String?,
        scope: Scope? = null,
    ): SessionSummary = scoped(scope) { captured ->
        val env = patchJson<RenameSessionEnvelope>(
            "${captured.baseUrl}/api/video/sessions/$planId",
            captured.headers,
            json.encodeToString(RenameSessionPayload(title = title)),
        )
        if (!env.success || env.session == null) {
            throw IOException(env.error ?: "重命名草稿失败")
        }
        env.session
    }

    suspend fun deleteSession(
        planId: String,
        scope: Scope? = null,
    ): Boolean = scoped(scope) { captured ->
        val env = deleteJson<DeleteSessionEnvelope>(
            "${captured.baseUrl}/api/video/sessions/$planId",
            captured.headers,
        )
        if (!env.success) {
            throw IOException(env.error ?: "删除草稿失败")
        }
        env.deleted
    }

    suspend fun applyPatchSnapshot(planId: String, patch: EditPatch, scope: Scope? = null): SessionSnapshot =
        scoped(scope) { captured ->
            postJson<PlanEnvelope>("${captured.baseUrl}/api/video/sessions/$planId/plan", captured.headers,
                json.encodeToString(patch)).snapshot()
        }

    suspend fun applyPatch(planId: String, patch: EditPatch): EditPlan = applyPatchSnapshot(planId, patch).plan

    suspend fun selectVersionSnapshot(planId: String, version: Int, scope: Scope? = null): SessionSnapshot =
        scoped(scope) { captured ->
            postJson<PlanEnvelope>("${captured.baseUrl}/api/video/sessions/$planId/version/$version", captured.headers, "{}").snapshot()
        }

    suspend fun selectVersion(planId: String, version: Int): EditPlan = selectVersionSnapshot(planId, version).plan

    suspend fun undoSession(planId: String, scope: Scope? = null): SessionSnapshot = scoped(scope) { captured ->
        postJson<PlanEnvelope>("${captured.baseUrl}/api/video/sessions/$planId/undo", captured.headers, "{}").snapshot()
    }

    suspend fun getPackedTranscript(planId: String, scope: Scope? = null): PackedTranscript = scoped(scope) { captured ->
        val env = getJson<PackedEnvelope>("${captured.baseUrl}/api/video/sessions/$planId/transcript", captured.headers)
        env.packed ?: throw IOException(env.error ?: "读取压缩转写稿失败")
    }

    suspend fun getSrt(planId: String, version: Int, scope: Scope? = null): String = scoped(scope) { captured ->
        val req = Request.Builder().url("${captured.baseUrl}/api/video/sessions/$planId/srt?version=$version")
            .apply { captured.headers.forEach { (k, v) -> header(k, v) } }.get().build()
        httpClient.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("获取 SRT 失败 (${resp.code}): $body")
            body
        }
    }

    suspend fun requestExport(
        planId: String, resolution: String = "1080p", includeSrt: Boolean = true,
        version: Int? = null, scope: Scope? = null,
    ): ExportReceipt = scoped(scope) { captured ->
        val receipt = postJson<ExportReceipt>("${captured.baseUrl}/api/video/sessions/$planId/export", captured.headers,
            json.encodeToString(ExportPayload(resolution, includeSrt, version)))
        if (!receipt.success) throw IOException(receipt.error ?: "触发导出失败")
        receipt
    }

    suspend fun listTrends(scope: Scope? = null): List<TrendSnapshotSummary> = scoped(scope) { captured ->
        val env = getJson<TrendListEnvelope>("${captured.baseUrl}/api/video/trends", captured.headers)
        if (!env.success) throw IOException(env.error ?: "读取热点快照失败")
        env.snapshots
    }

    suspend fun captureTrend(
        request: CaptureTrendRequest,
        scope: Scope? = null,
    ): TrendSnapshotSummary = scoped(scope) { captured ->
        val env = postJson<TrendCaptureEnvelope>(
            "${captured.baseUrl}/api/video/trends",
            captured.headers,
            json.encodeToString(request),
        )
        if (!env.success || env.summary == null) {
            throw IOException(env.error ?: "保存热点快照失败")
        }
        env.summary
    }

    suspend fun deleteTrend(snapshotId: String, scope: Scope? = null): Boolean = scoped(scope) { captured ->
        val env = deleteJson<TrendDeleteEnvelope>(
            "${captured.baseUrl}/api/video/trends/$snapshotId",
            captured.headers,
        )
        if (!env.success) throw IOException(env.error ?: "删除热点快照失败")
        env.deleted
    }

    suspend fun upsertPersonalBgm(entry: PersonalBgmEntry, scope: Scope? = null) = scoped(scope) { captured ->
        postJson<kotlinx.serialization.json.JsonObject>(
            "${captured.baseUrl}/api/video/bgm",
            captured.headers,
            json.encodeToString(PersonalBgmEntry.serializer(), entry),
        )
    }

    suspend fun deletePersonalBgm(assetId: String, scope: Scope? = null) = scoped(scope) { captured ->
        deleteJson<kotlinx.serialization.json.JsonObject>(
            "${captured.baseUrl}/api/video/bgm/$assetId",
            captured.headers,
        )
    }

    suspend fun getStoryboard(
        planId: String,
        scope: Scope? = null,
    ): StoryboardSnapshot = scoped(scope) { captured ->
        val snap = getJson<StoryboardSnapshot>("${captured.baseUrl}/api/video/sessions/$planId/storyboard", captured.headers)
        if (!snap.error.isNullOrBlank()) throw IOException(snap.error)
        snap
    }

    suspend fun upsertShots(
        planId: String,
        shots: List<ShotCard>,
        replaceAll: Boolean = false,
        scope: Scope? = null,
    ): Int = scoped(scope) { captured ->
        val env = postJson<UpsertShotsEnvelope>(
            "${captured.baseUrl}/api/video/sessions/$planId/storyboard/shots",
            captured.headers,
            json.encodeToString(UpsertShotsPayload(shots, replaceAll)),
        )
        if (!env.error.isNullOrBlank()) throw IOException(env.error)
        env.shotCount
    }

    suspend fun saveContactSheets(
        planId: String,
        contactSheets: List<ContactSheetArtifact>,
        replaceAll: Boolean = false,
        scope: Scope? = null,
    ): Int = scoped(scope) { captured ->
        val env = postJson<SaveContactSheetsEnvelope>(
            "${captured.baseUrl}/api/video/sessions/$planId/storyboard/contact-sheets",
            captured.headers,
            json.encodeToString(SaveContactSheetsPayload(contactSheets, replaceAll)),
        )
        if (!env.error.isNullOrBlank()) throw IOException(env.error)
        env.contactSheetCount
    }

    suspend fun setShotSheet(
        planId: String,
        sheet: ShotSheet,
        scope: Scope? = null,
    ): ShotSheet = scoped(scope) { captured ->
        val env = postJson<SetShotSheetEnvelope>(
            "${captured.baseUrl}/api/video/sessions/$planId/storyboard/sheet",
            captured.headers,
            json.encodeToString(sheet),
        )
        env.shotSheet ?: throw IOException(env.error ?: "保存分镜表失败")
    }

    suspend fun compileShotSheetSnapshot(
        planId: String,
        scope: Scope? = null,
    ): SessionSnapshot = scoped(scope) { captured ->
        val env = postJson<CompileShotSheetEnvelope>(
            "${captured.baseUrl}/api/video/sessions/$planId/storyboard/compile",
            captured.headers,
            "{}",
        )
        if (!env.error.isNullOrBlank()) throw IOException(env.error)
        getJson<PlanEnvelope>("${captured.baseUrl}/api/video/sessions/$planId", captured.headers).snapshot()
    }

    suspend fun exportSessionBundleJson(
        planId: String,
        scope: Scope? = null,
    ): String = scoped(scope) { captured ->
        val req = Request.Builder()
            .url("${captured.baseUrl}/api/video/sessions/$planId/bundle")
            .apply { captured.headers.forEach { (k, v) -> header(k, v) } }
            .get()
            .build()
        httpClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("导出草稿包失败 (HTTP ${resp.code}): ${raw.take(200)}")
            raw
        }
    }

    suspend fun importSessionBundleJson(
        recordJson: String,
        scope: Scope? = null,
    ): SessionSnapshot = scoped(scope) { captured ->
        postJson<PlanEnvelope>(
            "${captured.baseUrl}/api/video/sessions/bundle/import",
            captured.headers,
            recordJson,
        ).snapshot()
    }

    private inline fun <reified T> getJson(url: String, headers: Map<String, String>): T {
        val req = Request.Builder()
            .url(url)
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .get()
            .build()
        httpClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful && raw.isBlank()) {
                throw IOException("HTTP ${resp.code} from $url")
            }
            return try {
                json.decodeFromString(raw)
            } catch (err: Exception) {
                if (!resp.isSuccessful) {
                    throw IOException("HTTP ${resp.code}: ${raw.take(240)}", err)
                }
                throw err
            }
        }
    }

    private inline fun <reified T> postJson(
        url: String,
        headers: Map<String, String>,
        bodyJson: String,
    ): T {
        val req = Request.Builder()
            .url(url)
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        httpClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful && raw.isBlank()) {
                throw IOException("HTTP ${resp.code} from $url")
            }
            return try {
                json.decodeFromString(raw)
            } catch (err: Exception) {
                if (!resp.isSuccessful) {
                    throw IOException("HTTP ${resp.code}: ${raw.take(240)}", err)
                }
                throw err
            }
        }
    }

    private inline fun <reified T> patchJson(
        url: String,
        headers: Map<String, String>,
        bodyJson: String,
    ): T {
        val req = Request.Builder()
            .url(url)
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .patch(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        httpClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful && raw.isBlank()) {
                throw IOException("HTTP ${resp.code} from $url")
            }
            return try {
                json.decodeFromString(raw)
            } catch (err: Exception) {
                if (!resp.isSuccessful) {
                    throw IOException("HTTP ${resp.code}: ${raw.take(240)}", err)
                }
                throw err
            }
        }
    }

    private inline fun <reified T> deleteJson(url: String, headers: Map<String, String>): T {
        val req = Request.Builder()
            .url(url)
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .delete()
            .build()
        httpClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful && raw.isBlank()) {
                throw IOException("HTTP ${resp.code} from $url")
            }
            return json.decodeFromString(raw)
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        val json: Json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
        }

        private fun defaultHttpClient(): OkHttpClient = SharedHttpClient.root.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }
}
