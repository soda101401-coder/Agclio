use super::*;
use std::io::Write;

const MAX_TREND_SNAPSHOTS: usize = 30;
const MAX_ITEMS_PER_SNAPSHOT: usize = 120;
const MAX_EXCERPT_CHARS: usize = 12_000;
const MAX_FIELD_CHARS: usize = 512;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct TrendItem {
    pub title: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub url: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub metric: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub author: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub tag: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TrendSnapshot {
    pub snapshot_id: String,
    pub source_url: String,
    pub source_host: String,
    pub page_title: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub niche_note: Option<String>,
    pub captured_at_ms: i64,
    #[serde(default)]
    pub items: Vec<TrendItem>,
    #[serde(default)]
    pub text_excerpt: String,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct TrendSnapshotSummary {
    pub snapshot_id: String,
    pub source_url: String,
    pub source_host: String,
    pub page_title: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub niche_note: Option<String>,
    pub captured_at_ms: i64,
    pub item_count: usize,
    pub preview_titles: Vec<String>,
}

impl TrendSnapshot {
    pub fn summary(&self) -> TrendSnapshotSummary {
        TrendSnapshotSummary {
            snapshot_id: self.snapshot_id.clone(),
            source_url: self.source_url.clone(),
            source_host: self.source_host.clone(),
            page_title: self.page_title.clone(),
            niche_note: self.niche_note.clone(),
            captured_at_ms: self.captured_at_ms,
            item_count: self.items.len(),
            preview_titles: self
                .items
                .iter()
                .take(3)
                .map(|i| i.title.clone())
                .collect(),
        }
    }
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct CaptureTrendBody {
    pub source_url: String,
    #[serde(default)]
    pub page_title: String,
    #[serde(default)]
    pub niche_note: Option<String>,
    #[serde(default)]
    pub items: Vec<TrendItem>,
    #[serde(default)]
    pub text_excerpt: String,
}

#[derive(Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct TrendStoreFile {
    #[serde(default)]
    snapshots: Vec<TrendSnapshot>,
}

fn truncate_chars(input: &str, max_chars: usize) -> String {
    let trimmed = input.trim();
    if trimmed.chars().count() <= max_chars {
        return trimmed.to_owned();
    }
    trimmed.chars().take(max_chars).collect()
}

fn clean_opt(input: Option<String>, max_chars: usize) -> Option<String> {
    input
        .map(|s| truncate_chars(&s, max_chars))
        .filter(|s| !s.is_empty())
}

fn extract_host(url: &str) -> String {
    let trimmed = url.trim();
    let without_scheme = trimmed
        .strip_prefix("https://")
        .or_else(|| trimmed.strip_prefix("http://"))
        .unwrap_or(trimmed);
    let host_port = without_scheme
        .split(['/', '?', '#'])
        .next()
        .unwrap_or_default();
    let host = host_port
        .rsplit('@')
        .next()
        .unwrap_or(host_port)
        .split(':')
        .next()
        .unwrap_or_default()
        .trim()
        .to_ascii_lowercase();
    if host.is_empty() {
        "web".to_owned()
    } else {
        truncate_chars(&host, 128)
    }
}

fn valid_snapshot_id(id: &str) -> bool {
    !id.is_empty()
        && id.len() <= 64
        && id
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
}

fn generate_snapshot_id() -> String {
    let now = chrono::Utc::now().timestamp_millis();
    let seq = PLAN_ID_SEQ.fetch_add(1, Ordering::Relaxed);
    let mut hasher = RandomState::new().build_hasher();
    hasher.write_i64(now);
    hasher.write_u64(seq);
    let suffix = hasher.finish() & 0xFFFF_FFFF;
    format!("vt_{now}_{suffix:08x}")
}

fn trends_file_path(store_dir: &Path) -> PathBuf {
    store_dir.join("trends.json")
}

fn load_store_blocking(store_dir: &Path) -> io::Result<TrendStoreFile> {
    let path = trends_file_path(store_dir);
    match fs::read(&path) {
        Ok(bytes) => serde_json::from_slice(&bytes)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e)),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(TrendStoreFile::default()),
        Err(e) => Err(e),
    }
}

