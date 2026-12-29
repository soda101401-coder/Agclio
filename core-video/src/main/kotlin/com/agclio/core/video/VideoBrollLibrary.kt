package com.agclio.core.video

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

enum class BrollCategory(val id: String, val label: String) {
    CITY_LIFE("city_life", "城市生活"),
    TECH_WORK("tech_work", "科技办公"),
    NATURE_MOOD("nature_mood", "自然空镜"),
    FOOD_COFFEE("food_coffee", "美食咖啡"),
}

data class BrollConfig(
    val pexelsApiKey: String = "",
    val pixabayApiKey: String = "",
) {
    val hasLiveProvider: Boolean
        get() = pexelsApiKey.isNotBlank() || pixabayApiKey.isNotBlank()
}

data class BrollCatalogItem(
    val assetId: String,
    val title: String,
    val category: BrollCategory,
    val kind: AssetKind,
    val tags: List<String>,
    val thumbnailUrl: String,
    val downloadUrl: String,
    val width: Int = 1920,
    val height: Int = 1280,
    val durationMs: Long = 3000L,
    val source: String,
    val license: String,
    val sourcePageUrl: String? = null,
)

/**
 * Curated Commons / Pexels / Pixabay B-roll stock search & on-demand disk cache for Video Studio.
 *
 * - Ships zero media bytes in the APK.
 * - Works immediately without API keys using curated Wikimedia Commons scenes (check each item's license) (`broll_*`).
 * - Unlocks live video & photo search when the user saves a free Pexels or Pixabay API key,
 *   and mirrors `broll_config.json` into the Rust video-studio store directory so Agent MCP
 *   `video_session(action="search_broll")` shares the exact same key.
 */
object VideoBrollLibrary {

    private const val PREFS_NAME = "agclio_video_broll_prefs"
    private const val KEY_PEXELS = "pexels_api_key"
    private const val KEY_PIXABAY = "pixabay_api_key"
    private const val USER_AGENT = "AgclioVideoStudio/1.0 (Android; B-roll client)"

