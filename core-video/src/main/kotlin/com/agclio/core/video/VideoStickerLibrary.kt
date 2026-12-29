package com.agclio.core.video

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

enum class StickerCategory(val id: String, val label: String) {
    FACE_COVER("face_cover", "遮脸表情"),
    NATURE("nature", "花草云朵"),
    PEOPLE("people", "帅哥美女"),
    ACCENT("accent", "情绪标记"),
}

data class StickerCatalogEntry(
    val assetId: String,
    val title: String,
    val category: StickerCategory,
    val tags: List<String>,
    val encodedPath: String,
) {
    fun candidateUrls(): List<String> = listOf(
        "https://cdn.jsdelivr.net/gh/microsoft/fluentui-emoji@${VideoStickerLibrary.FLUENT_EMOJI_COMMIT}/$encodedPath",
        "https://fastly.jsdelivr.net/gh/microsoft/fluentui-emoji@${VideoStickerLibrary.FLUENT_EMOJI_COMMIT}/$encodedPath",
        "https://raw.githubusercontent.com/microsoft/fluentui-emoji/${VideoStickerLibrary.FLUENT_EMOJI_COMMIT}/$encodedPath",
    )
}

/**
 * On-demand downloadable MIT-licensed 3D sticker catalog (Microsoft Fluent Emoji 3D).
 *
 * Zero image bytes are bundled into the APK: thumbnails and full transparent PNGs are fetched
 * lazily from multi-CDN mirrors and cached permanently in `filesDir/video-stickers/`.
 * Matches Rust `sticker_catalog.rs` 1-to-1 so Agent-placed `sticker_*` overlays auto-download
 * seamlessly before preview or hardware export.
 */
object VideoStickerLibrary {

    const val FLUENT_EMOJI_COMMIT: String = "1ffb34c752ecf5d402f04cfb4b392c77f57c54bc"
    private const val CACHE_DIR_NAME = "video-stickers"

    val CATALOG: List<StickerCatalogEntry> = listOf(
        // 遮脸表情
        StickerCatalogEntry("sticker_cool", "墨镜酷脸", StickerCategory.FACE_COVER, listOf("遮脸", "墨镜", "酷"), "assets/Smiling%20face%20with%20sunglasses/3D/smiling_face_with_sunglasses_3d.png"),
        StickerCatalogEntry("sticker_joy", "笑哭", StickerCategory.FACE_COVER, listOf("遮脸", "搞笑", "笑哭"), "assets/Face%20with%20tears%20of%20joy/3D/face_with_tears_of_joy_3d.png"),
        StickerCatalogEntry("sticker_heart_eyes", "爱心眼", StickerCategory.FACE_COVER, listOf("遮脸", "心动", "种草"), "assets/Smiling%20face%20with%20heart-eyes/3D/smiling_face_with_heart-eyes_3d.png"),
        StickerCatalogEntry("sticker_star_struck", "星星眼", StickerCategory.FACE_COVER, listOf("遮脸", "惊艳", "安利"), "assets/Star-struck/3D/star-struck_3d.png"),
        StickerCatalogEntry("sticker_cat", "萌猫头", StickerCategory.FACE_COVER, listOf("遮脸", "猫", "可爱"), "assets/Cat%20face/3D/cat_face_3d.png"),
        StickerCatalogEntry("sticker_dog", "小狗头", StickerCategory.FACE_COVER, listOf("遮脸", "狗", "可爱"), "assets/Dog%20face/3D/dog_face_3d.png"),
        StickerCatalogEntry("sticker_bear", "小熊头", StickerCategory.FACE_COVER, listOf("遮脸", "熊", "治愈"), "assets/Bear/3D/bear_3d.png"),
        StickerCatalogEntry("sticker_panda", "小熊猫", StickerCategory.FACE_COVER, listOf("遮脸", "熊猫", "萌"), "assets/Panda/3D/panda_3d.png"),
        // 花草云朵
        StickerCatalogEntry("sticker_blossom", "樱花", StickerCategory.NATURE, listOf("花", "樱花", "唯美"), "assets/Cherry%20blossom/3D/cherry_blossom_3d.png"),
        StickerCatalogEntry("sticker_sunflower", "向日葵", StickerCategory.NATURE, listOf("花", "向日葵", "阳光"), "assets/Sunflower/3D/sunflower_3d.png"),
        StickerCatalogEntry("sticker_rose", "红玫瑰", StickerCategory.NATURE, listOf("花", "玫瑰", "浪漫"), "assets/Rose/3D/rose_3d.png"),
        StickerCatalogEntry("sticker_clover", "四叶草", StickerCategory.NATURE, listOf("草", "幸运", "清新"), "assets/Four%20leaf%20clover/3D/four_leaf_clover_3d.png"),
        StickerCatalogEntry("sticker_seedling", "小嫩芽", StickerCategory.NATURE, listOf("草", "发芽", "可爱"), "assets/Seedling/3D/seedling_3d.png"),
        StickerCatalogEntry("sticker_cloud", "软萌云朵", StickerCategory.NATURE, listOf("云", "云朵", "治愈"), "assets/Cloud/3D/cloud_3d.png"),
        StickerCatalogEntry("sticker_sun", "小太阳", StickerCategory.NATURE, listOf("太阳", "晴天", "温暖"), "assets/Sun/3D/sun_3d.png"),
        StickerCatalogEntry("sticker_rainbow", "彩虹", StickerCategory.NATURE, listOf("彩虹", "天气", "氛围"), "assets/Rainbow/3D/rainbow_3d.png"),
        // 帅哥美女
        StickerCatalogEntry("sticker_man", "阳光帅哥", StickerCategory.PEOPLE, listOf("帅哥", "男生", "遮脸"), "assets/Man/Default/3D/man_3d_default.png"),
        StickerCatalogEntry("sticker_woman", "气质美女", StickerCategory.PEOPLE, listOf("美女", "女生", "遮脸"), "assets/Woman/Default/3D/woman_3d_default.png"),
        StickerCatalogEntry("sticker_prince", "皇冠帅哥", StickerCategory.PEOPLE, listOf("帅哥", "王子", "主角"), "assets/Prince/Default/3D/prince_3d_default.png"),
        StickerCatalogEntry("sticker_princess", "皇冠美女", StickerCategory.PEOPLE, listOf("美女", "公主", "主角"), "assets/Princess/Default/3D/princess_3d_default.png"),
        // 情绪标记
        StickerCatalogEntry("sticker_fire", "爆火", StickerCategory.ACCENT, listOf("火", "热门", "高能"), "assets/Fire/3D/fire_3d.png"),
        StickerCatalogEntry("sticker_sparkles", "星光", StickerCategory.ACCENT, listOf("星光", "闪亮", "高光"), "assets/Sparkles/3D/sparkles_3d.png"),
        StickerCatalogEntry("sticker_thumbs_up", "爆赞", StickerCategory.ACCENT, listOf("点赞", "推荐"), "assets/Thumbs%20up/Default/3D/thumbs_up_3d_default.png"),
        StickerCatalogEntry("sticker_heart", "红心", StickerCategory.ACCENT, listOf("爱心", "比心"), "assets/Red%20heart/3D/red_heart_3d.png"),
        StickerCatalogEntry("sticker_exclamation", "重点感叹", StickerCategory.ACCENT, listOf("重点", "避坑", "注意"), "assets/Red%20exclamation%20mark/3D/red_exclamation_mark_3d.png"),
        StickerCatalogEntry("sticker_100", "满分 100", StickerCategory.ACCENT, listOf("满分", "干货"), "assets/Hundred%20points/3D/hundred_points_3d.png"),
    )

