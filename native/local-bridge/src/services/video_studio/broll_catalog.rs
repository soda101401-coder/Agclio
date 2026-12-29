//! Wikimedia Commons B-roll catalog shared by Agent MCP `video_session(action="search_broll")`.
//! Live Pexels and Pixabay results are resolved by provider ID on Android.

use super::*;
use std::time::Duration;

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct BrollConfigFile {
    #[serde(default)]
    pexels_api_key: String,
    #[serde(default)]
    pixabay_api_key: String,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct BrollCatalogItem {
    pub asset_id: String,
    pub title: String,
    pub category: String,
    pub kind: String,
    pub tags: Vec<String>,
    pub thumbnail_url: String,
    pub download_url: String,
    pub width: u32,
    pub height: u32,
    pub duration_ms: u64,
    pub source: String,
    pub license: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub source_page_url: Option<String>,
}

pub(super) struct StaticBrollEntry {
    pub(super) asset_id: &'static str,
    pub(super) title: &'static str,
    category: &'static str,
    tags: &'static [&'static str],
    thumbnail_url: &'static str,
    download_url: &'static str,
    pub(super) width: u32,
    pub(super) height: u32,
    source: &'static str,
    license: &'static str,
    source_page_url: Option<&'static str>,
}

/// Curated Wikimedia Commons stills with per-file source and license.
/// An edit registers referenced IDs in its new snapshot.
pub(super) const CURATED_BROLL: &[StaticBrollEntry] = &[
    // 城市生活 (city_life)
    StaticBrollEntry {
        asset_id: "broll_city_night",
        title: "霓虹都市夜景",
        category: "city_life",
        tags: &["城市", "夜景", "霓虹", "city", "night", "urban", "street"],
        thumbnail_url: "https://thumb.wikimedia.org/wikipedia/commons/thumb/b/b2/Skyscrapers_of_Shinjuku_2009_January.jpg/330px-Skyscrapers_of_Shinjuku_2009_January.jpg",
        download_url: "https://upload.wikimedia.org/wikipedia/commons/b/b2/Skyscrapers_of_Shinjuku_2009_January.jpg",
        width: 2560,
        height: 1364,
        source: "Wikimedia Commons · Morio",
        license: "CC BY-SA 3.0",
        source_page_url: Some("https://commons.wikimedia.org/wiki/File:Skyscrapers_of_Shinjuku_2009_January.jpg"),
    },
    StaticBrollEntry {
        asset_id: "broll_city_skyline",
        title: "黄金时刻天际线",
        category: "city_life",
        tags: &["城市", "天际线", "日落", "skyline", "sunset", "finance", "business"],
        thumbnail_url: "https://thumb.wikimedia.org/wikipedia/commons/thumb/4/47/New_york_times_square-terabass.jpg/330px-New_york_times_square-terabass.jpg",
        download_url: "https://thumb.wikimedia.org/wikipedia/commons/thumb/4/47/New_york_times_square-terabass.jpg/1280px-New_york_times_square-terabass.jpg",
        width: 1280,
        height: 853,
        source: "Wikimedia Commons · Terabass (Oto Godfrey)",
        license: "CC BY-SA 3.0",
        source_page_url: Some("https://commons.wikimedia.org/wiki/File:New_york_times_square-terabass.jpg"),
    },
    StaticBrollEntry {
        asset_id: "broll_city_traffic",
        title: "城市车流延时感",
        category: "city_life",
        tags: &["车流", "马路", "节奏", "通勤", "traffic", "road", "commute"],
        thumbnail_url: "https://thumb.wikimedia.org/wikipedia/commons/thumb/e/e6/Shibuya_Crossing_%28181547621%29.jpeg/330px-Shibuya_Crossing_%28181547621%29.jpeg",
        download_url: "https://upload.wikimedia.org/wikipedia/commons/e/e6/Shibuya_Crossing_%28181547621%29.jpeg",
        width: 2048,
        height: 1356,
        source: "Wikimedia Commons · Takuya Matsuyama",
        license: "CC BY 3.0",
        source_page_url: Some("https://commons.wikimedia.org/wiki/File:Shibuya_Crossing_%28181547621%29.jpeg"),
    },
    // 科技办公 (tech_work)
    StaticBrollEntry {
        asset_id: "broll_tech_desk",
        title: "极简桌面办公",
        category: "tech_work",
        tags: &["办公", "电脑", "桌面", "效率", "desk", "laptop", "work", "office"],
        thumbnail_url: "https://thumb.wikimedia.org/wikipedia/commons/thumb/1/11/Macbook_Pro_On_Desk_%2828217827677%29.jpg/330px-Macbook_Pro_On_Desk_%2828217827677%29.jpg",
        download_url: "https://thumb.wikimedia.org/wikipedia/commons/thumb/1/11/Macbook_Pro_On_Desk_%2828217827677%29.jpg/1280px-Macbook_Pro_On_Desk_%2828217827677%29.jpg",
        width: 1280,
        height: 768,
        source: "Wikimedia Commons · rawpixel",
        license: "CC0 1.0",
        source_page_url: Some("https://commons.wikimedia.org/wiki/File:Macbook_Pro_On_Desk_%2828217827677%29.jpg"),
    },
    StaticBrollEntry {
        asset_id: "broll_tech_code",
        title: "代码与开发屏幕",
        category: "tech_work",
        tags: &["代码", "编程", "AI", "科技", "code", "programming", "developer", "tech"],
        thumbnail_url: "https://thumb.wikimedia.org/wikipedia/commons/thumb/e/ef/Programming_code.jpg/330px-Programming_code.jpg",
        download_url: "https://thumb.wikimedia.org/wikipedia/commons/thumb/e/ef/Programming_code.jpg/1280px-Programming_code.jpg",
        width: 1280,
        height: 960,
        source: "Wikimedia Commons · Martin Vorel",
        license: "CC BY-SA 4.0",
        source_page_url: Some("https://commons.wikimedia.org/wiki/File:Programming_code.jpg"),
    },
    StaticBrollEntry {
        asset_id: "broll_tech_server",
        title: "数据中心机房",
        category: "tech_work",
        tags: &["算力", "服务器", "AI", "云计算", "server", "datacenter", "cloud"],
        thumbnail_url: "https://thumb.wikimedia.org/wikipedia/commons/thumb/b/b3/Datacenter_Server_Racks_%2822370909788%29.jpg/330px-Datacenter_Server_Racks_%2822370909788%29.jpg",
        download_url: "https://thumb.wikimedia.org/wikipedia/commons/thumb/b/b3/Datacenter_Server_Racks_%2822370909788%29.jpg/1280px-Datacenter_Server_Racks_%2822370909788%29.jpg",
        width: 1280,
        height: 853,
        source: "Wikimedia Commons · Carl Lender",
        license: "CC BY 2.0",
        source_page_url: Some("https://commons.wikimedia.org/wiki/File:Datacenter_Server_Racks_%2822370909788%29.jpg"),
    },
    // 自然空镜 (nature_mood)
    StaticBrollEntry {
        asset_id: "broll_nature_mountain",
        title: "晨雾雪山日出",
        category: "nature_mood",
        tags: &["山脉", "日出", "治愈", "旅行", "mountain", "sunrise", "nature", "travel"],
        thumbnail_url: "https://thumb.wikimedia.org/wikipedia/commons/thumb/e/e7/Everest_North_Face_toward_Base_Camp_Tibet_Luca_Galuzzi_2006.jpg/330px-Everest_North_Face_toward_Base_Camp_Tibet_Luca_Galuzzi_2006.jpg",
        download_url: "https://upload.wikimedia.org/wikipedia/commons/e/e7/Everest_North_Face_toward_Base_Camp_Tibet_Luca_Galuzzi_2006.jpg",
        width: 2000,
        height: 1333,
        source: "Wikimedia Commons · Luca Galuzzi",
        license: "CC BY-SA 2.5",
        source_page_url: Some("https://commons.wikimedia.org/wiki/File:Everest_North_Face_toward_Base_Camp_Tibet_Luca_Galuzzi_2006.jpg"),
    },
    StaticBrollEntry {
        asset_id: "broll_nature_ocean",
        title: "海浪与晚霞海岸",
        category: "nature_mood",
        tags: &["大海", "海浪", "治愈", "松弛感", "ocean", "sea", "beach", "sunset"],
        thumbnail_url: "https://thumb.wikimedia.org/wikipedia/commons/thumb/1/1c/Sunset_over_the_Pacific_Ocean.jpg/250px-Sunset_over_the_Pacific_Ocean.jpg",
        download_url: "https://thumb.wikimedia.org/wikipedia/commons/thumb/1/1c/Sunset_over_the_Pacific_Ocean.jpg/1920px-Sunset_over_the_Pacific_Ocean.jpg",
        width: 1920,
        height: 2400,
        source: "Wikimedia Commons · Antoine Imbert",
        license: "CC BY 2.0",
        source_page_url: Some("https://commons.wikimedia.org/wiki/File:Sunset_over_the_Pacific_Ocean.jpg"),
    },
    StaticBrollEntry {
        asset_id: "broll_nature_forest",
        title: "林间阳光光束",
        category: "nature_mood",
        tags: &["森林", "阳光", "清新", "自然", "forest", "trees", "sunlight", "green"],
        thumbnail_url: "https://thumb.wikimedia.org/wikipedia/commons/thumb/9/9a/Sunlight_in_the_forest.jpg/330px-Sunlight_in_the_forest.jpg",
        download_url: "https://thumb.wikimedia.org/wikipedia/commons/thumb/9/9a/Sunlight_in_the_forest.jpg/1280px-Sunlight_in_the_forest.jpg",
        width: 1280,
        height: 960,
        source: "Wikimedia Commons · Antoloji",
        license: "CC BY-SA 4.0",
        source_page_url: Some("https://commons.wikimedia.org/wiki/File:Sunlight_in_the_forest.jpg"),
    },
    // 美食咖啡 (food_coffee)
    StaticBrollEntry {
        asset_id: "broll_food_coffee",
        title: "手冲拉花咖啡",
        category: "food_coffee",
        tags: &["咖啡", "拿铁", "探店", "早八", "coffee", "latte", "cafe", "drink"],
        thumbnail_url: "https://thumb.wikimedia.org/wikipedia/commons/thumb/4/45/A_small_cup_of_coffee.JPG/330px-A_small_cup_of_coffee.JPG",
        download_url: "https://upload.wikimedia.org/wikipedia/commons/4/45/A_small_cup_of_coffee.JPG",
        width: 1600,
        height: 1200,
        source: "Wikimedia Commons · Julius Schorzman",
        license: "CC BY-SA 2.0",
        source_page_url: Some("https://commons.wikimedia.org/wiki/File:A_small_cup_of_coffee.JPG"),
    },
    StaticBrollEntry {
        asset_id: "broll_food_brunch",
        title: "精致早午餐拼盘",
        category: "food_coffee",
        tags: &["美食", "早午餐", "探店", "种草", "food", "brunch", "meal", "breakfast"],
        thumbnail_url: "https://thumb.wikimedia.org/wikipedia/commons/thumb/6/6d/Good_Food_Display_-_NCI_Visuals_Online.jpg/330px-Good_Food_Display_-_NCI_Visuals_Online.jpg",
        download_url: "https://thumb.wikimedia.org/wikipedia/commons/thumb/6/6d/Good_Food_Display_-_NCI_Visuals_Online.jpg/1280px-Good_Food_Display_-_NCI_Visuals_Online.jpg",
        width: 1280,
        height: 853,
        source: "Wikimedia Commons · National Cancer Institute",
        license: "Public domain (US federal work)",
        source_page_url: Some("https://commons.wikimedia.org/wiki/File:Good_Food_Display_-_NCI_Visuals_Online.jpg"),
    },
    StaticBrollEntry {
        asset_id: "broll_food_tea",
        title: "中式茶饮静物",
        category: "food_coffee",
        tags: &["茶", "饮品", "国风", "放松", "tea", "cup", "relax"],
        thumbnail_url: "https://thumb.wikimedia.org/wikipedia/commons/thumb/d/d3/Longjing_tea_steeping_in_gaiwan.jpg/500px-Longjing_tea_steeping_in_gaiwan.jpg",
        download_url: "https://thumb.wikimedia.org/wikipedia/commons/thumb/d/d3/Longjing_tea_steeping_in_gaiwan.jpg/1280px-Longjing_tea_steeping_in_gaiwan.jpg",
        width: 1280,
        height: 1280,
        source: "Wikimedia Commons · Difference engine",
        license: "CC BY-SA 4.0",
        source_page_url: Some("https://commons.wikimedia.org/wiki/File:Longjing_tea_steeping_in_gaiwan.jpg"),
    },
];

