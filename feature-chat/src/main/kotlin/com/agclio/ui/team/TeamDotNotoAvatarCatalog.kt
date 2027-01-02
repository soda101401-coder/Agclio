package com.agclio.ui.team

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Self-describing avatar value persisted in Dot solo/group/owner/member `avatarEmoji` fields:
 * - `""` -> default model brand logo or account glyph
 * - `"img:<id>"` -> locally cropped square JPEG saved under `filesDir/team_dot/avatars/<id>.jpg`
 * - `"noto:<cp>"` -> Google Noto static vector SVG (Apache 2.0) cached on demand
 * - `"noto_anim:<cp>"` -> Google Noto official animated WebP (CC BY 4.0) cached on demand, falling back to static SVG
 * - Any other non-blank short string -> rendered directly as symbol / Unicode emoji using app-wide Noto COLRv1 font
 */
internal sealed interface DotAvatarSpec {
    data object None : DotAvatarSpec
    data class LocalPhoto(val id: String) : DotAvatarSpec
    data class NotoStatic(val codepoint: String) : DotAvatarSpec
    data class NotoAnimated(val codepoint: String) : DotAvatarSpec
    data class SymbolText(val text: String) : DotAvatarSpec

    companion object {
        const val PREFIX_LOCAL_PHOTO = "img:"
        const val PREFIX_NOTO_STATIC = "noto:"
        const val PREFIX_NOTO_ANIM = "noto_anim:"

        fun parse(raw: String?): DotAvatarSpec {
            val clean = raw?.trim().orEmpty()
            if (clean.isEmpty()) return None
            if (clean.startsWith(PREFIX_LOCAL_PHOTO)) {
                val id = clean.removePrefix(PREFIX_LOCAL_PHOTO).filter { it.isLetterOrDigit() || it == '_' || it == '-' }
                if (id.isNotEmpty()) return LocalPhoto(id)
            }
            if (clean.startsWith(PREFIX_NOTO_ANIM)) {
                val cp = sanitizeCodepoint(clean.removePrefix(PREFIX_NOTO_ANIM))
                if (cp.isNotEmpty()) return NotoAnimated(cp)
            }
            if (clean.startsWith(PREFIX_NOTO_STATIC)) {
                val cp = sanitizeCodepoint(clean.removePrefix(PREFIX_NOTO_STATIC))
                if (cp.isNotEmpty()) return NotoStatic(cp)
            }
            return SymbolText(clean)
        }

        fun localPhotoToken(id: String): String = "$PREFIX_LOCAL_PHOTO$id"
        fun notoStaticToken(codepoint: String): String = "$PREFIX_NOTO_STATIC${sanitizeCodepoint(codepoint)}"
        fun notoAnimatedToken(codepoint: String): String = "$PREFIX_NOTO_ANIM${sanitizeCodepoint(codepoint)}"

        private fun sanitizeCodepoint(raw: String): String =
            raw.trim().lowercase().filter { it in '0'..'9' || it in 'a'..'f' || it == '_' }
    }
}

internal enum class NotoAvatarCategory(val badgeCodepoint: String) {
    SMILEYS("1f60a"),
    HANDS("1f44b"),
    ANIMALS("1f43b"),
    NATURE("1f338"),
    TOOLS("1f6e0_fe0f"),
    LIFESTYLE("2615"),
    SYMBOLS("2728"),
}

internal data class NotoAvatarEntry(
    val codepoint: String,
    val labelZh: String,
    val labelEn: String,
    val category: NotoAvatarCategory = NotoAvatarCategory.SMILEYS,
)

/**
 * On-demand Google Noto Emoji static SVG & animated WebP asset catalog + disk cache.
 * Zero media bytes are bundled into the APK; assets download lazily on first display and stay cached offline.
 * Curated entries provide instant bilingual labels, while [loadCatalogEntries] lazily merges the full
 * official Google Noto Emoji Animation manifest (`api.json`, 600+ base animated emojis) on demand.
 */
internal object TeamDotNotoAvatarCatalog {

    private const val SVG_CACHE_DIR = "noto-emoji/svg"
    private const val ANIM_CACHE_DIR = "noto-emoji/anim"
    private const val CATALOG_CACHE_FILE = "noto-emoji/catalog_v1.json"
    private const val OFFICIAL_MANIFEST_URL = "https://googlefonts.github.io/noto-emoji-animation/data/api.json"
    private const val CATALOG_TTL_MS = 7L * 24L * 60L * 60L * 1000L
    internal const val MAX_DISK_CACHE_BYTES = 20L * 1024L * 1024L
    internal const val TRIM_TARGET_BYTES = 16L * 1024L * 1024L
    private const val TRIM_CHECK_INTERVAL = 16
    private val writesSinceTrim = AtomicInteger(0)

    private val SKIN_TONE_MODIFIERS = setOf("1f3fb", "1f3fc", "1f3fd", "1f3fe", "1f3ff")
    private val HAND_KEYWORDS = listOf(
        "hand", "finger", "thumb", "fist", "palm", "clap", "wave", "muscle", "arm", "leg", "foot",
        "victory", "vulcan", "metal", "ok", "pointing", "point-", "writing", "selfie", "nail",
        "handshake", "pinch", "call-me", "love-you-gesture", "raised-", "raising-", "folded-",
    )