    private val byId: Map<String, StickerCatalogEntry> = CATALOG.associateBy { it.assetId }
    private val inFlightLocks = ConcurrentHashMap<String, Any>()

    fun findById(assetId: String?): StickerCatalogEntry? = assetId?.let(byId::get)

    fun isCatalogSticker(assetId: String?): Boolean = findById(assetId) != null

    fun cacheFile(context: Context, assetId: String): File {
        val dir = File(context.applicationContext.filesDir, CACHE_DIR_NAME)
        return File(dir, "$assetId.png")
    }

    fun isDownloaded(context: Context, assetId: String): Boolean {
        val f = cacheFile(context, assetId)
        return f.isFile && f.length() > 128L
    }

    /**
     * Synchronously resolves a cached `file://` URI if [assetId] belongs to the online sticker
     * catalog and has already been downloaded.
     */
    fun resolveUriIfCatalogSticker(context: Context, assetId: String?): Uri? {
        if (assetId.isNullOrBlank() || !isCatalogSticker(assetId)) return null
        val file = cacheFile(context, assetId)
        return if (file.isFile && file.length() > 128L) Uri.fromFile(file) else null
    }

    /**
     * Downloads and caches the transparent 3D PNG for [assetId] if not already present on disk,
     * trying jsDelivr -> Fastly jsDelivr -> GitHub Raw in sequence and validating PNG headers.
     */
    suspend fun ensureDownloaded(context: Context, assetId: String): File? = withContext(Dispatchers.IO) {
        val entry = findById(assetId) ?: return@withContext null
        val target = cacheFile(context, assetId)
        if (target.isFile && target.length() > 128L) return@withContext target

        val lock = inFlightLocks.computeIfAbsent(assetId) { Any() }
        synchronized(lock) {
            if (target.isFile && target.length() > 128L) return@synchronized target
            target.parentFile?.mkdirs()
            for (url in entry.candidateUrls()) {
                val downloaded = downloadPngTo(url, target)
                if (downloaded != null) return@synchronized downloaded
            }
            null
        }
    }

    /**
     * Pre-downloads every catalog `sticker_*` referenced in [plan.overlays] so Agent-inserted
     * stickers are always materialized locally before preview or Media3 hardware export.
     */
    suspend fun ensurePlanStickersDownloaded(context: Context, plan: EditPlan) {
        val ids = plan.overlays
            .mapNotNull { it.assetId }
            .filter { isCatalogSticker(it) }
            .distinct()
        for (id in ids) {
            ensureDownloaded(context, id)
        }
    }

    private fun downloadPngTo(urlString: String, target: File): File? {
        var conn: HttpURLConnection? = null
        val tmp = File(target.parentFile, ".${target.name}.${System.nanoTime()}.tmp")
        return try {
            conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 15_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Agclio-VideoStudio/1.0")
            }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            val bytes = conn.inputStream.use { it.readBytes() }
            if (!isValidPng(bytes)) return null
            FileOutputStream(tmp).use { it.write(bytes) }
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            target
        } catch (_: Exception) {
            runCatching { tmp.delete() }
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun isValidPng(bytes: ByteArray): Boolean {
        if (bytes.size < 128) return false
        return bytes[0] == 0x89.toByte() &&
            bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() &&
            bytes[3] == 0x47.toByte()
    }
}
