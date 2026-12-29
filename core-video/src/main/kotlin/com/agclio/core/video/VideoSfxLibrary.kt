package com.agclio.core.video

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.FileOutputStream

enum class SfxCategory(val labelZh: String) {
    TRANSITION("转场"),
    POP_UI("弹窗/点击"),
    IMPACT("重音/反转"),
    CHIME("叮咚/氛围"),
}

data class BuiltinSfx(
    val assetId: String,
    val titleZh: String,
    val category: SfxCategory,
    val durationMs: Long,
    val useCase: String,
) {
    val assetFileName: String get() = "$assetId.wav"
}

/**
 * Curated offline CC0 1.0 (Public Domain) short-form video SFX library bundled under
 * `assets/video_sfx/` (24 kHz mono 16-bit PCM WAV, zero network dependency, commercially safe).
 */
object VideoSfxLibrary {
    private const val ASSETS_DIR = "video_sfx"

    val BUILTIN_SFX: List<BuiltinSfx> = listOf(
        BuiltinSfx("sfx_whoosh_soft", "柔和转场嗖声", SfxCategory.TRANSITION, 1417L, "常规切镜、画面滑入"),
        BuiltinSfx("sfx_whoosh_cinematic", "电影大转场嗖声", SfxCategory.TRANSITION, 2029L, "章节切换、大景切近景"),
        BuiltinSfx("sfx_swoosh_sharp", "利落甩镜划过", SfxCategory.TRANSITION, 2979L, "快速甩镜、卡点切画"),
        BuiltinSfx("sfx_swipe_ui", "轻巧卡片滑入", SfxCategory.TRANSITION, 840L, "字幕条/图文卡片滑入"),
        BuiltinSfx("sfx_riser_synth", "悬念拉升铺垫", SfxCategory.IMPACT, 1301L, "揭晓卖点、价格/结果前铺垫"),
        BuiltinSfx("sfx_braam_hit", "低频重音冲击", SfxCategory.IMPACT, 2110L, "黄金 3 秒开场钩子、金句强调"),
        BuiltinSfx("sfx_impact_punch", "干脆砸屏重击", SfxCategory.IMPACT, 2108L, "大标题砸出、核心利益点落点"),
        BuiltinSfx("sfx_sting_dramatic", "戏剧反转重音", SfxCategory.IMPACT, 1926L, "反转/悬念/惊叹时刻"),
        BuiltinSfx("sfx_scratch_stop", "唱片急停梗", SfxCategory.IMPACT, 267L, "搞笑吐槽、剧情急刹车反转"),
        BuiltinSfx("sfx_pop_bubble", "气泡弹出", SfxCategory.POP_UI, 1109L, "贴纸、表情包、花字弹出"),
        BuiltinSfx("sfx_pop_tiny", "轻快小弹窗", SfxCategory.POP_UI, 1195L, "关键词跳出、要点标号"),
        BuiltinSfx("sfx_click_wood", "木质清脆点击", SfxCategory.POP_UI, 323L, "勾选、选项切换、轻节奏点"),
        BuiltinSfx("sfx_shutter_dslr", "单反相机快门", SfxCategory.POP_UI, 1069L, "定格画面、拍照闪白转场"),
        BuiltinSfx("sfx_keyboard_type", "轻柔键盘打字", SfxCategory.POP_UI, 3509L, "逐字说明、干货清单展示"),
        BuiltinSfx("sfx_chime_notify", "重点提示叮咚", SfxCategory.CHIME, 753L, "重要提醒、核心知识点"),
        BuiltinSfx("sfx_chime_success", "上扬成功叮咚", SfxCategory.CHIME, 1539L, "前后对比变好、福利到手"),
        BuiltinSfx("sfx_logo_glass", "玻璃清透揭晓", SfxCategory.CHIME, 1908L, "品牌露标、清新收尾"),
        BuiltinSfx("sfx_logo_shimmer", "星光闪亮揭晓", SfxCategory.CHIME, 1939L, "变装高光、颜值/成品亮相"),
    )

    private val byId: Map<String, BuiltinSfx> = BUILTIN_SFX.associateBy { it.assetId }

    fun findById(assetId: String): BuiltinSfx? = byId[assetId.trim()]

    fun isBuiltinSfxId(assetId: String): Boolean = byId.containsKey(assetId.trim())

    /**
     * Lazily copies the bundled CC0 WAV into `filesDir/video_imports/builtin_sfx/` (inside
     * [VideoSourceAccess]'s approved local import root) and returns its durable `file://` [Uri].
     */
    fun resolveUriIfBuiltin(context: Context, assetId: String): Uri? {
        val item = findById(assetId) ?: return null
        return Uri.fromFile(materializeToFile(context, item))
    }

    fun materializeToFile(context: Context, item: BuiltinSfx): File {
        val appContext = context.applicationContext
        val dir = File(File(appContext.filesDir, "video_imports"), "builtin_sfx").apply { mkdirs() }
        val target = File(dir, item.assetFileName)
        if (target.isFile && target.length() > 44L) {
            return target
        }
        val partial = File(dir, "${item.assetId}_${System.nanoTime()}.part")
        var ok = false
        try {
            appContext.assets.open("$ASSETS_DIR/${item.assetFileName}").use { input ->
                FileOutputStream(partial).use { output ->
                    input.copyTo(output, 16 * 1024)
                }
            }
            if (target.exists()) target.delete()
            check(partial.renameTo(target)) { "无法解包内置音效 ${item.assetId}" }
            ok = true
            return target
        } finally {
            if (!ok) runCatching { partial.delete() }
        }
    }
}