    // Every codepoint below is verified present in Google Noto Emoji Animation (`api.json`).
    val ENTRIES: List<NotoAvatarEntry> = listOf(
        // Smileys & Expressions
        NotoAvatarEntry("1f916", "机器人", "Robot", NotoAvatarCategory.SMILEYS),
        NotoAvatarEntry("1f60e", "墨镜", "Cool", NotoAvatarCategory.SMILEYS),
        NotoAvatarEntry("1f47d", "外星人", "Alien", NotoAvatarCategory.SMILEYS),
        NotoAvatarEntry("1f47b", "幽灵", "Ghost", NotoAvatarCategory.SMILEYS),
        NotoAvatarEntry("1f60a", "微笑", "Smile", NotoAvatarCategory.SMILEYS),
        NotoAvatarEntry("1f929", "星星眼", "Star", NotoAvatarCategory.SMILEYS),
        NotoAvatarEntry("1f973", "派对", "Party", NotoAvatarCategory.SMILEYS),
        NotoAvatarEntry("1f9d0", "思考", "Monocle", NotoAvatarCategory.SMILEYS),
        NotoAvatarEntry("1f914", "琢磨", "Thinking", NotoAvatarCategory.SMILEYS),
        NotoAvatarEntry("1f604", "大笑", "Grin", NotoAvatarCategory.SMILEYS),
        NotoAvatarEntry("1f602", "笑哭", "Joy", NotoAvatarCategory.SMILEYS),
        NotoAvatarEntry("1f970", "开心", "Heart Face", NotoAvatarCategory.SMILEYS),
        NotoAvatarEntry("1f979", "感动", "Touched", NotoAvatarCategory.SMILEYS),
        NotoAvatarEntry("1f913", "学霸", "Nerd", NotoAvatarCategory.SMILEYS),
        NotoAvatarEntry("1fae1", "敬礼", "Salute", NotoAvatarCategory.SMILEYS),
        NotoAvatarEntry("1fae0", "融化", "Melting", NotoAvatarCategory.SMILEYS),
        NotoAvatarEntry("1f92f", "脑洞", "Mind Blown", NotoAvatarCategory.SMILEYS),
        NotoAvatarEntry("1f634", "睡觉", "Sleep", NotoAvatarCategory.SMILEYS),
        NotoAvatarEntry("1f608", "小恶魔", "Imp", NotoAvatarCategory.SMILEYS),
        NotoAvatarEntry("1f47e", "像素怪", "Arcade", NotoAvatarCategory.SMILEYS),
        NotoAvatarEntry("1f63a", "笑猫", "Smiley Cat", NotoAvatarCategory.SMILEYS),
        NotoAvatarEntry("1f648", "捂眼猴", "See No Evil", NotoAvatarCategory.SMILEYS),
        NotoAvatarEntry("1f440", "暗中观察", "Eyes", NotoAvatarCategory.SMILEYS),
        NotoAvatarEntry("1f9e0", "大脑", "Brain", NotoAvatarCategory.SMILEYS),

        // Hands & Gestures
        NotoAvatarEntry("1f44b", "挥手", "Wave", NotoAvatarCategory.HANDS),
        NotoAvatarEntry("1f44d", "点赞", "Thumbs Up", NotoAvatarCategory.HANDS),
        NotoAvatarEntry("1f44c", "没问题", "OK", NotoAvatarCategory.HANDS),
        NotoAvatarEntry("270c_fe0f", "耶", "Victory", NotoAvatarCategory.HANDS),
        NotoAvatarEntry("1f91e", "好运", "Crossed", NotoAvatarCategory.HANDS),
        NotoAvatarEntry("1f44f", "鼓掌", "Clap", NotoAvatarCategory.HANDS),
        NotoAvatarEntry("1f64c", "欢呼", "Celebrate", NotoAvatarCategory.HANDS),
        NotoAvatarEntry("1f91d", "握手", "Handshake", NotoAvatarCategory.HANDS),
        NotoAvatarEntry("1f64f", "拜托", "Please", NotoAvatarCategory.HANDS),
        NotoAvatarEntry("1f4aa", "加油", "Muscle", NotoAvatarCategory.HANDS),
        NotoAvatarEntry("1f9be", "机械臂", "Bionic Arm", NotoAvatarCategory.HANDS),
        NotoAvatarEntry("270d_fe0f", "书写", "Writing", NotoAvatarCategory.HANDS),
        NotoAvatarEntry("270b", "稍等", "Raised Hand", NotoAvatarCategory.HANDS),
        NotoAvatarEntry("270a", "握拳", "Fist", NotoAvatarCategory.HANDS),
        NotoAvatarEntry("1f919", "联系", "Call Me", NotoAvatarCategory.HANDS),
        NotoAvatarEntry("1faf0", "比心", "Finger Heart", NotoAvatarCategory.HANDS),
        NotoAvatarEntry("1faf6", "双手比心", "Heart Hands", NotoAvatarCategory.HANDS),
        NotoAvatarEntry("1f918", "摇滚", "Rock On", NotoAvatarCategory.HANDS),
        NotoAvatarEntry("1f596", "瓦肯礼", "Vulcan", NotoAvatarCategory.HANDS),
        NotoAvatarEntry("1f933", "手机", "Selfie", NotoAvatarCategory.HANDS),

        // Animals
        NotoAvatarEntry("1f43b", "小熊", "Bear", NotoAvatarCategory.ANIMALS),
        NotoAvatarEntry("1f98a", "狐狸", "Fox", NotoAvatarCategory.ANIMALS),
        NotoAvatarEntry("1f43c", "熊猫", "Panda", NotoAvatarCategory.ANIMALS),
        NotoAvatarEntry("1f984", "独角兽", "Unicorn", NotoAvatarCategory.ANIMALS),
        NotoAvatarEntry("1f989", "猫头鹰", "Owl", NotoAvatarCategory.ANIMALS),
        NotoAvatarEntry("1f419", "章鱼", "Octopus", NotoAvatarCategory.ANIMALS),
        NotoAvatarEntry("1f415", "小狗", "Dog", NotoAvatarCategory.ANIMALS),
        NotoAvatarEntry("1f407", "兔子", "Rabbit", NotoAvatarCategory.ANIMALS),
        NotoAvatarEntry("1f405", "老虎", "Tiger", NotoAvatarCategory.ANIMALS),
        NotoAvatarEntry("1f981", "狮子", "Lion", NotoAvatarCategory.ANIMALS),
        NotoAvatarEntry("1f438", "青蛙", "Frog", NotoAvatarCategory.ANIMALS),
        NotoAvatarEntry("1f427", "企鹅", "Penguin", NotoAvatarCategory.ANIMALS),
        NotoAvatarEntry("1f98b", "蝴蝶", "Butterfly", NotoAvatarCategory.ANIMALS),
        NotoAvatarEntry("1f41d", "蜜蜂", "Bee", NotoAvatarCategory.ANIMALS),
        NotoAvatarEntry("1f433", "鲸鱼", "Whale", NotoAvatarCategory.ANIMALS),
        NotoAvatarEntry("1f42c", "海豚", "Dolphin", NotoAvatarCategory.ANIMALS),
        NotoAvatarEntry("1f996", "恐龙", "T-Rex", NotoAvatarCategory.ANIMALS),
        NotoAvatarEntry("1f409", "神龙", "Dragon", NotoAvatarCategory.ANIMALS),
        NotoAvatarEntry("1f985", "雄鹰", "Eagle", NotoAvatarCategory.ANIMALS),
        NotoAvatarEntry("1f426_200d_1f525", "凤凰", "Phoenix", NotoAvatarCategory.ANIMALS),

        // Nature & Plants
        NotoAvatarEntry("1f331", "嫩芽", "Sprout", NotoAvatarCategory.NATURE),
        NotoAvatarEntry("1f33f", "草叶", "Herb", NotoAvatarCategory.NATURE),
        NotoAvatarEntry("1f340", "四叶草", "Clover", NotoAvatarCategory.NATURE),
        NotoAvatarEntry("1f335", "仙人掌", "Cactus", NotoAvatarCategory.NATURE),
        NotoAvatarEntry("1f332", "常青树", "Evergreen", NotoAvatarCategory.NATURE),
        NotoAvatarEntry("1f338", "樱花", "Blossom", NotoAvatarCategory.NATURE),
        NotoAvatarEntry("1f339", "玫瑰", "Rose", NotoAvatarCategory.NATURE),
        NotoAvatarEntry("1f337", "郁金香", "Tulip", NotoAvatarCategory.NATURE),
        NotoAvatarEntry("1fab7", "莲花", "Lotus", NotoAvatarCategory.NATURE),
        NotoAvatarEntry("1f341", "枫叶", "Maple Leaf", NotoAvatarCategory.NATURE),
        NotoAvatarEntry("1f344", "蘑菇", "Mushroom", NotoAvatarCategory.NATURE),
        NotoAvatarEntry("1f308", "彩虹", "Rainbow", NotoAvatarCategory.NATURE),
        NotoAvatarEntry("1f30a", "海浪", "Ocean", NotoAvatarCategory.NATURE),
        NotoAvatarEntry("2744_fe0f", "雪花", "Snowflake", NotoAvatarCategory.NATURE),
        NotoAvatarEntry("2601_fe0f", "白云", "Cloud", NotoAvatarCategory.NATURE),
        NotoAvatarEntry("1f31e", "太阳", "Sun", NotoAvatarCategory.NATURE),
        NotoAvatarEntry("1f31d", "满月", "Full Moon", NotoAvatarCategory.NATURE),
        NotoAvatarEntry("1fa90", "土星", "Planet", NotoAvatarCategory.NATURE),
        NotoAvatarEntry("1f30c", "银河", "Milky Way", NotoAvatarCategory.NATURE),
        NotoAvatarEntry("2604_fe0f", "彗星", "Comet", NotoAvatarCategory.NATURE),

        // Tools & Work
        NotoAvatarEntry("1f30f", "地球", "Globe", NotoAvatarCategory.TOOLS),
        NotoAvatarEntry("1f4e6", "打包", "Package", NotoAvatarCategory.TOOLS),
        NotoAvatarEntry("2699_fe0f", "齿轮", "Gear", NotoAvatarCategory.TOOLS),
        NotoAvatarEntry("1f6e0_fe0f", "工具", "Tools", NotoAvatarCategory.TOOLS),
        NotoAvatarEntry("1f50e", "搜索", "Search", NotoAvatarCategory.TOOLS),
        NotoAvatarEntry("1f4bb", "电脑", "Laptop", NotoAvatarCategory.TOOLS),
        NotoAvatarEntry("1f3ac", "场记板", "Clapper", NotoAvatarCategory.TOOLS),
        NotoAvatarEntry("1f4da", "书架", "Books", NotoAvatarCategory.TOOLS),
        NotoAvatarEntry("270f_fe0f", "铅笔", "Pencil", NotoAvatarCategory.TOOLS),
        NotoAvatarEntry("1f4ca", "图表", "Chart", NotoAvatarCategory.TOOLS),
        NotoAvatarEntry("1f4c8", "上升", "Trending", NotoAvatarCategory.TOOLS),
        NotoAvatarEntry("1f4f7", "相机", "Camera", NotoAvatarCategory.TOOLS),
        NotoAvatarEntry("23f0", "闹钟", "Alarm", NotoAvatarCategory.TOOLS),
        NotoAvatarEntry("23f3", "沙漏", "Hourglass", NotoAvatarCategory.TOOLS),
        NotoAvatarEntry("1f680", "火箭", "Rocket", NotoAvatarCategory.TOOLS),
        NotoAvatarEntry("1f4a1", "灵感", "Light Bulb", NotoAvatarCategory.TOOLS),
        NotoAvatarEntry("1f514", "铃铛", "Bell", NotoAvatarCategory.TOOLS),
        NotoAvatarEntry("1f512", "安全锁", "Locked", NotoAvatarCategory.TOOLS),
        NotoAvatarEntry("1f52e", "水晶球", "Crystal", NotoAvatarCategory.TOOLS),
        NotoAvatarEntry("1f6d1", "停止", "Stop", NotoAvatarCategory.TOOLS),

        // Food, Travel & Lifestyle
        NotoAvatarEntry("2615", "咖啡", "Coffee", NotoAvatarCategory.LIFESTYLE),
        NotoAvatarEntry("1f375", "热茶", "Tea", NotoAvatarCategory.LIFESTYLE),
        NotoAvatarEntry("1f9cb", "奶茶", "Bubble Tea", NotoAvatarCategory.LIFESTYLE),
        NotoAvatarEntry("1f355", "披萨", "Pizza", NotoAvatarCategory.LIFESTYLE),
        NotoAvatarEntry("1f354", "汉堡", "Burger", NotoAvatarCategory.LIFESTYLE),
        NotoAvatarEntry("1f35c", "拉面", "Ramen", NotoAvatarCategory.LIFESTYLE),
        NotoAvatarEntry("1f353", "草莓", "Strawberry", NotoAvatarCategory.LIFESTYLE),
        NotoAvatarEntry("1f349", "西瓜", "Watermelon", NotoAvatarCategory.LIFESTYLE),
        NotoAvatarEntry("1f951", "牛油果", "Avocado", NotoAvatarCategory.LIFESTYLE),
        NotoAvatarEntry("1f373", "煎蛋", "Cooking", NotoAvatarCategory.LIFESTYLE),
        NotoAvatarEntry("1f382", "蛋糕", "Cake", NotoAvatarCategory.LIFESTYLE),
        NotoAvatarEntry("1f381", "礼物", "Gift", NotoAvatarCategory.LIFESTYLE),
        NotoAvatarEntry("1f389", "礼花", "Party Popper", NotoAvatarCategory.LIFESTYLE),
        NotoAvatarEntry("1f3c6", "奖杯", "Trophy", NotoAvatarCategory.LIFESTYLE),
        NotoAvatarEntry("1f3af", "靶心", "Target", NotoAvatarCategory.LIFESTYLE),
        NotoAvatarEntry("1f3b8", "吉他", "Guitar", NotoAvatarCategory.LIFESTYLE),
        NotoAvatarEntry("26bd", "足球", "Soccer", NotoAvatarCategory.LIFESTYLE),
        NotoAvatarEntry("1fa84", "魔法棒", "Wand", NotoAvatarCategory.LIFESTYLE),
        NotoAvatarEntry("1f3e0", "小屋", "House", NotoAvatarCategory.LIFESTYLE),
        NotoAvatarEntry("1f6f8", "飞碟", "UFO", NotoAvatarCategory.LIFESTYLE),

        // Symbols & Hearts
        NotoAvatarEntry("2728", "星光", "Sparkles", NotoAvatarCategory.SYMBOLS),
        NotoAvatarEntry("1f525", "火焰", "Fire", NotoAvatarCategory.SYMBOLS),
        NotoAvatarEntry("26a1", "闪电", "Zap", NotoAvatarCategory.SYMBOLS),
        NotoAvatarEntry("1f31f", "闪星", "Glow Star", NotoAvatarCategory.SYMBOLS),
        NotoAvatarEntry("1f48e", "宝石", "Gem", NotoAvatarCategory.SYMBOLS),
        NotoAvatarEntry("1f451", "皇冠", "Crown", NotoAvatarCategory.SYMBOLS),
        NotoAvatarEntry("2764_fe0f", "红心", "Red Heart", NotoAvatarCategory.SYMBOLS),
        NotoAvatarEntry("1f9e1", "橙心", "Orange Heart", NotoAvatarCategory.SYMBOLS),
        NotoAvatarEntry("1f49b", "黄心", "Yellow Heart", NotoAvatarCategory.SYMBOLS),
        NotoAvatarEntry("1f49a", "绿心", "Green Heart", NotoAvatarCategory.SYMBOLS),
        NotoAvatarEntry("1f499", "蓝心", "Blue Heart", NotoAvatarCategory.SYMBOLS),
        NotoAvatarEntry("1f49c", "紫心", "Purple Heart", NotoAvatarCategory.SYMBOLS),
        NotoAvatarEntry("1fa77", "粉心", "Pink Heart", NotoAvatarCategory.SYMBOLS),
        NotoAvatarEntry("1f5a4", "黑心", "Black Heart", NotoAvatarCategory.SYMBOLS),
        NotoAvatarEntry("1f496", "闪心", "Sparkle Heart", NotoAvatarCategory.SYMBOLS),
        NotoAvatarEntry("2705", "完成", "Check", NotoAvatarCategory.SYMBOLS),
        NotoAvatarEntry("26a0_fe0f", "警告", "Warning", NotoAvatarCategory.SYMBOLS),
        NotoAvatarEntry("1f3b6", "音符", "Music", NotoAvatarCategory.SYMBOLS),
        NotoAvatarEntry("1f4af", "满分", "100", NotoAvatarCategory.SYMBOLS),
        NotoAvatarEntry("267e_fe0f", "无限", "Infinity", NotoAvatarCategory.SYMBOLS),
    )

