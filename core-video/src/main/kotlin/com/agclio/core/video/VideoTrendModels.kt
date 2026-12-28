package com.agclio.core.video

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class TrendItem(
    val title: String,
    val url: String? = null,
    val metric: String? = null,
    val author: String? = null,
    val tag: String? = null,
)

@Serializable
data class TrendSnapshotSummary(
    val snapshotId: String,
    val sourceUrl: String,
    val sourceHost: String = "",
    val pageTitle: String = "",
    val nicheNote: String? = null,
    val capturedAtMs: Long = 0L,
    val itemCount: Int = 0,
    val previewTitles: List<String> = emptyList(),
)

@Serializable
data class TrendSnapshot(
    val snapshotId: String,
    val sourceUrl: String,
    val sourceHost: String = "",
    val pageTitle: String = "",
    val nicheNote: String? = null,
    val capturedAtMs: Long = 0L,
    val items: List<TrendItem> = emptyList(),
    val textExcerpt: String = "",
)

@Serializable
data class CaptureTrendRequest(
    val sourceUrl: String,
    val pageTitle: String = "",
    val nicheNote: String? = null,
    val items: List<TrendItem> = emptyList(),
    val textExcerpt: String = "",
)

/**
 * Site-agnostic DOM extraction script and parser for Agclio's built-in Trend Browser.
 * Reads only already-rendered DOM content from the user's active browser tab without
 * calling private platform APIs or hardcoding site allowlists.
 */
object TrendDomExtractor {
    private val wireJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    /**
     * Universal DOM scraper executed via `WebView.evaluateJavascript`.
     * Returns a JSON object containing pageTitle, sourceUrl, structured items, and visible textExcerpt.
     */
    const val EXTRACT_PAGE_JS: String = """(function(){
  try {
    var clean = function(s){ return (s || '').replace(/\s+/g, ' ').trim(); };
    var absUrl = function(href){
      if (!href || href.indexOf('javascript:') === 0 || href === '#') return null;
      try { return new URL(href, location.href).href; } catch(e) { return null; }
    };
    var metricRe = /(\d+(?:\.\d+)?\s*[万亿wkWKM%％]|热度|播放|点赞|评论|收藏|上升|指数|次观看|views|likes|comments)/i;
    var items = [];
    var seen = {};
    var pushItem = function(title, url, metric, author, tag){
      var t = clean(title);
      if (!t || t.length < 4 || t.length > 200) return;
      var k = t.toLowerCase();
      if (seen[k]) return;
      seen[k] = 1;
      items.push({
        title: t,
        url: url || null,
        metric: metric ? clean(metric).slice(0, 96) : null,
        author: author ? clean(author).slice(0, 64) : null,
        tag: tag ? clean(tag).slice(0, 64) : null
      });
    };

    var containers = document.querySelectorAll('tr, li, article, [role="row"], [role="listitem"], [class*="card"], [class*="item"], [class*="rank"], [class*="hot"]');
    for (var i = 0; i < containers.length && items.length < 90; i++) {
      var el = containers[i];
      if (!el || el.offsetParent === null) continue;
      var rawText = clean(el.innerText);
      if (!rawText || rawText.length < 6 || rawText.length > 520) continue;
      var lines = (el.innerText || '').split(/\n+/).map(clean).filter(function(x){ return x.length > 0; });
      if (!lines.length) continue;
      var linkEl = el.querySelector('a[href]');
      var href = linkEl ? absUrl(linkEl.getAttribute('href')) : null;
      var title = '';
      var metric = '';
      var author = '';
      var tag = '';
      for (var j = 0; j < lines.length; j++) {
        var ln = lines[j];
        if (!title && ln.length >= 4 && !/^\d+$/.test(ln)) {
          title = ln;
        } else if (!metric && metricRe.test(ln)) {
          metric = ln;
        } else if (!tag && (ln.indexOf('#') === 0 || ln.length <= 12) && ln !== title) {
          tag = ln;
        } else if (!author && ln.length <= 28 && ln !== title && ln !== metric) {
          author = ln;
        }
      }
      if (title && (metric || href || lines.length >= 2)) {
        pushItem(title, href, metric, author, tag);
      }
    }

    if (items.length < 15) {
      var links = document.querySelectorAll('a[href]');
      for (var m = 0; m < links.length && items.length < 90; m++) {
        var a = links[m];
        if (!a || a.offsetParent === null) continue;
        var lt = clean(a.innerText);
        if (lt.length >= 6 && lt.length <= 160) {
          var parentText = clean((a.parentElement && a.parentElement.innerText) || '');
          var met = metricRe.test(parentText) ? parentText.replace(lt, '').trim().slice(0, 96) : null;
          pushItem(lt, absUrl(a.getAttribute('href')), met, null, null);
        }
      }
    }

    var bodyText = clean((document.body && document.body.innerText) || '').slice(0, 10000);
    return JSON.stringify({
      sourceUrl: location.href || '',
      pageTitle: clean(document.title || ''),
      items: items,
      textExcerpt: bodyText
    });
  } catch (err) {
    return JSON.stringify({
      sourceUrl: location.href || '',
      pageTitle: document.title || '',
      items: [],
      textExcerpt: ''
    });
  }
})();"""

