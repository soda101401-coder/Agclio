//! Curated MIT-licensed online 3D sticker catalog (Microsoft Fluent Emoji 3D) shared with
//! Agent MCP (`video_session(action="list_stickers")`).
//!
//! Stickers are NOT bundled into the APK; Android lazily downloads and caches PNGs on demand
//! under `filesDir/video-stickers/<assetId>.png` via multi-CDN fallback (`cdn.jsdelivr.net`,
//! `fastly.jsdelivr.net`, `raw.githubusercontent.com`) whenever previewed, tapped, or exported.

use serde_json::{json, Value};

pub(super) const FLUENT_EMOJI_COMMIT: &str = "1ffb34c752ecf5d402f04cfb4b392c77f57c54bc";

pub(super) struct CatalogStickerEntry {
    pub asset_id: &'static str,
    pub title: &'static str,
    pub category: &'static str,
    pub tags: &'static [&'static str],
    pub use_case: &'static str,
    pub encoded_path: &'static str,
}

pub(super) const CATALOG_STICKERS: &[CatalogStickerEntry] = &[
    // 遮脸表情 (face_cover)
    CatalogStickerEntry {
        asset_id: "sticker_cool",
        title: "墨镜酷脸",
        category: "face_cover",
        tags: &["遮脸", "墨镜", "酷", "帅", "表情"],
        use_case: "遮挡路人人脸、装酷高光瞬间",
        encoded_path: "assets/Smiling%20face%20with%20sunglasses/3D/smiling_face_with_sunglasses_3d.png",
    },
    CatalogStickerEntry {
        asset_id: "sticker_joy",
        title: "笑哭",
        category: "face_cover",
        tags: &["遮脸", "搞笑", "笑哭", "吐槽", "表情"],
        use_case: "搞笑反转、社死现场、趣味遮脸",
        encoded_path: "assets/Face%20with%20tears%20of%20joy/3D/face_with_tears_of_joy_3d.png",
    },
    CatalogStickerEntry {
        asset_id: "sticker_heart_eyes",
        title: "花痴爱心眼",
        category: "face_cover",
        tags: &["遮脸", "心动", "种草", "喜欢", "表情"],
        use_case: "好物种草、心动瞬间、颜值夸赞",
        encoded_path: "assets/Smiling%20face%20with%20heart-eyes/3D/smiling_face_with_heart-eyes_3d.png",
    },
    CatalogStickerEntry {
        asset_id: "sticker_star_struck",
        title: "星星眼惊艳",
        category: "face_cover",
        tags: &["遮脸", "惊艳", "哇塞", "安利", "表情"],
        use_case: "成品亮相、惊喜开箱、强烈推荐",
        encoded_path: "assets/Star-struck/3D/star-struck_3d.png",
    },
    CatalogStickerEntry {
        asset_id: "sticker_cat",
        title: "萌猫头",
        category: "face_cover",
        tags: &["遮脸", "猫", "可爱", "宠物", "萌"],
        use_case: "可爱遮脸、萌宠日常、Vlog 装饰",
        encoded_path: "assets/Cat%20face/3D/cat_face_3d.png",
    },
    CatalogStickerEntry {
        asset_id: "sticker_dog",
        title: "乖巧小狗",
        category: "face_cover",
        tags: &["遮脸", "狗", "可爱", "宠物", "萌"],
        use_case: "遮路人人脸、日常搞笑、宠物出镜",
        encoded_path: "assets/Dog%20face/3D/dog_face_3d.png",
    },
    CatalogStickerEntry {
        asset_id: "sticker_bear",
        title: "小熊头",
        category: "face_cover",
        tags: &["遮脸", "熊", "治愈", "可爱", "萌"],
        use_case: "温柔 Vlog 遮脸、治愈系角落装饰",
        encoded_path: "assets/Bear/3D/bear_3d.png",
    },
    CatalogStickerEntry {
        asset_id: "sticker_panda",
        title: "国宝熊猫",
        category: "face_cover",
        tags: &["遮脸", "熊猫", "可爱", "萌"],
        use_case: "趣味遮脸、国风或日常休闲画面",
        encoded_path: "assets/Panda/3D/panda_3d.png",
    },
    // 花草云朵 (nature)
    CatalogStickerEntry {
        asset_id: "sticker_blossom",
        title: "樱花",
        category: "nature",
        tags: &["花", "樱花", "粉色", "春天", "唯美"],
        use_case: "春日 Vlog、甜美氛围、角落点缀",
        encoded_path: "assets/Cherry%20blossom/3D/cherry_blossom_3d.png",
    },
    CatalogStickerEntry {
        asset_id: "sticker_sunflower",
        title: "向日葵",
        category: "nature",
        tags: &["花", "向日葵", "阳光", "正能量", "夏天"],
        use_case: "元气日常、户外旅行、暖色调装饰",
        encoded_path: "assets/Sunflower/3D/sunflower_3d.png",
    },
    CatalogStickerEntry {
        asset_id: "sticker_rose",
        title: "红玫瑰",
        category: "nature",
        tags: &["花", "玫瑰", "浪漫", "约会"],
        use_case: "情感恋爱、精致穿搭、浪漫氛围",
        encoded_path: "assets/Rose/3D/rose_3d.png",
    },
    CatalogStickerEntry {
        asset_id: "sticker_clover",
        title: "四叶草",
        category: "nature",
        tags: &["草", "叶子", "幸运", "清新", "植物"],
        use_case: "好运祈愿、清新绿意点缀",
        encoded_path: "assets/Four%20leaf%20clover/3D/four_leaf_clover_3d.png",
    },
    CatalogStickerEntry {
        asset_id: "sticker_seedling",
        title: "小嫩芽",
        category: "nature",
        tags: &["草", "发芽", "成长", "可爱", "植物"],
        use_case: "新手入门、成长打卡、可爱头顶点缀",
        encoded_path: "assets/Seedling/3D/seedling_3d.png",
    },
    CatalogStickerEntry {
        asset_id: "sticker_cloud",
        title: "软萌云朵",
        category: "nature",
        tags: &["云", "云朵", "天空", "治愈", "天气"],
        use_case: "天空留白装饰、治愈系 Vlog、字幕配饰",
        encoded_path: "assets/Cloud/3D/cloud_3d.png",
    },
    CatalogStickerEntry {
        asset_id: "sticker_sun",
        title: "小太阳",
        category: "nature",
        tags: &["太阳", "晴天", "温暖", "天气"],
        use_case: "早安打卡、出游晴天、明亮开场",
        encoded_path: "assets/Sun/3D/sun_3d.png",
    },
    CatalogStickerEntry {
        asset_id: "sticker_rainbow",
        title: "彩虹",
        category: "nature",
        tags: &["彩虹", "天气", "好心情", "氛围"],
        use_case: "好心情转场、旅行风景点缀",
        encoded_path: "assets/Rainbow/3D/rainbow_3d.png",
    },
    // 帅哥美女 (people)
    CatalogStickerEntry {
        asset_id: "sticker_man",
        title: "阳光帅哥",
        category: "people",
        tags: &["帅哥", "男生", "人物", "头像", "遮脸"],
        use_case: "男生出镜遮脸、人物角色标识",
        encoded_path: "assets/Man/Default/3D/man_3d_default.png",
    },
    CatalogStickerEntry {
        asset_id: "sticker_woman",
        title: "气质美女",
        category: "people",
        tags: &["美女", "女生", "人物", "头像", "遮脸"],
        use_case: "女生出镜遮脸、人物角色标识",
        encoded_path: "assets/Woman/Default/3D/woman_3d_default.png",
    },
    CatalogStickerEntry {
        asset_id: "sticker_prince",
        title: "皇冠帅哥",
        category: "people",
        tags: &["帅哥", "王子", "皇冠", "主角", "人物"],
        use_case: "主角光环、高光登场、趣味封神",
        encoded_path: "assets/Prince/Default/3D/prince_3d_default.png",
    },
    CatalogStickerEntry {
        asset_id: "sticker_princess",
        title: "皇冠美女",
        category: "people",
        tags: &["美女", "公主", "皇冠", "主角", "人物"],
        use_case: "精致变装、高光主角、可爱装饰",
        encoded_path: "assets/Princess/Default/3D/princess_3d_default.png",
    },
    // 情绪标记 (accent)
    CatalogStickerEntry {
        asset_id: "sticker_fire",
        title: "爆火",
        category: "accent",
        tags: &["火", "热门", "高能", "爆款", "强调"],
        use_case: "核心卖点强调、高能片段提示",
        encoded_path: "assets/Fire/3D/fire_3d.png",
    },
    CatalogStickerEntry {
        asset_id: "sticker_sparkles",
        title: "闪耀星光",
        category: "accent",
        tags: &["星光", "闪亮", "高光", "变装", "装饰"],
        use_case: "颜值特写、成品展示、氛围提亮",
        encoded_path: "assets/Sparkles/3D/sparkles_3d.png",
    },
    CatalogStickerEntry {
        asset_id: "sticker_thumbs_up",
        title: "点赞推荐",
        category: "accent",
        tags: &["点赞", "推荐", "靠谱", "引导"],
        use_case: "结尾引导点赞、好评认证",
        encoded_path: "assets/Thumbs%20up/Default/3D/thumbs_up_3d_default.png",
    },
    CatalogStickerEntry {
        asset_id: "sticker_heart",
        title: "红心",
        category: "accent",
        tags: &["爱心", "喜欢", "比心", "心动"],
        use_case: "情感表达、喜爱强调、柔和装饰",
        encoded_path: "assets/Red%20heart/3D/red_heart_3d.png",
    },
    CatalogStickerEntry {
        asset_id: "sticker_exclamation",
        title: "重点感叹",
        category: "accent",
        tags: &["重点", "警告", "注意", "避坑", "强调"],
        use_case: "避坑提醒、关键知识点敲黑板",
        encoded_path: "assets/Red%20exclamation%20mark/3D/red_exclamation_mark_3d.png",
    },
    CatalogStickerEntry {
        asset_id: "sticker_100",
        title: "满分 100",
        category: "accent",
        tags: &["满分", "强烈推荐", "干货", "认证"],
        use_case: "高分测评、干货总结、品质背书",
        encoded_path: "assets/Hundred%20points/3D/hundred_points_3d.png",
    },
];