fn save_store_blocking(store_dir: &Path, store: &TrendStoreFile) -> io::Result<()> {
    fs::create_dir_all(store_dir)?;
    let target = trends_file_path(store_dir);
    let tmp = store_dir.join(format!(".trends.{}.tmp", generate_snapshot_id()));
    let write_res = (|| -> io::Result<()> {
        let mut file = fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&tmp)?;
        let bytes = serde_json::to_vec(store)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?;
        file.write_all(&bytes)?;
        file.sync_all()?;
        Ok(())
    })();
    if let Err(err) = write_res {
        let _ = fs::remove_file(&tmp);
        return Err(err);
    }
    if let Err(err) = fs::rename(&tmp, &target) {
        let _ = fs::remove_file(&tmp);
        return Err(err);
    }
    Ok(())
}

pub(super) async fn list_snapshots(state: &VideoStudioState) -> Result<Vec<TrendSnapshot>, String> {
    let _guard = state.trends_lock.lock().await;
    let dir = state.store_dir.clone();
    tokio::task::spawn_blocking(move || load_store_blocking(&dir))
        .await
        .map_err(|e| format!("Failed to join trend read: {e}"))?
        .map(|s| s.snapshots)
        .map_err(|e| format!("Failed to load trend snapshots: {e}"))
}

pub(super) async fn capture_snapshot(
    state: &VideoStudioState,
    body: CaptureTrendBody,
) -> Result<TrendSnapshot, (StatusCode, String)> {
    let source_url = truncate_chars(&body.source_url, 1024);
    if !source_url.starts_with("http://") && !source_url.starts_with("https://") {
        return Err((
            StatusCode::BAD_REQUEST,
            "sourceUrl must be an http or https URL".to_owned(),
        ));
    }

    let source_host = extract_host(&source_url);
    let page_title = {
        let t = truncate_chars(&body.page_title, MAX_FIELD_CHARS);
        if t.is_empty() {
            source_host.clone()
        } else {
            t
        }
    };

    let mut seen_titles = std::collections::HashSet::new();
    let mut items = Vec::new();
    for raw in body.items {
        let title = truncate_chars(&raw.title, MAX_FIELD_CHARS);
        if title.is_empty() {
            continue;
        }
        let dedup_key = title.to_lowercase();
        if !seen_titles.insert(dedup_key) {
            continue;
        }
        items.push(TrendItem {
            title,
            url: clean_opt(raw.url, 1024),
            metric: clean_opt(raw.metric, 128),
            author: clean_opt(raw.author, 128),
            tag: clean_opt(raw.tag, 128),
        });
        if items.len() >= MAX_ITEMS_PER_SNAPSHOT {
            break;
        }
    }

    let text_excerpt = truncate_chars(&body.text_excerpt, MAX_EXCERPT_CHARS);
    if items.is_empty() && text_excerpt.is_empty() {
        return Err((
            StatusCode::BAD_REQUEST,
            "Page capture is empty; wait for the page to finish loading and try again.".to_owned(),
        ));
    }

    let snapshot = TrendSnapshot {
        snapshot_id: generate_snapshot_id(),
        source_url,
        source_host,
        page_title,
        niche_note: clean_opt(body.niche_note, 256),
        captured_at_ms: chrono::Utc::now().timestamp_millis(),
        items,
        text_excerpt,
    };

    let _guard = state.trends_lock.lock().await;
    let dir = state.store_dir.clone();
    let saved = snapshot.clone();
    tokio::task::spawn_blocking(move || -> io::Result<()> {
        let mut store = load_store_blocking(&dir)?;
        store.snapshots.insert(0, saved);
        store.snapshots.truncate(MAX_TREND_SNAPSHOTS);
        save_store_blocking(&dir, &store)
    })
    .await
    .map_err(|e| (StatusCode::INTERNAL_SERVER_ERROR, format!("Join error: {e}")))?
    .map_err(|e| {
        (
            StatusCode::INTERNAL_SERVER_ERROR,
            format!("Failed to persist trend snapshot: {e}"),
        )
    })?;

    Ok(snapshot)
}