    val CURATED: List<BrollCatalogItem> = listOf(
        BrollCatalogItem(
            assetId = "broll_city_night",
            title = "霓虹都市夜景",
            category = BrollCategory.CITY_LIFE,
            kind = AssetKind.IMAGE,
            tags = listOf("城市", "夜景", "霓虹", "city", "night"),
            thumbnailUrl = "https://thumb.wikimedia.org/wikipedia/commons/thumb/b/b2/Skyscrapers_of_Shinjuku_2009_January.jpg/330px-Skyscrapers_of_Shinjuku_2009_January.jpg",
            downloadUrl = "https://upload.wikimedia.org/wikipedia/commons/b/b2/Skyscrapers_of_Shinjuku_2009_January.jpg",
            width = 2560,
            height = 1364,
            source = "Wikimedia Commons · Morio",
            license = "CC BY-SA 3.0",
            sourcePageUrl = "https://commons.wikimedia.org/wiki/File:Skyscrapers_of_Shinjuku_2009_January.jpg",
        ),
        BrollCatalogItem(
            assetId = "broll_city_skyline",
            title = "黄金时刻天际线",
            category = BrollCategory.CITY_LIFE,
            kind = AssetKind.IMAGE,
            tags = listOf("城市", "天际线", "商业", "skyline", "sunset"),
            thumbnailUrl = "https://thumb.wikimedia.org/wikipedia/commons/thumb/4/47/New_york_times_square-terabass.jpg/330px-New_york_times_square-terabass.jpg",
            downloadUrl = "https://thumb.wikimedia.org/wikipedia/commons/thumb/4/47/New_york_times_square-terabass.jpg/1280px-New_york_times_square-terabass.jpg",
            width = 1280,
            height = 853,
            source = "Wikimedia Commons · Terabass (Oto Godfrey)",
            license = "CC BY-SA 3.0",
            sourcePageUrl = "https://commons.wikimedia.org/wiki/File:New_york_times_square-terabass.jpg",
        ),
        BrollCatalogItem(
            assetId = "broll_city_traffic",
            title = "城市车流十字路口",
            category = BrollCategory.CITY_LIFE,
            kind = AssetKind.IMAGE,
            tags = listOf("车流", "通勤", "节奏", "traffic", "street"),
            thumbnailUrl = "https://thumb.wikimedia.org/wikipedia/commons/thumb/e/e6/Shibuya_Crossing_%28181547621%29.jpeg/330px-Shibuya_Crossing_%28181547621%29.jpeg",
            downloadUrl = "https://upload.wikimedia.org/wikipedia/commons/e/e6/Shibuya_Crossing_%28181547621%29.jpeg",
            width = 2048,
            height = 1356,
            source = "Wikimedia Commons · Takuya Matsuyama",
            license = "CC BY 3.0",
            sourcePageUrl = "https://commons.wikimedia.org/wiki/File:Shibuya_Crossing_%28181547621%29.jpeg",
        ),
        BrollCatalogItem(
            assetId = "broll_tech_desk",
            title = "极简桌面办公",
            category = BrollCategory.TECH_WORK,
            kind = AssetKind.IMAGE,
            tags = listOf("办公", "电脑", "效率", "desk", "laptop"),
            thumbnailUrl = "https://thumb.wikimedia.org/wikipedia/commons/thumb/1/11/Macbook_Pro_On_Desk_%2828217827677%29.jpg/330px-Macbook_Pro_On_Desk_%2828217827677%29.jpg",
            downloadUrl = "https://thumb.wikimedia.org/wikipedia/commons/thumb/1/11/Macbook_Pro_On_Desk_%2828217827677%29.jpg/1280px-Macbook_Pro_On_Desk_%2828217827677%29.jpg",
            width = 1280,
            height = 768,
            source = "Wikimedia Commons · rawpixel",
            license = "CC0 1.0",
            sourcePageUrl = "https://commons.wikimedia.org/wiki/File:Macbook_Pro_On_Desk_%2828217827677%29.jpg",
        ),
        BrollCatalogItem(
            assetId = "broll_tech_code",
            title = "代码与开发屏幕",
            category = BrollCategory.TECH_WORK,
            kind = AssetKind.IMAGE,
            tags = listOf("代码", "编程", "AI", "code", "tech"),
            thumbnailUrl = "https://thumb.wikimedia.org/wikipedia/commons/thumb/e/ef/Programming_code.jpg/330px-Programming_code.jpg",
            downloadUrl = "https://thumb.wikimedia.org/wikipedia/commons/thumb/e/ef/Programming_code.jpg/1280px-Programming_code.jpg",
            width = 1280,
            height = 960,
            source = "Wikimedia Commons · Martin Vorel",
            license = "CC BY-SA 4.0",
            sourcePageUrl = "https://commons.wikimedia.org/wiki/File:Programming_code.jpg",
        ),
        BrollCatalogItem(
            assetId = "broll_tech_server",
            title = "数据中心机房",
            category = BrollCategory.TECH_WORK,
            kind = AssetKind.IMAGE,
            tags = listOf("算力", "服务器", "云计算", "server", "cloud"),
            thumbnailUrl = "https://thumb.wikimedia.org/wikipedia/commons/thumb/b/b3/Datacenter_Server_Racks_%2822370909788%29.jpg/330px-Datacenter_Server_Racks_%2822370909788%29.jpg",
            downloadUrl = "https://thumb.wikimedia.org/wikipedia/commons/thumb/b/b3/Datacenter_Server_Racks_%2822370909788%29.jpg/1280px-Datacenter_Server_Racks_%2822370909788%29.jpg",
            width = 1280,
            height = 853,
            source = "Wikimedia Commons · Carl Lender",
            license = "CC BY 2.0",
            sourcePageUrl = "https://commons.wikimedia.org/wiki/File:Datacenter_Server_Racks_%2822370909788%29.jpg",
        ),
        BrollCatalogItem(
            assetId = "broll_nature_mountain",
            title = "晨雾雪山日出",
            category = BrollCategory.NATURE_MOOD,
            kind = AssetKind.IMAGE,
            tags = listOf("山脉", "日出", "治愈", "mountain", "travel"),
            thumbnailUrl = "https://thumb.wikimedia.org/wikipedia/commons/thumb/e/e7/Everest_North_Face_toward_Base_Camp_Tibet_Luca_Galuzzi_2006.jpg/330px-Everest_North_Face_toward_Base_Camp_Tibet_Luca_Galuzzi_2006.jpg",
            downloadUrl = "https://upload.wikimedia.org/wikipedia/commons/e/e7/Everest_North_Face_toward_Base_Camp_Tibet_Luca_Galuzzi_2006.jpg",
            width = 2000,
            height = 1333,
            source = "Wikimedia Commons · Luca Galuzzi",
            license = "CC BY-SA 2.5",
            sourcePageUrl = "https://commons.wikimedia.org/wiki/File:Everest_North_Face_toward_Base_Camp_Tibet_Luca_Galuzzi_2006.jpg",
        ),
        BrollCatalogItem(
            assetId = "broll_nature_ocean",
            title = "海浪与晚霞海岸",
            category = BrollCategory.NATURE_MOOD,
            kind = AssetKind.IMAGE,
            tags = listOf("大海", "海浪", "松弛感", "ocean", "beach"),
            thumbnailUrl = "https://thumb.wikimedia.org/wikipedia/commons/thumb/1/1c/Sunset_over_the_Pacific_Ocean.jpg/250px-Sunset_over_the_Pacific_Ocean.jpg",
            downloadUrl = "https://thumb.wikimedia.org/wikipedia/commons/thumb/1/1c/Sunset_over_the_Pacific_Ocean.jpg/1920px-Sunset_over_the_Pacific_Ocean.jpg",
            width = 1920,
            height = 2400,
            source = "Wikimedia Commons · Antoine Imbert",
            license = "CC BY 2.0",
            sourcePageUrl = "https://commons.wikimedia.org/wiki/File:Sunset_over_the_Pacific_Ocean.jpg",
        ),
        BrollCatalogItem(
            assetId = "broll_nature_forest",
            title = "林间阳光光束",
            category = BrollCategory.NATURE_MOOD,
            kind = AssetKind.IMAGE,
            tags = listOf("森林", "阳光", "自然", "forest", "sunlight"),
            thumbnailUrl = "https://thumb.wikimedia.org/wikipedia/commons/thumb/9/9a/Sunlight_in_the_forest.jpg/330px-Sunlight_in_the_forest.jpg",
            downloadUrl = "https://thumb.wikimedia.org/wikipedia/commons/thumb/9/9a/Sunlight_in_the_forest.jpg/1280px-Sunlight_in_the_forest.jpg",
            width = 1280,
            height = 960,
            source = "Wikimedia Commons · Antoloji",
            license = "CC BY-SA 4.0",
            sourcePageUrl = "https://commons.wikimedia.org/wiki/File:Sunlight_in_the_forest.jpg",
        ),
        BrollCatalogItem(
            assetId = "broll_food_coffee",
            title = "手冲拉花咖啡",
            category = BrollCategory.FOOD_COFFEE,
            kind = AssetKind.IMAGE,
            tags = listOf("咖啡", "探店", "早八", "coffee", "cafe"),
            thumbnailUrl = "https://thumb.wikimedia.org/wikipedia/commons/thumb/4/45/A_small_cup_of_coffee.JPG/330px-A_small_cup_of_coffee.JPG",
            downloadUrl = "https://upload.wikimedia.org/wikipedia/commons/4/45/A_small_cup_of_coffee.JPG",
            width = 1600,
            height = 1200,
            source = "Wikimedia Commons · Julius Schorzman",
            license = "CC BY-SA 2.0",
            sourcePageUrl = "https://commons.wikimedia.org/wiki/File:A_small_cup_of_coffee.JPG",
        ),
        BrollCatalogItem(
            assetId = "broll_food_brunch",
            title = "精致早午餐拼盘",
            category = BrollCategory.FOOD_COFFEE,
            kind = AssetKind.IMAGE,
            tags = listOf("美食", "早午餐", "种草", "food", "brunch"),
            thumbnailUrl = "https://thumb.wikimedia.org/wikipedia/commons/thumb/6/6d/Good_Food_Display_-_NCI_Visuals_Online.jpg/330px-Good_Food_Display_-_NCI_Visuals_Online.jpg",
            downloadUrl = "https://thumb.wikimedia.org/wikipedia/commons/thumb/6/6d/Good_Food_Display_-_NCI_Visuals_Online.jpg/1280px-Good_Food_Display_-_NCI_Visuals_Online.jpg",
            width = 1280,
            height = 853,
            source = "Wikimedia Commons · National Cancer Institute",
            license = "Public domain (US federal work)",
            sourcePageUrl = "https://commons.wikimedia.org/wiki/File:Good_Food_Display_-_NCI_Visuals_Online.jpg",
        ),
        BrollCatalogItem(
            assetId = "broll_food_tea",
            title = "中式茶饮静物",
            category = BrollCategory.FOOD_COFFEE,
            kind = AssetKind.IMAGE,
            tags = listOf("茶", "国风", "放松", "tea", "relax"),
            thumbnailUrl = "https://thumb.wikimedia.org/wikipedia/commons/thumb/d/d3/Longjing_tea_steeping_in_gaiwan.jpg/500px-Longjing_tea_steeping_in_gaiwan.jpg",
            downloadUrl = "https://thumb.wikimedia.org/wikipedia/commons/thumb/d/d3/Longjing_tea_steeping_in_gaiwan.jpg/1280px-Longjing_tea_steeping_in_gaiwan.jpg",
            width = 1280,
            height = 1280,
            source = "Wikimedia Commons · Difference engine",
            license = "CC BY-SA 4.0",
            sourcePageUrl = "https://commons.wikimedia.org/wiki/File:Longjing_tea_steeping_in_gaiwan.jpg",
        ),
    )