fn primary_cdn_url(encoded_path: &str) -> String {
    format!(
        "https://cdn.jsdelivr.net/gh/microsoft/fluentui-emoji@{FLUENT_EMOJI_COMMIT}/{encoded_path}"
    )
}

pub(super) fn list_stickers_payload(
    category_filter: Option<&str>,
    query_filter: Option<&str>,
) -> Value {
    let cat = category_filter
        .map(|s| s.trim().to_lowercase())
        .filter(|s| !s.is_empty());
    let q = query_filter
        .map(|s| s.trim().to_lowercase())
        .filter(|s| !s.is_empty());

    let items: Vec<Value> = CATALOG_STICKERS
        .iter()
        .filter(|e| {
            let cat_ok = cat.as_deref().is_none_or(|c| e.category == c);
            let q_ok = match q.as_deref() {
                Some(needle) => {
                    e.title.to_lowercase().contains(needle)
                        || e.asset_id.to_lowercase().contains(needle)
                        || e.use_case.to_lowercase().contains(needle)
                        || e.tags.iter().any(|t| t.to_lowercase().contains(needle))
                }
                None => true,
            };
            cat_ok && q_ok
        })
        .map(|e| {
            json!({
                "assetId": e.asset_id,
                "title": e.title,
                "category": e.category,
                "tags": e.tags,
                "useCase": e.use_case,
                "previewUrl": primary_cdn_url(e.encoded_path),
            })
        })
        .collect();

    json!({
        "license": "MIT",
        "source": "microsoft/fluentui-emoji",
        "count": items.len(),
        "usage": "Pass any assetId (sticker_*) directly in video_plan(addOverlays=[{overlayId:'stk_1', kind:'sticker', text:'', assetId:'sticker_cool', outStartMs:1000, outEndMs:3500, x:0.5, y:0.35, scale:0.26, entranceAnim:'pop'}]) without calling add_asset — Android automatically downloads and caches the transparent 3D PNG on demand before preview/export.",
        "stickers": items,
    })
}