fn load_config(store_dir: &Path) -> BrollConfigFile {
    let mut cfg = fs::read(store_dir.join("broll_config.json"))
        .ok()
        .and_then(|bytes| serde_json::from_slice::<BrollConfigFile>(&bytes).ok())
        .unwrap_or_default();
    if cfg.pexels_api_key.trim().is_empty() {
        if let Ok(k) = std::env::var("PEXELS_API_KEY") {
            cfg.pexels_api_key = k.trim().to_owned();
        }
    }
    if cfg.pixabay_api_key.trim().is_empty() {
        if let Ok(k) = std::env::var("PIXABAY_API_KEY") {
            cfg.pixabay_api_key = k.trim().to_owned();
        }
    }
    cfg
}

async fn search_pexels(
    api_key: &str,
    query: &str,
    media_type: &str,
    orientation: Option<&str>,
    limit: usize,
) -> Vec<BrollCatalogItem> {
    let Ok(client) = reqwest::Client::builder()
        .timeout(Duration::from_secs(10))
        .build()
    else {
        return Vec::new();
    };
    let per_page = limit.clamp(1, 12);
    let mut out = Vec::new();

    if media_type != "image" {
        let mut req = client
            .get("https://api.pexels.com/videos/search")
            .header("Authorization", api_key)
            .query(&[("query", query), ("per_page", &per_page.to_string())]);
        if let Some(ori) = orientation.filter(|s| !s.is_empty()) {
            req = req.query(&[("orientation", ori)]);
        }
        if let Ok(resp) = req.send().await {
            if let Ok(body) = resp.json::<Value>().await {
                if let Some(videos) = body.get("videos").and_then(Value::as_array) {
                    for v in videos {
                        let id = v.get("id").and_then(Value::as_u64).unwrap_or(0);
                        let duration_s = v.get("duration").and_then(Value::as_u64).unwrap_or(4);
                        let thumb = v.get("image").and_then(Value::as_str).unwrap_or_default();
                        let best_file = v
                            .get("video_files")
                            .and_then(Value::as_array)
                            .and_then(|files| {
                                files
                                    .iter()
                                    .filter(|f| {
                                        f.get("file_type")
                                            .and_then(Value::as_str)
                                            .is_some_and(|ft| ft.contains("mp4"))
                                    })
                                    .min_by_key(|f| {
                                        let w = f.get("width").and_then(Value::as_u64).unwrap_or(1920);
                                        w.abs_diff(1080)
                                    })
                            });
                        if let Some(file) = best_file {
                            let link = file.get("link").and_then(Value::as_str).unwrap_or_default();
                            let w = file.get("width").and_then(Value::as_u64).unwrap_or(1080) as u32;
                            let h = file.get("height").and_then(Value::as_u64).unwrap_or(1920) as u32;
                            if !link.is_empty() && id > 0 {
                                out.push(BrollCatalogItem {
                                    asset_id: format!("broll_pexels_v_{id}"),
                                    title: format!("Pexels · {query} #{id}"),
                                    category: "stock".to_owned(),
                                    kind: "video".to_owned(),
                                    tags: vec![query.to_owned(), "pexels".to_owned(), "video".to_owned()],
                                    thumbnail_url: thumb.to_owned(),
                                    download_url: link.to_owned(),
                                    width: w,
                                    height: h,
                                    duration_ms: duration_s * 1000,
                                    source: "Pexels".to_owned(),
                                    license: "Pexels License".to_owned(),
                                    source_page_url: None,
                                });
                            }
                        }
                    }
                }
            }
        }
    }

    if media_type == "image" || (media_type == "all" && out.len() < per_page) {
        let mut req = client
            .get("https://api.pexels.com/v1/search")
            .header("Authorization", api_key)
            .query(&[("query", query), ("per_page", &per_page.to_string())]);
        if let Some(ori) = orientation.filter(|s| !s.is_empty()) {
            req = req.query(&[("orientation", ori)]);
        }
        if let Ok(resp) = req.send().await {
            if let Ok(body) = resp.json::<Value>().await {
                if let Some(photos) = body.get("photos").and_then(Value::as_array) {
                    for p in photos {
                        let id = p.get("id").and_then(Value::as_u64).unwrap_or(0);
                        let alt = p.get("alt").and_then(Value::as_str).unwrap_or(query);
                        let src = p.get("src");
                        let thumb = src
                            .and_then(|s| s.get("medium"))
                            .and_then(Value::as_str)
                            .unwrap_or_default();
                        let full = src
                            .and_then(|s| s.get("large2x").or_else(|| s.get("large")))
                            .and_then(Value::as_str)
                            .unwrap_or_default();
                        let w = p.get("width").and_then(Value::as_u64).unwrap_or(1920) as u32;
                        let h = p.get("height").and_then(Value::as_u64).unwrap_or(1280) as u32;
                        if !full.is_empty() && id > 0 {
                            out.push(BrollCatalogItem {
                                asset_id: format!("broll_pexels_p_{id}"),
                                title: if alt.trim().is_empty() {
                                    format!("Pexels · {query} #{id}")
                                } else {
                                    alt.trim().to_owned()
                                },
                                category: "stock".to_owned(),
                                kind: "image".to_owned(),
                                tags: vec![query.to_owned(), "pexels".to_owned(), "image".to_owned()],
                                thumbnail_url: thumb.to_owned(),
                                download_url: full.to_owned(),
                                width: w,
                                height: h,
                                duration_ms: 3000,
                                source: "Pexels".to_owned(),
                                license: "Pexels License".to_owned(),
                                source_page_url: None,
                            });
                        }
                    }
                }
            }
        }
    }

    out.truncate(limit);
    out
}