pub(super) async fn delete_snapshot(
    state: &VideoStudioState,
    snapshot_id: &str,
) -> Result<bool, (StatusCode, String)> {
    if !valid_snapshot_id(snapshot_id) {
        return Err((StatusCode::BAD_REQUEST, "Invalid snapshotId".to_owned()));
    }
    let _guard = state.trends_lock.lock().await;
    let dir = state.store_dir.clone();
    let target_id = snapshot_id.to_owned();
    tokio::task::spawn_blocking(move || -> io::Result<bool> {
        let mut store = load_store_blocking(&dir)?;
        let before = store.snapshots.len();
        store.snapshots.retain(|s| s.snapshot_id != target_id);
        let removed = store.snapshots.len() != before;
        if removed {
            save_store_blocking(&dir, &store)?;
        }
        Ok(removed)
    })
    .await
    .map_err(|e| (StatusCode::INTERNAL_SERVER_ERROR, format!("Join error: {e}")))?
    .map_err(|e| {
        (
            StatusCode::INTERNAL_SERVER_ERROR,
            format!("Failed to update trend store: {e}"),
        )
    })
}

pub(super) async fn http_list_trends(State(state): State<VideoStudioState>) -> Response {
    match list_snapshots(&state).await {
        Ok(snapshots) => {
            let summaries: Vec<TrendSnapshotSummary> =
                snapshots.iter().map(TrendSnapshot::summary).collect();
            Json(json!({ "success": true, "snapshots": summaries })).into_response()
        }
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({ "success": false, "error": err })),
        )
            .into_response(),
    }
}

pub(super) async fn http_capture_trend(
    State(state): State<VideoStudioState>,
    Json(body): Json<CaptureTrendBody>,
) -> Response {
    match capture_snapshot(&state, body).await {
        Ok(snapshot) => Json(json!({
            "success": true,
            "snapshot": snapshot,
            "summary": snapshot.summary(),
        }))
        .into_response(),
        Err((status, err)) => (status, Json(json!({ "success": false, "error": err }))).into_response(),
    }
}

pub(super) async fn http_delete_trend(
    State(state): State<VideoStudioState>,
    AxumPath(snapshot_id): AxumPath<String>,
) -> Response {
    match delete_snapshot(&state, &snapshot_id).await {
        Ok(true) => Json(json!({ "success": true, "deleted": true, "snapshotId": snapshot_id }))
            .into_response(),
        Ok(false) => (
            StatusCode::NOT_FOUND,
            Json(json!({ "success": false, "error": "Snapshot not found" })),
        )
            .into_response(),
        Err((status, err)) => (status, Json(json!({ "success": false, "error": err }))).into_response(),
    }
}

