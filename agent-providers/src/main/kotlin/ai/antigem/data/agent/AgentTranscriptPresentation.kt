package ai.antigem.data.agent

import android.app.LocaleManager
import android.content.Context
import android.os.Build
import java.util.Locale

private val unsafeTranscriptId = Regex("[^A-Za-z0-9_-]")

internal fun safeTranscriptId(raw: String): String = raw.replace(unsafeTranscriptId, "_")

/** Effective app display language used to align auto-generated conversation titles with Settings. */
internal enum class AppTitleLanguage {
    ZH_HANS,
    EN,
}

internal fun resolveAppTitleLanguage(context: Context? = null): AppTitleLanguage {
    val appTag = if (context != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        runCatching {
            context.getSystemService(LocaleManager::class.java)
                ?.applicationLocales
                ?.takeIf { !it.isEmpty }
                ?.get(0)
                ?.language
        }.getOrNull()
    } else null
    val effectiveLang = appTag
        ?: context?.resources?.configuration?.locales?.takeIf { !it.isEmpty }?.get(0)?.language
        ?: Locale.getDefault().language
    return if (effectiveLang.equals("zh", ignoreCase = true)) AppTitleLanguage.ZH_HANS else AppTitleLanguage.EN
}

internal fun containsCjk(text: String): Boolean = text.any { ch ->
    val code = ch.code
    code in 0x4E00..0x9FFF || code in 0x3400..0x4DBF
}
