//! Built-in offline CC0 1.0 short-form video SFX catalog shared with Agent MCP (`video_session(action="list_sfx")`).
//! Audio assets are bundled directly in Android `core-video/src/main/assets/video_sfx/` and resolved
//! automatically by `Media3VideoEngine` / `VideoExportHost` via `assetId` without requiring `add_asset`.

use serde_json::{json, Value};

pub(super) struct BuiltinSfxEntry {
    pub asset_id: &'static str,
    pub title: &'static str,
    pub category: &'static str,
    pub duration_ms: u64,
    pub use_case: &'static str,
}

pub(super) const BUILTIN_SFX: &[BuiltinSfxEntry] = &[
    BuiltinSfxEntry { asset_id: "sfx_whoosh_soft", title: "柔和转场嗖声", category: "transition", duration_ms: 1417, use_case: "常规切镜、画面滑入" },
    BuiltinSfxEntry { asset_id: "sfx_whoosh_cinematic", title: "电影大转场嗖声", category: "transition", duration_ms: 2029, use_case: "章节切换、大景切近景" },
    BuiltinSfxEntry { asset_id: "sfx_swoosh_sharp", title: "利落甩镜划过", category: "transition", duration_ms: 2979, use_case: "快速甩镜、卡点切画" },
    BuiltinSfxEntry { asset_id: "sfx_swipe_ui", title: "轻巧卡片滑入", category: "transition", duration_ms: 840, use_case: "字幕条/图文卡片滑入" },
    BuiltinSfxEntry { asset_id: "sfx_riser_synth", title: "悬念拉升铺垫", category: "impact", duration_ms: 1301, use_case: "揭晓卖点、价格/结果前铺垫" },
    BuiltinSfxEntry { asset_id: "sfx_braam_hit", title: "低频重音冲击", category: "impact", duration_ms: 2110, use_case: "黄金 3 秒开场钩子、金句强调" },
    BuiltinSfxEntry { asset_id: "sfx_impact_punch", title: "干脆砸屏重击", category: "impact", duration_ms: 2108, use_case: "大标题砸出、核心利益点落点" },
    BuiltinSfxEntry { asset_id: "sfx_sting_dramatic", title: "戏剧反转重音", category: "impact", duration_ms: 1926, use_case: "反转/悬念/惊叹时刻" },
    BuiltinSfxEntry { asset_id: "sfx_scratch_stop", title: "唱片急停梗", category: "impact", duration_ms: 267, use_case: "搞笑吐槽、剧情急刹车反转" },
    BuiltinSfxEntry { asset_id: "sfx_pop_bubble", title: "气泡弹出", category: "pop_ui", duration_ms: 1109, use_case: "贴纸、表情包、花字弹出" },
    BuiltinSfxEntry { asset_id: "sfx_pop_tiny", title: "轻快小弹窗", category: "pop_ui", duration_ms: 1195, use_case: "关键词跳出、要点标号" },
    BuiltinSfxEntry { asset_id: "sfx_click_wood", title: "木质清脆点击", category: "pop_ui", duration_ms: 323, use_case: "勾选、选项切换、轻节奏点" },
    BuiltinSfxEntry { asset_id: "sfx_shutter_dslr", title: "单反相机快门", category: "pop_ui", duration_ms: 1069, use_case: "定格画面、拍照闪白转场" },
    BuiltinSfxEntry { asset_id: "sfx_keyboard_type", title: "轻柔键盘打字", category: "pop_ui", duration_ms: 3509, use_case: "逐字说明、干货清单展示" },
    BuiltinSfxEntry { asset_id: "sfx_chime_notify", title: "重点提示叮咚", category: "chime", duration_ms: 753, use_case: "重要提醒、核心知识点" },
    BuiltinSfxEntry { asset_id: "sfx_chime_success", title: "上扬成功叮咚", category: "chime", duration_ms: 1539, use_case: "前后对比变好、福利到手" },
    BuiltinSfxEntry { asset_id: "sfx_logo_glass", title: "玻璃清透揭晓", category: "chime", duration_ms: 1908, use_case: "品牌露标、清新收尾" },
    BuiltinSfxEntry { asset_id: "sfx_logo_shimmer", title: "星光闪亮揭晓", category: "chime", duration_ms: 1939, use_case: "变装高光、颜值/成品亮相" },
];

pub(super) fn list_sfx_payload(category_filter: Option<&str>) -> Value {
    let filter = category_filter
        .map(|s| s.trim().to_lowercase())
        .filter(|s| !s.is_empty());
    let items: Vec<Value> = BUILTIN_SFX
        .iter()
        .filter(|e| filter.as_deref().is_none_or(|c| e.category == c))
        .map(|e| {
            json!({
                "assetId": e.asset_id,
                "title": e.title,
                "category": e.category,
                "durationMs": e.duration_ms,
                "useCase": e.use_case,
            })
        })
        .collect();
    json!({
        "license": "CC0-1.0",
        "count": items.len(),
        "usage": "Use any assetId directly in video_plan(addAudioTracks=[{clipId, assetId, role:'sfx', outStartMs, volume:0.85, fadeInMs:0, fadeOutMs:60, duckUnderSpeech:false, wordAnchor?}]) without calling add_asset.",
        "sfx": items,
    })
}