pub(super) async fn handle_mcp_trends(
    state: &VideoStudioState,
    args: Value,
) -> Result<String, String> {
    let action = args.get("action").and_then(Value::as_str).unwrap_or("list");
    match action {
        "list" => {
            let snapshots = list_snapshots(state).await?;
            let summaries: Vec<TrendSnapshotSummary> =
                snapshots.iter().map(TrendSnapshot::summary).collect();
            let payload = json!({
                "count": summaries.len(),
                "snapshots": summaries,
            });
            Ok(serde_json::to_string_pretty(&payload).unwrap_or_default())
        }
        "get" => {
            let snapshots = list_snapshots(state).await?;
            let requested = args
                .get("snapshotId")
                .and_then(Value::as_str)
                .map(str::trim)
                .filter(|s| !s.is_empty());
            let found = match requested {
                Some(id) => snapshots.into_iter().find(|s| s.snapshot_id == id),
                None => snapshots.into_iter().next(),
            };
            match found {
                Some(snap) => Ok(serde_json::to_string_pretty(&snap).unwrap_or_default()),
                None => Err(
                    "当前没有本地热点网页采集快照。请让用户在视频剪辑页打开「热点浏览器」提取当前页面，或直接改用联网检索定向搜索该垂类近 7–14 天爆款。"
                        .to_owned(),
                ),
            }
        }
        "delete" => {
            let id = args
                .get("snapshotId")
                .and_then(Value::as_str)
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .ok_or_else(|| "Missing snapshotId".to_owned())?;
            match delete_snapshot(state, id).await {
                Ok(true) => Ok(json!({ "deleted": true, "snapshotId": id }).to_string()),
                Ok(false) => Err("Snapshot not found".to_owned()),
                Err((_, err)) => Err(err),
            }
        }
        other => Err(format!("Unsupported video_trends action: {other}")),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn extract_host_parses_standard_and_port_urls() {
        assert_eq!(extract_host("https://douhot.douyin.com/welcome"), "douhot.douyin.com");
        assert_eq!(extract_host("http://127.0.0.1:8080/test?a=1"), "127.0.0.1");
        assert_eq!(extract_host("invalid"), "invalid");
    }

    #[tokio::test]
    async fn capture_list_and_delete_trend_snapshot_round_trip() {
        let dir = tempfile::tempdir().unwrap();
        let state = VideoStudioState {
            home_dir: dir.path().to_path_buf(),
            workspace_root: dir.path().to_path_buf(),
            store_dir: dir.path().join(".agclio").join("video-studio"),
            ws_hub: WsHub::new(),
            sessions: Arc::new(Mutex::new(HashMap::new())),
            mutations: Arc::new(Mutex::new(HashMap::new())),
            trends_lock: Arc::new(Mutex::new(())),
            bgm_lock: Arc::new(Mutex::new(())),
            asset_memory_lock: Arc::new(Mutex::new(())),
            host_requests: None,
            jobs: jobs::ExportJobs::default(),
            activities: Default::default(),
            host_work: Default::default(),
        };

        let created = capture_snapshot(
            &state,
            CaptureTrendBody {
                source_url: "https://douhot.douyin.com/square/hotspot".to_owned(),
                page_title: "抖音热点宝 - 垂类上升榜".to_owned(),
                niche_note: Some("数码测评".to_owned()),
                items: vec![
                    TrendItem {
                        title: "百元麦克风实测对比".to_owned(),
                        url: Some("https://www.douyin.com/video/123".to_owned()),
                        metric: Some("热度 420.5万 · 上升 310%".to_owned()),
                        author: Some("阿哲测评".to_owned()),
                        tag: Some("低粉爆款".to_owned()),
                    },
                    TrendItem {
                        title: "百元麦克风实测对比".to_owned(),
                        url: None,
                        metric: None,
                        author: None,
                        tag: None,
                    },
                ],
                text_excerpt: "页面正文摘录".to_owned(),
            },
        )
        .await
        .expect("capture should succeed");

        assert_eq!(created.source_host, "douhot.douyin.com");
        assert_eq!(created.items.len(), 1, "duplicate titles should be deduped");
        assert_eq!(created.niche_note.as_deref(), Some("数码测评"));

        let listed = list_snapshots(&state).await.expect("list should succeed");
        assert_eq!(listed.len(), 1);
        assert_eq!(listed[0].snapshot_id, created.snapshot_id);

        let mcp_get = handle_mcp_trends(
            &state,
            json!({ "action": "get", "snapshotId": created.snapshot_id }),
        )
        .await
        .expect("mcp get should succeed");
        assert!(mcp_get.contains("百元麦克风实测对比"));

        let removed = delete_snapshot(&state, &created.snapshot_id)
            .await
            .expect("delete should succeed");
        assert!(removed);
        assert!(list_snapshots(&state).await.unwrap().is_empty());
    }
}