pub(super) async fn search_broll_payload(
    state: &VideoStudioState,
    query: Option<&str>,
    category: Option<&str>,
    media_type: Option<&str>,
    orientation: Option<&str>,
    limit: usize,
) -> Value {
    let limit = limit.clamp(1, 20);
    let q_raw = query.map(str::trim).filter(|s| !s.is_empty());
    let cat_filter = category
        .map(|s| s.trim().to_lowercase())
        .filter(|s| !s.is_empty() && s != "all");
    let media_kind = media_type
        .map(|s| s.trim().to_lowercase())
        .unwrap_or_else(|| "all".to_owned());

    let cfg = load_config(&state.store_dir);
    let mut items = Vec::new();
    let mut live_provider: Option<&'static str> = None;

    if let Some(q) = q_raw {
        if !cfg.pexels_api_key.trim().is_empty() {
            let live = search_pexels(&cfg.pexels_api_key, q, &media_kind, orientation, limit).await;
            if !live.is_empty() {
                live_provider = Some("pexels");
                items.extend(live);
            }
        }
    }

    items.truncate(limit);
    if let Some(q) = q_raw.filter(|_| items.len() < limit && media_kind != "image" && !cfg.pixabay_api_key.is_empty()) {
        let more = pixabay(&cfg.pixabay_api_key, q, limit - items.len(), orientation).await;
        if !more.is_empty() {
            live_provider = Some(if items.is_empty() { "pixabay" } else { "pexels,pixabay" });
            items.extend(more);
        }
    }
    // Keep provider metadata only. The host resolves actual media by provider ID.
    let dir = state.store_dir.join("stock");
    for item in &items {
        let path = dir.join(format!("{}.json", item.asset_id));
        let result = async {
            tokio::fs::create_dir_all(&dir).await?;
            let tmp = dir.join(generate_plan_id());
            let meta = json!([item.title,item.kind,item.width,item.height,item.duration_ms]);
            tokio::fs::write(&tmp, meta.to_string()).await?;
            tokio::fs::rename(tmp, path).await
        }.await;
        if let Err(error) = result {
            return json!({"error":format!("Cannot register stock metadata: {error}")});
        }
    }
    if items.len() < limit {
        let q_lower = q_raw.map(str::to_lowercase);
        for entry in CURATED_BROLL {
            if items.len() >= limit {
                break;
            }
            if media_kind == "video" {
                continue;
            }
            let cat_ok = cat_filter
                .as_deref()
                .is_none_or(|wanted| entry.category.eq_ignore_ascii_case(wanted));
            let query_ok = match &q_lower {
                Some(needle) => {
                    entry.title.to_lowercase().contains(needle)
                        || entry.asset_id.to_lowercase().contains(needle)
                        || entry.category.to_lowercase().contains(needle)
                        || entry.tags.iter().any(|t| t.to_lowercase().contains(needle))
                }
                None => true,
            };
            if cat_ok && query_ok {
                items.push(BrollCatalogItem {
                    asset_id: entry.asset_id.to_owned(),
                    title: entry.title.to_owned(),
                    category: entry.category.to_owned(),
                    kind: "image".to_owned(),
                    tags: entry.tags.iter().map(|s| (*s).to_owned()).collect(),
                    thumbnail_url: entry.thumbnail_url.to_owned(),
                    download_url: entry.download_url.to_owned(),
                    width: entry.width,
                    height: entry.height,
                    duration_ms: 3000,
                    source: entry.source.to_owned(),
                    license: entry.license.to_owned(),
                    source_page_url: entry.source_page_url.map(str::to_owned),
                });
            }
        }
    }

    json!({
        "count": items.len(),
        "liveProvider": live_provider,
        "pexelsConfigured": !cfg.pexels_api_key.trim().is_empty(),
        "pixabayConfigured": !cfg.pixabay_api_key.trim().is_empty(),
        "categories": ["city_life", "tech_work", "nature_mood", "food_coffee"],
        "usageHint": "Use video_plan(addClipOps=[{op:'insert_broll', assetId:'<assetId>', outStartMs:..., outEndMs:..., keepPrimaryAudio:true}]) or addPipTracks=[{pipId:'pip_broll_1', assetId:'<assetId>', outStartMs:..., outEndMs:...}]. Android auto-downloads curated broll_* assets on demand.",
        "items": items
    })
}

