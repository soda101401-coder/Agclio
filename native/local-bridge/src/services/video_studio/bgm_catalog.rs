//! Persistent personal BGM library metadata catalog shared between Android Video Studio
//! and Agent MCP (`video_session(action="list_bgm")`).
//!
//! Audio files live locally on the Android device (`video_bgm_library/<fileName>`), while this
//! catalog stores lightweight searchable metadata (`assetId`, `title`, `tags`, `durationMs`,
//! `bpm`, `peakTimesMs`, `beatTimesMs`, `sourceLabel`) so Agents can pick and mount personal
//! BGM tracks directly via `video_plan(addAudioTracks=[{assetId: "bgm_...", role: "bgm", ...}])`.

use super::*;

const MAX_BGM_ENTRIES: usize = 128;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub(super) struct PersonalBgmEntry {
    pub asset_id: String,
    pub title: String,
    #[serde(default)]
    pub tags: Vec<String>,
    pub duration_ms: u64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub bpm: Option<f32>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub peak_times_ms: Vec<u64>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub beat_times_ms: Vec<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub source_label: Option<String>,
    #[serde(default)]
    pub created_at_ms: i64,
}

fn catalog_path(store_dir: &Path) -> PathBuf {
    store_dir.join("bgm_library.json")
}

pub(super) fn load_entries_blocking(store_dir: &Path) -> Vec<PersonalBgmEntry> {
    let path = catalog_path(store_dir);
    let Ok(bytes) = fs::read(&path) else {
        return Vec::new();
    };
    serde_json::from_slice::<Vec<PersonalBgmEntry>>(&bytes).unwrap_or_default()
}

fn persist_entries_blocking(store_dir: &Path, entries: &[PersonalBgmEntry]) -> io::Result<()> {
    fs::create_dir_all(store_dir)?;
    let target = catalog_path(store_dir);
    let tmp = store_dir.join(format!(".bgm_library.{}.tmp", generate_plan_id()));
    let bytes = serde_json::to_vec_pretty(entries).map_err(io::Error::other)?;
    fs::write(&tmp, bytes)?;
    fs::rename(&tmp, &target)?;
    Ok(())
}

fn valid_bgm_id(id: &str) -> bool {
    id.starts_with("bgm_")
        && id.len() <= 64
        && id
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
}

pub(super) async fn list_bgm_entries(state: &VideoStudioState) -> Vec<PersonalBgmEntry> {
    let _guard = state.bgm_lock.lock().await;
    let dir = state.store_dir.clone();
    tokio::task::spawn_blocking(move || load_entries_blocking(&dir))
        .await
        .unwrap_or_default()
}

pub(super) async fn list_bgm_payload(
    state: &VideoStudioState,
    query: Option<&str>,
    tag: Option<&str>,
) -> Value {
    let entries = list_bgm_entries(state).await;
    let q = query.map(|s| s.trim().to_lowercase()).filter(|s| !s.is_empty());
    let t = tag.map(|s| s.trim().to_lowercase()).filter(|s| !s.is_empty());

    let filtered: Vec<PersonalBgmEntry> = entries
        .into_iter()
        .filter(|entry| {
            let tag_ok = match &t {
                Some(wanted) => entry.tags.iter().any(|item| item.to_lowercase().contains(wanted)),
                None => true,
            };
            let query_ok = match &q {
                Some(needle) => {
                    entry.title.to_lowercase().contains(needle)
                        || entry.asset_id.to_lowercase().contains(needle)
                        || entry.tags.iter().any(|item| item.to_lowercase().contains(needle))
                        || entry
                            .source_label
                            .as_deref()
                            .is_some_and(|s| s.to_lowercase().contains(needle))
                }
                None => true,
            };
            tag_ok && query_ok
        })
        .collect();

    json!({
        "count": filtered.len(),
        "items": filtered,
        "usageHint": "Pass any assetId (bgm_*) directly in video_plan(addAudioTracks=[{clipId:'bgm_main', assetId:'bgm_...', role:'bgm', volume:0.35, looping:true, duckUnderSpeech:true, srcStartMs:<peakOr0>}]) — no add_asset needed."
    })
}

pub(super) async fn http_list_bgm(State(state): State<VideoStudioState>) -> Response {
    let items = list_bgm_entries(&state).await;
    (StatusCode::OK, Json(json!({ "items": items }))).into_response()
}

