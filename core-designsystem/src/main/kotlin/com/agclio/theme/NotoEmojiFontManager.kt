package com.agclio.theme

import android.content.Context
import android.graphics.Typeface as AndroidTypeface
import android.graphics.fonts.Font as AndroidFont
import android.graphics.fonts.FontFamily as AndroidFontFamily
import android.graphics.fonts.FontStyle
import android.graphics.text.TextRunShaper
import android.text.TextPaint
import androidx.compose.material3.Typography
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.Typeface as ComposeTypeface
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * On-demand Google Noto Color Emoji (COLRv1, Apache 2.0) app-wide typography manager.
 *
 * - Zero bytes bundled into the APK: downloads `Noto-COLRv1.ttf` (~4.8 MB) once in the background
 *   to `filesDir/noto-emoji/Noto-COLRv1.ttf`, then loads instantaneously offline on all subsequent launches.
 * - Preserves the device's native sans-serif Latin/digit weights and CJK fallback via Android's
 *   `TextRunShaper` + `Typeface.CustomFallbackBuilder`, inserting `Noto-COLRv1.ttf` ahead of OEM
 *   emoji bitmaps so digits (`0-9`), `#`, `*`, spaces, and CJK text are never altered.
 */
object NotoEmojiFontManager {

    private const val CACHE_DIR_NAME = "noto-emoji"
    private const val FONT_FILE_NAME = "Noto-COLRv1.ttf"
    private const val MIN_VALID_FONT_BYTES = 1_000_000L