async fn pixabay(key: &str, q: &str, limit: usize, orientation: Option<&str>) -> Vec<BrollCatalogItem> {
    let Ok(client) = reqwest::Client::builder().timeout(Duration::from_secs(10)).build() else { return vec![] };
    let count = limit.max(3).to_string();
    let Ok(resp) = client.get("https://pixabay.com/api/videos/")
        .query(&[("key",key),("q",q),("per_page",count.as_str())]).send().await else { return vec![] };
    let Ok(body) = resp.json::<Value>().await else { return vec![] };
    body["hits"].as_array().into_iter().flatten().filter_map(|hit| {
        let id = hit["id"].as_u64()?;
        let file = ["medium","small","large"].into_iter().map(|k| &hit["videos"][k])
            .find(|v| v["url"].as_str().is_some_and(|u| !u.is_empty()))?;
        let width = file["width"].as_u64()? as u32;
        let height = file["height"].as_u64()? as u32;
        if matches!(orientation,Some("portrait")) && height <= width ||
           matches!(orientation,Some("landscape")) && width <= height ||
           matches!(orientation,Some("square")) && width != height { return None; }
        Some(BrollCatalogItem {
            asset_id: format!("broll_pixabay_v_{id}"), title: format!("Pixabay · {q} #{id}"),
            category: "stock".into(), kind: "video".into(),
            tags: hit["tags"].as_str().unwrap_or(q).split(',').map(|s|s.trim().to_owned()).collect(),
            thumbnail_url: file["thumbnail"].as_str().unwrap_or_default().into(),
            download_url: file["url"].as_str()?.into(), width, height,
            duration_ms: hit["duration"].as_u64()? * 1000,
            source: "Pixabay".into(),
            source_page_url: hit["pageURL"].as_str().map(str::to_owned),
            license: "Pixabay Content License".into(),
        })
    }).take(limit).collect()
}