pub(super) async fn http_upsert_bgm(
    State(state): State<VideoStudioState>,
    Json(mut entry): Json<PersonalBgmEntry>,
) -> Response {
    entry.asset_id = entry.asset_id.trim().to_owned();
    entry.title = entry.title.trim().to_owned();
    if !valid_bgm_id(&entry.asset_id) {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({ "error": "Invalid bgm assetId (must start with bgm_)" })),
        )
            .into_response();
    }
    if entry.title.is_empty() {
        entry.title = entry.asset_id.clone();
    }
    entry.tags = entry
        .tags
        .into_iter()
        .map(|t| t.trim().to_owned())
        .filter(|t| !t.is_empty())
        .take(8)
        .collect();
    if entry.created_at_ms <= 0 {
        entry.created_at_ms = chrono::Utc::now().timestamp_millis();
    }

    let _guard = state.bgm_lock.lock().await;
    let dir = state.store_dir.clone();
    let saved_entry = entry.clone();
    let res = tokio::task::spawn_blocking(move || {
        let mut entries = load_entries_blocking(&dir);
        entries.retain(|existing| existing.asset_id != saved_entry.asset_id);
        entries.insert(0, saved_entry);
        entries.truncate(MAX_BGM_ENTRIES);
        persist_entries_blocking(&dir, &entries)
    })
    .await;

    match res {
        Ok(Ok(())) => (StatusCode::OK, Json(json!({ "item": entry }))).into_response(),
        _ => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({ "error": "Failed to persist personal BGM catalog" })),
        )
            .into_response(),
    }
}

pub(super) async fn http_delete_bgm(
    State(state): State<VideoStudioState>,
    AxumPath(asset_id): AxumPath<String>,
) -> Response {
    if !valid_bgm_id(&asset_id) {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({ "error": "Invalid bgm assetId" })),
        )
            .into_response();
    }
    let _guard = state.bgm_lock.lock().await;
    let dir = state.store_dir.clone();
    let target = asset_id.clone();
    let res = tokio::task::spawn_blocking(move || {
        let mut entries = load_entries_blocking(&dir);
        let before = entries.len();
        entries.retain(|e| e.asset_id != target);
        let removed = entries.len() != before;
        if removed {
            persist_entries_blocking(&dir, &entries)?;
        }
        Ok::<bool, io::Error>(removed)
    })
    .await;

    match res {
        Ok(Ok(removed)) => (StatusCode::OK, Json(json!({ "deleted": removed, "assetId": asset_id }))).into_response(),
        _ => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({ "error": "Failed to update personal BGM catalog" })),
        )
            .into_response(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::services::video_studio::tests::test_state;

    #[tokio::test]
    async fn upsert_list_filter_and_delete_personal_bgm_catalog() {
        let dir = tempfile::tempdir().unwrap();
        let state = test_state(dir.path());

        let resp = http_upsert_bgm(
            State(state.clone()),
            Json(PersonalBgmEntry {
                asset_id: "bgm_lofi01".into(),
                title: "夜晚卡点 Lo-Fi".into(),
                tags: vec!["卡点".into(), "口播".into()],
                duration_ms: 42_000,
                bpm: Some(118.5),
                peak_times_ms: vec![12_400, 28_600],
                beat_times_ms: vec![500, 1000, 1500],
                source_label: Some("链接提取".into()),
                created_at_ms: 1_700_000_000_000,
            }),
        )
        .await;
        assert_eq!(resp.status(), StatusCode::OK);

        let mcp_resp = mcp::handle_mcp_tool(
            &state,
            json!(91),
            "video_session",
            json!({ "action": "list_bgm", "query": "卡点" }),
        )
        .await;
        let bytes = axum::body::to_bytes(mcp_resp.into_body(), 1024 * 1024).await.unwrap();
        let rpc: Value = serde_json::from_slice(&bytes).unwrap();
        assert_eq!(rpc["result"]["isError"], false);
        let payload: Value = serde_json::from_str(rpc["result"]["content"][0]["text"].as_str().unwrap()).unwrap();
        assert_eq!(payload["count"], 1);
        assert_eq!(payload["items"][0]["assetId"], "bgm_lofi01");
        assert_eq!(payload["items"][0]["peakTimesMs"][0], 12_400);

        let del = http_delete_bgm(State(state.clone()), AxumPath("bgm_lofi01".into())).await;
        assert_eq!(del.status(), StatusCode::OK);
        assert!(list_bgm_entries(&state).await.is_empty());
    }
}
