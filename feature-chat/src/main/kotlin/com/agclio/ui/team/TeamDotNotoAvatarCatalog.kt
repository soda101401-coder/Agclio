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
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Self-describing avatar value persisted in Dot solo/group/owner/member `avatarEmoji` fields:
 * - `""` -> default model brand logo or account glyph
 * - `"img:<id>"` -> locally cropped square JPEG saved under `filesDir/team_dot/avatars/<id>.jpg`
 * - `"noto:<cp>"` -> Google Noto static vector SVG (Apache 2.0) cached on demand
 * - `"noto_anim:<cp>"` -> Google Noto official animated WebP (Apache 2.0) cached on demand, falling back to static SVG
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

internal data class NotoAvatarEntry(
    val codepoint: String,
    val labelZh: String,
    val labelEn: String,
)

/**
 * On-demand Google Noto Emoji (Apache 2.0) static SVG & animated WebP asset catalog + disk cache.
 * Zero bytes are bundled into the APK; assets download lazily on first display and stay cached offline.
 */
internal object TeamDotNotoAvatarCatalog {

    private const val SVG_CACHE_DIR = "noto-emoji/svg"
    private const val ANIM_CACHE_DIR = "noto-emoji/anim"

    // Every codepoint below is verified present in both Google Noto 2D SVG and Noto Emoji Animation.
    val ENTRIES: List<NotoAvatarEntry> = listOf(
        NotoAvatarEntry("1f916", "机器人", "Robot"),
        NotoAvatarEntry("1f60e", "墨镜", "Cool"),
        NotoAvatarEntry("1f47d", "外星人", "Alien"),
        NotoAvatarEntry("1f47b", "幽灵", "Ghost"),
        NotoAvatarEntry("1f60a", "微笑", "Smile"),
        NotoAvatarEntry("1f929", "星星眼", "Star"),
        NotoAvatarEntry("1f973", "派对", "Party"),
        NotoAvatarEntry("1f9d0", "思考", "Monocle"),
        NotoAvatarEntry("1f43b", "小熊", "Bear"),
        NotoAvatarEntry("1f98a", "狐狸", "Fox"),
        NotoAvatarEntry("1f43c", "熊猫", "Panda"),
        NotoAvatarEntry("1f984", "独角兽", "Unicorn"),
        NotoAvatarEntry("1f989", "猫头鹰", "Owl"),
        NotoAvatarEntry("1f419", "章鱼", "Octopus"),
        NotoAvatarEntry("2728", "星光", "Sparkles"),
        NotoAvatarEntry("1f525", "火焰", "Fire"),
        NotoAvatarEntry("1f680", "火箭", "Rocket"),
        NotoAvatarEntry("26a1", "闪电", "Zap"),
        NotoAvatarEntry("1f31f", "闪星", "Glow Star"),
        NotoAvatarEntry("1f48e", "宝石", "Gem"),
        NotoAvatarEntry("1f451", "皇冠", "Crown"),
        NotoAvatarEntry("1f52e", "水晶球", "Crystal"),
        NotoAvatarEntry("1f9e0", "大脑", "Brain"),
        NotoAvatarEntry("1f3ac", "场记板", "Clapper"),
        NotoAvatarEntry("1f4da", "书架", "Books"),
        NotoAvatarEntry("1f308", "彩虹", "Rainbow"),
        NotoAvatarEntry("1f338", "樱花", "Blossom"),
        NotoAvatarEntry("1f340", "四叶草", "Clover"),
    )

    private val inFlightLocks = ConcurrentHashMap<String, Any>()

    fun svgCacheFile(context: Context, codepoint: String): File =
        File(File(context.applicationContext.filesDir, SVG_CACHE_DIR), "u_$codepoint.svg")

    fun animCacheFile(context: Context, codepoint: String): File =
        File(File(context.applicationContext.filesDir, ANIM_CACHE_DIR), "u_$codepoint.webp")

    fun cachedFileIfReady(context: Context, codepoint: String, animated: Boolean): File? {
        if (animated) {
            val anim = animCacheFile(context, codepoint)
            if (isValidWebp(anim)) return anim
        }
        val svg = svgCacheFile(context, codepoint)
        return if (isValidSvg(svg)) svg else null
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

    suspend fun ensureAsset(
        context: Context,
        codepoint: String,
        animated: Boolean,
    ): File? = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        if (animated) {
            val animTarget = animCacheFile(appContext, codepoint)
            if (isValidWebp(animTarget)) return@withContext animTarget
            val downloadedAnim = downloadWithLock("anim:$codepoint", animTarget, ::isValidWebpBytes) {
                listOf("https://fonts.gstatic.com/s/e/notoemoji/latest/$codepoint/512.webp")
            }
            if (downloadedAnim != null) return@withContext downloadedAnim
        }
        val svgTarget = svgCacheFile(appContext, codepoint)
        if (isValidSvg(svgTarget)) return@withContext svgTarget
        downloadWithLock("svg:$codepoint", svgTarget, ::isValidSvgBytes) {
            listOf(
                "https://cdn.jsdelivr.net/gh/googlefonts/noto-emoji@main/2D/svg/emoji_u$codepoint.svg",
                "https://fastly.jsdelivr.net/gh/googlefonts/noto-emoji@main/2D/svg/emoji_u$codepoint.svg",
                "https://raw.githubusercontent.com/googlefonts/noto-emoji/main/2D/svg/emoji_u$codepoint.svg",
            )
        }
    }

    private fun downloadWithLock(
        lockKey: String,
        target: File,
        validator: (ByteArray) -> Boolean,
        urlsProvider: () -> List<String>,
    ): File? {
        val lock = inFlightLocks.computeIfAbsent(lockKey) { Any() }
        return synchronized(lock) {
            if (target.isFile && target.length() > 64L) return@synchronized target
            target.parentFile?.mkdirs()
            for (url in urlsProvider()) {
                val fetched = downloadBytes(url) ?: continue
                if (!validator(fetched)) continue
                val tmp = File(target.parentFile, ".${target.name}.${System.nanoTime()}.tmp")
                val written = runCatching {
                    FileOutputStream(tmp).use { it.write(fetched) }
                    if (target.exists()) target.delete()
                    if (!tmp.renameTo(target)) {
                        tmp.copyTo(target, overwrite = true)
                        tmp.delete()
                    }
                    target
                }.onFailure { runCatching { tmp.delete() } }.getOrNull()
                if (written != null) return@synchronized written
            }
            null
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
            conn.inputStream.use { it.readBytes() }
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun isValidSvg(file: File): Boolean = file.isFile && file.length() > 64L
    private fun isValidWebp(file: File): Boolean = file.isFile && file.length() > 128L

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