    private val inFlightLocks = ConcurrentHashMap<String, Any>()
    private val failedDownloads = ConcurrentHashMap<String, Long>()
    private const val RETRY_MS = 60_000L
    private const val MAX_DOWNLOAD_BYTES = 16 * 1024 * 1024

    private data class MergedCatalog(val entries: List<NotoAvatarEntry>, val validFrom: Long, val expiresAt: Long)
    @Volatile
    private var mergedCatalogCache: MergedCatalog? = null

    private val curatedCodepoints by lazy { ENTRIES.associateBy { normalizeKey(it.codepoint) } }

    fun svgCacheFile(context: Context, codepoint: String): File =
        cacheFile(context, SVG_CACHE_DIR, normalizeKey(codepoint), "svg")

    fun animCacheFile(context: Context, codepoint: String): File =
        cacheFile(context, ANIM_CACHE_DIR, normalizeKey(codepoint), "webp")

    private fun cacheFile(context: Context, dir: String, codepoint: String, extension: String): File =
        File(File(context.applicationContext.filesDir, dir), "u_$codepoint.$extension")

    private fun existingAsset(context: Context, codepoint: String, animated: Boolean): File? {
        val variants = listOfNotNull(normalizeKey(codepoint), codepoint,
            curatedCodepoints[normalizeKey(codepoint)]?.codepoint).distinct()
        return variants.asSequence().map { cp ->
            if (animated) cacheFile(context, ANIM_CACHE_DIR, cp, "webp")
            else cacheFile(context, SVG_CACHE_DIR, cp, "svg")
        }.firstOrNull { if (animated) isValidWebp(it) else isValidSvg(it) }
    }