    @Serializable
    private data class RawDomCapture(
        val sourceUrl: String = "",
        val pageTitle: String = "",
        val items: List<TrendItem> = emptyList(),
        val textExcerpt: String = "",
    )

    fun parseEvaluateJavascriptResult(
        rawJsResult: String?,
        fallbackUrl: String,
        fallbackTitle: String,
        nicheNote: String? = null,
    ): CaptureTrendRequest {
        val unwrapped = unwrapJsString(rawJsResult)
        val parsed = runCatching {
            if (unwrapped.isNotBlank()) wireJson.decodeFromString<RawDomCapture>(unwrapped) else null
        }.getOrNull()

        val resolvedUrl = parsed?.sourceUrl?.trim()?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
            ?: fallbackUrl.trim()
        val resolvedTitle = parsed?.pageTitle?.trim()?.ifBlank { null }
            ?: fallbackTitle.trim().ifBlank { resolvedUrl }

        return CaptureTrendRequest(
            sourceUrl = resolvedUrl,
            pageTitle = resolvedTitle,
            nicheNote = nicheNote?.trim()?.takeIf { it.isNotEmpty() },
            items = parsed?.items.orEmpty(),
            textExcerpt = parsed?.textExcerpt.orEmpty().trim(),
        )
    }

    fun normalizeInputUrl(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val candidate = when {
            trimmed.startsWith("http://", ignoreCase = true) -> trimmed
            trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            trimmed.contains('.') && !trimmed.contains(' ') -> "https://$trimmed"
            else -> return null
        }
        return candidate
    }

    fun buildTrendAnalysisPrompt(
        summary: TrendSnapshotSummary,
        activePlanId: String? = null,
        activeFileName: String? = null,
    ): String {
        val label = summary.pageTitle.ifBlank { summary.sourceHost.ifBlank { summary.sourceUrl } }
        val nicheLine = summary.nicheNote?.takeIf { it.isNotBlank() }?.let { "目标垂类：$it\n" }.orEmpty()
        val sessionLine = if (!activePlanId.isNullOrBlank()) {
            val fileLabel = activeFileName?.takeIf { it.isNotBlank() } ?: activePlanId
            "\n当前已打开剪辑工程（$fileLabel，planId=$activePlanId）：拆解完选题与节奏蓝图后，请直接给出可映射到 video_plan 的剪辑方案建议。"
        } else {
            "\n请结合拆解出的节奏、前 3 秒钩子与字幕/转场落点，给出可直接套用到 Agclio video-edit 的剪辑蓝图。"
        }
        return "请使用 video-trend 工作流读取我刚在热点浏览器采集的本地快照（snapshotId=${summary.snapshotId}，来源：$label，共 ${summary.itemCount} 条）。\n" +
            nicheLine +
            "帮我筛出真正跑出异常热度的垂类爆款选题（过滤泛新闻热搜），提炼 2–3 个最值得拍的切入点和可复用的短视频结构蓝图；如快照信息不足再定向联网补全。" +
            sessionLine
    }

    private fun unwrapJsString(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed == "null" || trimmed == "undefined") return ""
        return if (trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            runCatching { wireJson.decodeFromString<String>(trimmed) }.getOrDefault(trimmed)
        } else {
            trimmed
        }
    }
}