    private val curatedById: Map<String, BrollCatalogItem> = CURATED.associateBy { it.assetId }
    private val inFlightLocks = ConcurrentHashMap<String, Any>()

    fun loadConfig(context: Context): BrollConfig {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return BrollConfig(
            pexelsApiKey = prefs.getString(KEY_PEXELS, "").orEmpty().trim(),
            pixabayApiKey = prefs.getString(KEY_PIXABAY, "").orEmpty().trim(),
        )
    }

    fun saveConfig(context: Context, pexelsKey: String, pixabayKey: String): BrollConfig {
        val clean = BrollConfig(pexelsApiKey = pexelsKey.trim(), pixabayApiKey = pixabayKey.trim())
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PEXELS, clean.pexelsApiKey)
            .putString(KEY_PIXABAY, clean.pixabayApiKey)
            .apply()
        // Mirror to Rust local-bridge video-studio directory so MCP search_broll uses the same key.
        runCatching {
            val studioDir = File(context.applicationContext.filesDir, "home/.agclio/video-studio")
            if (!studioDir.exists()) studioDir.mkdirs()
            val payload = JSONObject()
                .put("pexelsApiKey", clean.pexelsApiKey)
                .put("pixabayApiKey", clean.pixabayApiKey)
                .toString(2)
            File(studioDir, "broll_config.json").writeText(payload, Charsets.UTF_8)
        }
        return clean
    }

    fun findCuratedById(assetId: String?): BrollCatalogItem? = assetId?.let(curatedById::get)

    fun cacheFile(context: Context, assetId: String, kind: AssetKind): File {
        val dir = File(context.applicationContext.filesDir, VIDEO_BROLL_CACHE_DIRECTORY)
        val ext = if (kind == AssetKind.VIDEO) "mp4" else "jpg"
        return File(dir, "$assetId.$ext")
    }

    fun resolveUriIfCachedBroll(context: Context, assetId: String?): Uri? {
        if (assetId.isNullOrBlank() || !assetId.startsWith("broll_") || File(assetId).name != assetId) return null
        val dir = File(context.applicationContext.filesDir, VIDEO_BROLL_CACHE_DIRECTORY)
        val mp4 = File(dir, "$assetId.mp4")
        if (mp4.length() > 1024L) registeredBrollFile(context.filesDir, mp4)?.let { return Uri.fromFile(it) }
        val jpg = File(dir, "$assetId.jpg")
        if (jpg.length() > 512L) registeredBrollFile(context.filesDir, jpg)?.let { return Uri.fromFile(it) }
        return null
    }

    suspend fun search(
        context: Context,
        query: String,
        category: BrollCategory? = null,
    ): List<BrollCatalogItem> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        val cfg = loadConfig(context)
        val results = mutableListOf<BrollCatalogItem>()

        if (trimmed.isNotEmpty() && cfg.pexelsApiKey.isNotBlank()) {
            results += queryPexels(cfg.pexelsApiKey, trimmed)
        }
        if (trimmed.isNotEmpty() && cfg.pixabayApiKey.isNotBlank() && results.size < 12) {
            results += queryPixabay(cfg.pixabayApiKey, trimmed)
        }

        val needle = trimmed.lowercase()
        val curatedMatches = CURATED.filter { item ->
            val catOk = category == null || item.category == category
            val qOk = needle.isEmpty() ||
                item.title.lowercase().contains(needle) ||
                item.tags.any { it.lowercase().contains(needle) } ||
                item.assetId.lowercase().contains(needle)
            catOk && qOk
        }
        results += curatedMatches
        results.distinctBy { it.assetId }
    }

    suspend fun ensureDownloaded(context: Context, item: BrollCatalogItem): File? = withContext(Dispatchers.IO) {
        val target = cacheFile(context, item.assetId, item.kind)
        if (target.isFile && target.length() > 512L) return@withContext target
        val lock = inFlightLocks.computeIfAbsent(item.assetId) { Any() }
        synchronized(lock) {
            if (target.isFile && target.length() > 512L) return@synchronized target
            downloadUrlToFile(item.downloadUrl, target)
        }
    }

    internal suspend fun resolveStock(context: Context, id: String): Uri? {
        resolveUriIfCachedBroll(context, id)?.let { return it }
        val item = findCuratedById(id) ?: lookupStock(context, id) ?: return null
        return ensureDownloaded(context, item)?.let(Uri::fromFile)
    }

    // Resolve a fresh signed download URL from the provider. A draft cannot supply an arbitrary network URL.
    private fun lookupStock(context: Context, id: String): BrollCatalogItem? {
        val parts = Regex("broll_(pexels|pixabay)_([vp])_([0-9]+)").matchEntire(id) ?: return null
        val (provider, kind, number) = parts.destructured
        val cfg = loadConfig(context)
        val video = kind == "v"
        val endpoint = when {
            provider == "pixabay" && cfg.pixabayApiKey.isNotBlank() ->
                "https://pixabay.com/api/videos/?key=${URLEncoder.encode(cfg.pixabayApiKey, "UTF-8")}&id=$number"
            provider == "pexels" && cfg.pexelsApiKey.isNotBlank() ->
                if (video) "https://api.pexels.com/videos/videos/$number" else "https://api.pexels.com/v1/photos/$number"
            else -> return null
        }
        val conn = URL(endpoint).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 8000
            conn.readTimeout = 10000
            conn.instanceFollowRedirects = false
            if (provider == "pexels") conn.setRequestProperty("Authorization", cfg.pexelsApiKey)
            if (conn.responseCode !in 200..299) return null
            val data = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val url = when {
                provider == "pixabay" -> {
                    val files = data.getJSONArray("hits").getJSONObject(0).getJSONObject("videos")
                    listOf("medium", "small", "large").firstNotNullOfOrNull { size ->
                        files.optJSONObject(size)?.optString("url")?.takeIf { it.isNotBlank() }
                    }
                }
                video -> {
                    val files = data.getJSONArray("video_files")
                    (0 until files.length()).map { files.getJSONObject(it) }
                        .filter { it.optString("file_type").contains("mp4") && it.optString("link").isNotBlank() }
                        .minByOrNull { kotlin.math.abs(it.optInt("width") - 1080) }?.optString("link")
                }
                else -> data.getJSONObject("src").getString("large2x")
            } ?: return null
            return BrollCatalogItem(id, id, BrollCategory.CITY_LIFE,
                if (video) AssetKind.VIDEO else AssetKind.IMAGE, emptyList(), "", url, source = provider,
                license = if (provider == "pixabay") "Pixabay Content License" else "Pexels License")
        } catch (_: Exception) {
            return null
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadUrlToFile(urlStr: String, target: File): File? {
        return runCatching {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "${target.name}.part")
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 12_000
                readTimeout = 25_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", USER_AGENT)
            }
            try {
                if (conn.responseCode !in 200..299) return@runCatching null
                if (conn.contentType?.startsWith("text/", ignoreCase = true) == true) return@runCatching null
                conn.inputStream.use { input ->
                    FileOutputStream(tmp).use { output -> input.copyTo(output) }
                }
                if (tmp.length() < 512L) {
                    tmp.delete()
                    return@runCatching null
                }
                if (target.exists()) target.delete()
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
                target
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    private fun queryPexels(apiKey: String, query: String): List<BrollCatalogItem> = runCatching {
        val enc = URLEncoder.encode(query, "UTF-8")
        val out = mutableListOf<BrollCatalogItem>()
        val videoConn = (URL("https://api.pexels.com/videos/search?query=$enc&per_page=8").openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = 10_000
            setRequestProperty("Authorization", apiKey)
            setRequestProperty("User-Agent", USER_AGENT)
        }
        try {
            if (videoConn.responseCode in 200..299) {
                val root = JSONObject(videoConn.inputStream.bufferedReader().readText())
                val videos = root.optJSONArray("videos")
                if (videos != null) {
                    for (i in 0 until videos.length()) {
                        val v = videos.optJSONObject(i) ?: continue
                        val id = v.optLong("id", 0L)
                        if (id <= 0L) continue
                        val thumb = v.optString("image", "")
                        val durationMs = v.optLong("duration", 4L).coerceAtLeast(1L) * 1000L
                        val files = v.optJSONArray("video_files") ?: continue
                        var bestLink = ""
                        var bestW = 1080
                        var bestH = 1920
                        var bestScore = Int.MAX_VALUE
                        for (j in 0 until files.length()) {
                            val f = files.optJSONObject(j) ?: continue
                            if (!f.optString("file_type").contains("mp4", ignoreCase = true)) continue
                            val w = f.optInt("width", 1920)
                            val h = f.optInt("height", 1080)
                            val score = kotlin.math.abs(w - 1080)
                            if (score < bestScore && f.optString("link").isNotBlank()) {
                                bestScore = score
                                bestLink = f.optString("link")
                                bestW = w
                                bestH = h
                            }
                        }
                        if (bestLink.isNotBlank()) {
                            out += BrollCatalogItem(
                                assetId = "broll_pexels_v_$id",
                                title = "$query · Pexels #$id",
                                category = BrollCategory.CITY_LIFE,
                                kind = AssetKind.VIDEO,
                                tags = listOf(query, "Pexels"),
                                thumbnailUrl = thumb,
                                downloadUrl = bestLink,
                                width = bestW,
                                height = bestH,
                                durationMs = durationMs,
                                source = "Pexels",
                                license = "Pexels License",
                            )
                        }
                    }
                }
            }
        } finally {
            videoConn.disconnect()
        }
        out
    }.getOrDefault(emptyList())

    private fun queryPixabay(apiKey: String, query: String): List<BrollCatalogItem> = runCatching {
        val enc = URLEncoder.encode(query, "UTF-8")
        val out = mutableListOf<BrollCatalogItem>()
        val conn = (URL("https://pixabay.com/api/videos/?key=$apiKey&q=$enc&per_page=8").openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = 10_000
            setRequestProperty("User-Agent", USER_AGENT)
        }
        try {
            if (conn.responseCode in 200..299) {
                val root = JSONObject(conn.inputStream.bufferedReader().readText())
                val hits = root.optJSONArray("hits")
                if (hits != null) {
                    for (i in 0 until hits.length()) {
                        val h = hits.optJSONObject(i) ?: continue
                        val id = h.optLong("id", 0L)
                        if (id <= 0L) continue
                        val videos = h.optJSONObject("videos") ?: continue
                        val medium = videos.optJSONObject("medium") ?: videos.optJSONObject("small") ?: continue
                        val url = medium.optString("url", "")
                        val thumb = medium.optString("thumbnail", "")
                        if (url.isNotBlank()) {
                            out += BrollCatalogItem(
                                assetId = "broll_pixabay_v_$id",
                                title = h.optString("tags", query).split(",").firstOrNull()?.trim().orEmpty().ifEmpty { "$query #$id" },
                                category = BrollCategory.CITY_LIFE,
                                kind = AssetKind.VIDEO,
                                tags = h.optString("tags", "").split(",").map { it.trim() }.filter { it.isNotEmpty() },
                                thumbnailUrl = thumb,
                                downloadUrl = url,
                                width = medium.optInt("width", 1280),
                                height = medium.optInt("height", 720),
                                durationMs = h.optLong("duration", 4L).coerceAtLeast(1L) * 1000L,
                                source = "Pixabay",
                                license = "Pixabay Content License",
                            )
                        }
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
        out
    }.getOrDefault(emptyList())
}