    suspend fun cacheSizeBytes(context: Context): Long = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        listOf(
            File(appContext.filesDir, SVG_CACHE_DIR),
            File(appContext.filesDir, ANIM_CACHE_DIR),
        ).sumOf { dir ->
            dir.listFiles()?.asSequence()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
        }
    }

    suspend fun clearAssetCache(context: Context): Long = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        var freed = 0L
        listOf(
            File(appContext.filesDir, SVG_CACHE_DIR),
            File(appContext.filesDir, ANIM_CACHE_DIR),
        ).forEach { dir ->
            dir.listFiles()?.forEach { file ->
                if (file.isFile) {
                    val len = file.length()
                    if (file.delete()) freed += len
                }
            }
        }
        freed
    }

    private fun trimCacheIfNeeded(notoRootDir: File?) {
        if (notoRootDir == null || !notoRootDir.isDirectory) return
        trimDiskCacheFiles(
            dirs = listOf(File(notoRootDir, "svg"), File(notoRootDir, "anim")),
            maxBytes = MAX_DISK_CACHE_BYTES,
            targetBytes = TRIM_TARGET_BYTES,
        )
    }

    internal fun trimDiskCacheFiles(
        dirs: List<File>,
        maxBytes: Long = MAX_DISK_CACHE_BYTES,
        targetBytes: Long = TRIM_TARGET_BYTES,
    ): Long {
        val files = dirs.flatMap { dir ->
            dir.listFiles()?.filter { it.isFile }.orEmpty()
        }
        var total = files.sumOf { it.length() }
        if (total <= maxBytes) return 0L
        var freed = 0L
        val sortedOldest = files.sortedBy { it.lastModified() }
        for (file in sortedOldest) {
            if (total <= targetBytes) break
            val len = file.length()
            if (file.delete()) {
                total -= len
                freed += len
            }
        }
        return freed
    }

    fun cachedFileIfReady(context: Context, codepoint: String, animated: Boolean): File? {
        if (!validCodepoint(codepoint)) return null
        return (if (animated) existingAsset(context, codepoint, animated = true) else null)
            ?: existingAsset(context, codepoint, animated = false)
    }

    /** Render the last valid catalog before attempting a refresh, including offline. */
    suspend fun cachedCatalogEntries(context: Context): List<NotoAvatarEntry>? = withContext(Dispatchers.IO) {
        mergedCatalogCache?.entries ?: readCatalog(File(context.applicationContext.filesDir, CATALOG_CACHE_FILE))
    }

    /** Fresh official records refresh after one week even in the same app process. */
    suspend fun loadCatalogEntries(context: Context): List<NotoAvatarEntry> = withContext(Dispatchers.IO) {
        val cacheFile = File(context.applicationContext.filesDir, CATALOG_CACHE_FILE)
        synchronized(inFlightLocks.computeIfAbsent("official_manifest") { Any() }) {
            val now = System.currentTimeMillis()
            mergedCatalogCache?.takeIf { now >= it.validFrom && now < it.expiresAt }?.let { return@synchronized it.entries }
            val saved = readCatalog(cacheFile)
            if (saved != null && isCatalogFresh(cacheFile.lastModified(), now)) {
                mergedCatalogCache = MergedCatalog(saved, cacheFile.lastModified(), cacheFile.lastModified() + CATALOG_TTL_MS)
                return@synchronized saved
            }
            val fetched = downloadBytes(OFFICIAL_MANIFEST_URL)
            val merged = fetched?.toString(Charsets.UTF_8)?.let(::mergeWithOfficialManifest)
            if (fetched != null && merged != null) {
                writeCachedFile(cacheFile, fetched)
                mergedCatalogCache = MergedCatalog(merged, now, now + CATALOG_TTL_MS)
                return@synchronized merged
            }
            // Invalid/truncated network data never replaces a prior valid catalog.
            // Retry on a later visit, not for every recomposition or forever stale.
            (saved ?: ENTRIES).also { mergedCatalogCache = MergedCatalog(it, now, now + RETRY_MS) }
        }
    }

    internal fun isCatalogFresh(modified: Long, now: Long): Boolean =
        modified > 0 && now >= modified && now - modified < CATALOG_TTL_MS

    private fun readCatalog(file: File): List<NotoAvatarEntry>? = runCatching {
        if (!file.isFile || file.length() > MAX_DOWNLOAD_BYTES) null
        else mergeWithOfficialManifest(file.readText(Charsets.UTF_8))
    }.getOrNull()

    private fun writeCachedFile(target: File, bytes: ByteArray): Boolean = runCatching {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, ".${target.name}.${System.nanoTime()}.tmp")
        try {
            FileOutputStream(tmp).use { it.write(bytes) }
            val source = tmp.toPath()
            val destination = target.toPath()
            try {
                java.nio.file.Files.move(source, destination, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                java.nio.file.Files.move(source, destination, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }
            true
        } finally {
            tmp.delete()
        }
    }.getOrDefault(false)

    internal fun mergeWithOfficialManifest(rawJson: String): List<NotoAvatarEntry>? = runCatching {
        val root = JSONObject(rawJson)
        val icons = root.optJSONArray("icons")?.takeIf { it.length() > 0 } ?: return null
        val curatedByKey = ENTRIES.associateBy { normalizeKey(it.codepoint) }
        val result = ArrayList<NotoAvatarEntry>(ENTRIES.size + icons.length())
        result.addAll(curatedByKey.values)
        val seen = HashSet<String>(curatedByKey.keys)
        var validIcons = 0
        for (i in 0 until icons.length()) {
            val obj = icons.optJSONObject(i) ?: continue
            val cp = obj.optString("codepoint").trim().lowercase()
            if (!validCodepoint(cp)) continue
            validIcons++
            val parts = cp.split('_')
            if (parts.any { it in SKIN_TONE_MODIFIERS }) continue
            val key = normalizeKey(cp)
            if (!seen.add(key)) continue
            val tags = obj.optJSONArray("tags")
            val rawTag = if (tags != null && tags.length() > 0) {
                tags.optString(0).trim(':').replace('-', ' ').replace('_', ' ')
            } else {
                cp
            }
            val labelEn = rawTag.split(' ')
                .filter { it.isNotBlank() }
                .joinToString(" ") { w ->
                    w.replaceFirstChar { ch -> if (ch.isLowerCase()) ch.titlecase(Locale.US) else ch.toString() }
                }
                .ifBlank { cp }
            val cats = obj.optJSONArray("categories")
            val officialCat = if (cats != null && cats.length() > 0) cats.optString(0) else ""
            val category = mapOfficialCategory(officialCat, rawTag.lowercase(Locale.US))
            result.add(
                NotoAvatarEntry(
                    codepoint = cp,
                    labelZh = labelEn,
                    labelEn = labelEn,
                    category = category,
                )
            )
        }
        result.takeIf { validIcons > 0 }
    }.getOrNull()

    private fun mapOfficialCategory(officialCategory: String, tagLower: String): NotoAvatarCategory =
        when (officialCategory) {
            "Smileys and emotions" -> when {
                HAND_KEYWORDS.any { keyword -> keyword in tagLower.split(' ') || (keyword.length >= 4 && tagLower.contains(keyword)) } -> NotoAvatarCategory.HANDS
                tagLower.contains("heart") || tagLower.contains("sparkle") || tagLower.contains("fire") ->
                    NotoAvatarCategory.SYMBOLS
                else -> NotoAvatarCategory.SMILEYS
            }
            "People" -> NotoAvatarCategory.HANDS
            "Animals and nature" -> when {
                tagLower.contains("flower") || tagLower.contains("blossom") || tagLower.contains("leaf") ||
                    tagLower.contains("leaves") || tagLower.contains("tree") || tagLower.contains("plant") ||
                    tagLower.contains("herb") || tagLower.contains("cactus") || tagLower.contains("rose") ||
                    tagLower.contains("tulip") || tagLower.contains("lotus") || tagLower.contains("mushroom") ||
                    tagLower.contains("sun") || tagLower.contains("moon") || tagLower.contains("cloud") ||
                    tagLower.contains("rain") || tagLower.contains("snow") || tagLower.contains("wind") ||
                    tagLower.contains("ocean") || tagLower.contains("volcano") || tagLower.contains("planet") ||
                    tagLower.contains("comet") || tagLower.contains("globe") || tagLower.contains("milky") ->
                    NotoAvatarCategory.NATURE
                else -> NotoAvatarCategory.ANIMALS
            }
            "Objects" -> NotoAvatarCategory.TOOLS
            "Food and drink", "Travel and places", "Activities and events" -> NotoAvatarCategory.LIFESTYLE
            "Symbols", "Flags" -> NotoAvatarCategory.SYMBOLS
            else -> NotoAvatarCategory.SMILEYS
        }

    internal fun normalizeKey(codepoint: String): String =
        codepoint.lowercase().split('_').filter { it != "fe0f" }.joinToString("_")

    private fun validCodepoint(codepoint: String): Boolean =
        codepoint.isNotBlank() && codepoint.length <= 96 && codepoint.split('_').all { part ->
            part.isNotEmpty() && part.length <= 6 && part.all { it in '0'..'9' || it in 'a'..'f' } &&
                part.toIntOrNull(16)?.let { Character.isValidCodePoint(it) && it !in 0xd800..0xdfff } == true
        }

    internal fun matchesAvatarToken(value: String, token: String): Boolean {
        val left = DotAvatarSpec.parse(value)
        val right = DotAvatarSpec.parse(token)
        return when {
            left is DotAvatarSpec.NotoStatic && right is DotAvatarSpec.NotoStatic -> normalizeKey(left.codepoint) == normalizeKey(right.codepoint)
            left is DotAvatarSpec.NotoAnimated && right is DotAvatarSpec.NotoAnimated -> normalizeKey(left.codepoint) == normalizeKey(right.codepoint)
            else -> value == token
        }
    }

    /**
     * Converts a Noto hex codepoint (e.g. `1f916`) to its Unicode string for immediate fallback
     * rendering with the app-wide Noto COLRv1 font while the SVG/WebP asset downloads.
     */
    fun codepointToUnicode(codepoint: String): String = runCatching {
        val sb = StringBuilder()
        codepoint.split('_').forEach { hex ->
            val cp = hex.toInt(16)
            sb.append(Character.toChars(cp))
        }
        sb.toString()
    }.getOrDefault("")

    /** Converts a Unicode emoji string (e.g. "❤️" or "❤️‍🔥") into a lowercase underscore-delimited hex codepoint key. */
    fun unicodeToCodepoint(emoji: String): String {
        val trimmed = emoji.trim()
        if (trimmed.isEmpty()) return ""
        val parts = ArrayList<String>(4)
        var index = 0
        while (index < trimmed.length) {
            val cp = trimmed.codePointAt(index)
            parts.add(Integer.toHexString(cp).lowercase(Locale.ROOT))
            index += Character.charCount(cp)
        }
        return parts.joinToString("_")
    }

    suspend fun ensureAsset(
        context: Context,
        codepoint: String,
        animated: Boolean,
    ): File? = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        if (!validCodepoint(codepoint)) return@withContext null
        if (animated) {
            existingAsset(appContext, codepoint, animated = true)?.let { return@withContext it }
            val animTarget = animCacheFile(appContext, codepoint)
            val downloadedAnim = downloadWithLock("anim:${normalizeKey(codepoint)}", animTarget, ::isValidWebp, ::isCompleteWebpBytes) {
                val stripped = normalizeKey(codepoint)
                buildList {
                    add("https://fonts.gstatic.com/s/e/notoemoji/latest/$codepoint/512.webp")
                    curatedCodepoints[stripped]?.codepoint?.takeIf { it != codepoint && it != stripped }?.let {
                        add("https://fonts.gstatic.com/s/e/notoemoji/latest/$it/512.webp")
                    }
                    if (stripped != codepoint) {
                        add("https://fonts.gstatic.com/s/e/notoemoji/latest/$stripped/512.webp")
                    }
                }
            }
            if (downloadedAnim != null) return@withContext downloadedAnim
        }
        existingAsset(appContext, codepoint, animated = false)?.let { return@withContext it }
        val svgTarget = svgCacheFile(appContext, codepoint)
        val svgCodepoint = normalizeKey(codepoint)
        downloadWithLock("svg:$svgCodepoint", svgTarget, ::isValidSvg, ::isValidSvgBytes) {
            listOf(
                "https://cdn.jsdelivr.net/gh/googlefonts/noto-emoji@main/2D/svg/emoji_u$svgCodepoint.svg",
                "https://fastly.jsdelivr.net/gh/googlefonts/noto-emoji@main/2D/svg/emoji_u$svgCodepoint.svg",
                "https://raw.githubusercontent.com/googlefonts/noto-emoji/main/2D/svg/emoji_u$svgCodepoint.svg",
            )
        }
    }

    private fun downloadWithLock(
        lockKey: String,
        target: File,
        cachedValidator: (File) -> Boolean,
        validator: (ByteArray) -> Boolean,
        urlsProvider: () -> List<String>,
    ): File? {
        val lock = inFlightLocks.computeIfAbsent(lockKey) { Any() }
        return try {
            synchronized(lock) {
                if (cachedValidator(target)) return@synchronized target
                val now = System.currentTimeMillis()
                if (failedDownloads[lockKey]?.let { now < it } == true) return@synchronized null
                target.parentFile?.mkdirs()
                for (url in urlsProvider()) {
                    val fetched = downloadBytes(url) ?: continue
                    if (!validator(fetched)) continue
                    if (writeCachedFile(target, fetched)) {
                        failedDownloads.remove(lockKey)
                        if (writesSinceTrim.incrementAndGet() >= TRIM_CHECK_INTERVAL) {
                            writesSinceTrim.set(0)
                            trimCacheIfNeeded(target.parentFile?.parentFile)
                        }
                        return@synchronized target
                    }
                }
                if (failedDownloads.size >= 64) {
                    failedDownloads.entries.removeIf { it.value <= now }
                }
                failedDownloads[lockKey] = now + RETRY_MS
                null
            }
        } finally {
            inFlightLocks.remove(lockKey, lock)
        }
    }

    private fun downloadBytes(urlString: String): ByteArray? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8_000
                readTimeout = 14_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Agclio-NotoAvatar/1.0")
            }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            conn.inputStream.use { input ->
                val bytes = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (bytes.size() + count > MAX_DOWNLOAD_BYTES) return null
                    bytes.write(buffer, 0, count)
                }
                bytes.toByteArray()
            }
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun fileHeader(file: File): ByteArray? = runCatching {
        if (!file.isFile || file.length() < 64L) null
        else file.inputStream().use { it.readNBytes(256) }
    }.getOrNull()

    private fun isValidSvg(file: File): Boolean = fileHeader(file)?.let(::isValidSvgBytes) == true
    private fun isValidWebp(file: File): Boolean =
        fileHeader(file)?.let { isValidWebpBytes(it) && webpFileSize(it) == file.length() } == true

    private fun webpFileSize(header: ByteArray): Long =
        if (header.size < 12) -1 else 8L + (0..3).sumOf { offset ->
            (header[4 + offset].toLong() and 255L) shl (offset * 8)
        }

    internal fun isCompleteWebpBytes(bytes: ByteArray): Boolean =
        isValidWebpBytes(bytes) && webpFileSize(bytes) == bytes.size.toLong()

    private fun isValidSvgBytes(bytes: ByteArray): Boolean {
        if (bytes.size < 64) return false
        val head = bytes.copyOfRange(0, min(bytes.size, 256)).toString(Charsets.UTF_8)
        return head.contains("<svg", ignoreCase = true)
    }

    private fun isValidWebpBytes(bytes: ByteArray): Boolean {
        if (bytes.size < 16) return false
        return bytes[0] == 'R'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() &&
            bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() &&
            bytes[11] == 'P'.code.toByte()
    }
}