    private val CANDIDATE_URLS = listOf(
        "https://cdn.jsdelivr.net/gh/googlefonts/noto-emoji@main/2D/fonts/$FONT_FILE_NAME",
        "https://fastly.jsdelivr.net/gh/googlefonts/noto-emoji@main/2D/fonts/$FONT_FILE_NAME",
        "https://raw.githubusercontent.com/googlefonts/noto-emoji/main/2D/fonts/$FONT_FILE_NAME",
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val initialized = AtomicBoolean(false)
    private val downloadInFlight = AtomicBoolean(false)

    private val _emojiFontFamily = MutableStateFlow<FontFamily?>(null)
    val emojiFontFamily: StateFlow<FontFamily?> = _emojiFontFamily.asStateFlow()

    private val _typography = MutableStateFlow(Typography)
    val typography: StateFlow<Typography> = _typography.asStateFlow()

    fun fontCacheFile(context: Context): File =
        File(File(context.applicationContext.filesDir, CACHE_DIR_NAME), FONT_FILE_NAME)

    /**
     * Hydrates cached Google Noto COLRv1 immediately on startup if present on disk,
     * otherwise triggers a single non-blocking background download for the session.
     */
    fun init(context: Context) {
        val appContext = context.applicationContext
        if (!initialized.compareAndSet(false, true)) return
        val cached = fontCacheFile(appContext)
        if (isValidFontFile(cached)) {
            applyFontFile(cached)
            return
        }
        scope.launch {
            ensureDownloadedAndApply(appContext)
        }
    }

    /**
     * Triggers an on-demand retry (e.g. if the device was offline on first launch).
     */
    fun ensureReadyAsync(context: Context) {
        val appContext = context.applicationContext
        if (_emojiFontFamily.value != null) return
        val cached = fontCacheFile(appContext)
        if (isValidFontFile(cached)) {
            applyFontFile(cached)
            return
        }
        scope.launch {
            ensureDownloadedAndApply(appContext)
        }
    }

    private fun ensureDownloadedAndApply(appContext: Context) {
        if (!downloadInFlight.compareAndSet(false, true)) return
        try {
            val target = fontCacheFile(appContext)
            if (isValidFontFile(target)) {
                applyFontFile(target)
                return
            }
            target.parentFile?.mkdirs()
            for (url in CANDIDATE_URLS) {
                val downloaded = downloadFontTo(url, target)
                if (downloaded != null) {
                    applyFontFile(downloaded)
                    return
                }
            }
        } finally {
            downloadInFlight.set(false)
        }
    }

    private fun applyFontFile(fontFile: File) {
        val family = buildNotoCompositeFontFamily(fontFile) ?: return
        _emojiFontFamily.value = family
        _typography.value = Typography.withFontFamily(family)
    }

    private fun buildNotoCompositeFontFamily(notoFile: File): FontFamily? = runCatching {
        val primaryFamily = buildSystemSansPrimaryFamily() ?: return@runCatching null
        val notoFont = AndroidFont.Builder(notoFile).build()
        val notoFamily = AndroidFontFamily.Builder(notoFont).build()
        val typeface = AndroidTypeface.CustomFallbackBuilder(primaryFamily)
            .addCustomFallback(notoFamily)
            .setSystemFallback("sans-serif")
            .build()
        FontFamily(ComposeTypeface(typeface))
    }.getOrNull()

    /**
     * Extracts the device's own sans-serif Latin/digit fonts across standard weights using
     * `TextRunShaper` so digits `0-9`, `#`, `*`, spaces, and bold/medium weights stay native
     * while emoji codepoints fall directly into `Noto-COLRv1.ttf`.
     */
    private fun buildSystemSansPrimaryFamily(): AndroidFontFamily? {
        val requestedStyles = listOf(
            FontStyle.FONT_WEIGHT_NORMAL to FontStyle.FONT_SLANT_UPRIGHT,
            FontStyle.FONT_WEIGHT_MEDIUM to FontStyle.FONT_SLANT_UPRIGHT,
            FontStyle.FONT_WEIGHT_SEMI_BOLD to FontStyle.FONT_SLANT_UPRIGHT,
            FontStyle.FONT_WEIGHT_BOLD to FontStyle.FONT_SLANT_UPRIGHT,
            FontStyle.FONT_WEIGHT_NORMAL to FontStyle.FONT_SLANT_ITALIC,
            FontStyle.FONT_WEIGHT_BOLD to FontStyle.FONT_SLANT_ITALIC,
        )
        val seenStyles = HashSet<FontStyle>()
        var builder: AndroidFontFamily.Builder? = null
        val sample = "A0#* "
        for ((weight, slant) in requestedStyles) {
            val isItalic = slant == FontStyle.FONT_SLANT_ITALIC
            val paint = TextPaint().apply {
                typeface = AndroidTypeface.create(AndroidTypeface.SANS_SERIF, weight, isItalic)
                textSize = 16f
            }
            val shaped = TextRunShaper.shapeTextRun(
                sample,
                0,
                sample.length,
                0,
                sample.length,
                0f,
                0f,
                false,
                paint,
            )
            if (shaped.glyphCount() <= 0) continue
            val baseFont = shaped.getFont(0)
            val taggedFont = runCatching {
                AndroidFont.Builder(baseFont)
                    .setWeight(weight)
                    .setSlant(slant)
                    .build()
            }.getOrNull() ?: continue
            if (!seenStyles.add(taggedFont.style)) continue
            if (builder == null) {
                builder = AndroidFontFamily.Builder(taggedFont)
            } else {
                builder.addFont(taggedFont)
            }
        }
        return builder?.build()
    }

    private fun downloadFontTo(urlString: String, target: File): File? {
        var conn: HttpURLConnection? = null
        val tmp = File(target.parentFile, ".${target.name}.${System.nanoTime()}.tmp")
        return try {
            conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
                connectTimeout = 12_000
                readTimeout = 30_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Agclio-NotoEmoji/1.0")
            }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            conn.inputStream.use { input ->
                FileOutputStream(tmp).use { output ->
                    input.copyTo(output, bufferSize = 32 * 1024)
                }
            }
            if (!isValidFontFile(tmp)) {
                runCatching { tmp.delete() }
                return null
            }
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

    private fun isValidFontFile(file: File): Boolean {
        if (!file.isFile || file.length() < MIN_VALID_FONT_BYTES) return false
        return runCatching {
            val header = ByteArray(4)
            RandomAccessFile(file, "r").use { raf ->
                if (raf.read(header) != 4) return@runCatching false
            }
            val isTrueType = header[0] == 0x00.toByte() &&
                header[1] == 0x01.toByte() &&
                header[2] == 0x00.toByte() &&
                header[3] == 0x00.toByte()
            val isOpenType = header[0] == 'O'.code.toByte() &&
                header[1] == 'T'.code.toByte() &&
                header[2] == 'T'.code.toByte() &&
                header[3] == 'O'.code.toByte()
            isTrueType || isOpenType
        }.getOrDefault(false)
    }

    private fun Typography.withFontFamily(family: FontFamily): Typography = copy(
        displayLarge = displayLarge.copy(fontFamily = family),
        displayMedium = displayMedium.copy(fontFamily = family),
        displaySmall = displaySmall.copy(fontFamily = family),
        headlineLarge = headlineLarge.copy(fontFamily = family),
        headlineMedium = headlineMedium.copy(fontFamily = family),
        headlineSmall = headlineSmall.copy(fontFamily = family),
        titleLarge = titleLarge.copy(fontFamily = family),
        titleMedium = titleMedium.copy(fontFamily = family),
        titleSmall = titleSmall.copy(fontFamily = family),
        bodyLarge = bodyLarge.copy(fontFamily = family),
        bodyMedium = bodyMedium.copy(fontFamily = family),
        bodySmall = bodySmall.copy(fontFamily = family),
        labelLarge = labelLarge.copy(fontFamily = family),
        labelMedium = labelMedium.copy(fontFamily = family),
        labelSmall = labelSmall.copy(fontFamily = family),
    )
}