/**
 * Local photo decoder, interactive square cropper, and durable file storage for Dot avatars.
 */
internal object TeamDotAvatarStorage {

    private const val AVATARS_DIR = "team_dot/avatars"
    private const val MAX_PREVIEW_DIM = 1024
    private const val OUTPUT_AVATAR_DIM = 512

    fun avatarFile(context: Context, photoId: String): File =
        File(File(context.applicationContext.filesDir, AVATARS_DIR), "$photoId.jpg")

    /**
     * Decodes a user-selected gallery [uri] with automatic EXIF orientation and bounded memory
     * suitable for the interactive circular avatar cropper.
     */
    suspend fun decodeForCrop(context: Context, uri: Uri): Bitmap? = withContext(Dispatchers.IO) {
        runCatching {
            val source = ImageDecoder.createSource(context.contentResolver, uri)
            ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val w = info.size.width
                val h = info.size.height
                val longest = max(w, h)
                if (longest > MAX_PREVIEW_DIM) {
                    val scale = MAX_PREVIEW_DIM.toFloat() / longest.toFloat()
                    decoder.setTargetSize(
                        (w * scale).roundToInt().coerceAtLeast(1),
                        (h * scale).roundToInt().coerceAtLeast(1),
                    )
                }
            }
        }.getOrNull()
    }

    /**
     * Crops [source] using normalized crop viewport parameters ([scale] >= 1f, [offsetXFraction] and
     * [offsetYFraction] relative to the square crop viewport size), writes a 512x512 JPEG to
     * `filesDir/team_dot/avatars/<id>.jpg`, and returns the `"img:<id>"` avatar token.
     */
    suspend fun saveCroppedAvatar(
        context: Context,
        source: Bitmap,
        scale: Float,
        offsetXFraction: Float,
        offsetYFraction: Float,
    ): String? = withContext(Dispatchers.IO) {
        runCatching {
            val out = Bitmap.createBitmap(OUTPUT_AVATAR_DIM, OUTPUT_AVATAR_DIM, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            val minSide = min(source.width, source.height).coerceAtLeast(1).toFloat()
            val baseScale = OUTPUT_AVATAR_DIM.toFloat() / minSide
            val totalScale = baseScale * scale.coerceIn(1f, 4f)
            val matrix = Matrix().apply {
                postTranslate(-source.width / 2f, -source.height / 2f)
                postScale(totalScale, totalScale)
                postTranslate(
                    OUTPUT_AVATAR_DIM / 2f + offsetXFraction * OUTPUT_AVATAR_DIM,
                    OUTPUT_AVATAR_DIM / 2f + offsetYFraction * OUTPUT_AVATAR_DIM,
                )
            }
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(source, matrix, paint)

            val photoId = UUID.randomUUID().toString().replace("-", "").take(12)
            val target = avatarFile(context, photoId)
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, ".${target.name}.${System.nanoTime()}.tmp")
            FileOutputStream(tmp).use { fos ->
                out.compress(Bitmap.CompressFormat.JPEG, 90, fos)
            }
            out.recycle()
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            DotAvatarSpec.localPhotoToken(photoId)
        }.getOrNull()
    }
}
