//! Durable Dot Solo & Group Chat conversation storage owned by Rust TeamControl.
//!
//! Stores thread index and per-thread message arrays under
//! `<HOME>/.antigem_bridge/team-control/dot/`, protected by the shared
//! `ControlStore` file lock, atomic temp-file + rename writes, 500-message tail
//! retention, and crash-recovery reconciliation (`STREAMING`/`QUEUED` -> `ABORTED`).

use super::{TeamControlPlane, err_json, ok_json};
use axum::{Json, extract::State, http::StatusCode, response::Response};
use serde::Deserialize;
use serde_json::{Value, json};
use std::fs::{self, OpenOptions};
use std::io::{self, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};

#[cfg(unix)]
use std::os::unix::fs::{DirBuilderExt, OpenOptionsExt};

const DOT_REL_DIR: &str = ".antigem_bridge/team-control/dot";
const THREADS_DIR_NAME: &str = "threads";
const INDEX_FILENAME: &str = "threads_index.json";
const MAX_PERSISTED_MESSAGES: usize = 500;
static DOT_TMP_SEQ: AtomicU64 = AtomicU64::new(0);

#[derive(Debug, Deserialize)]
#[serde(tag = "action", rename_all = "snake_case")]
pub(super) enum DotStoreAction {
    LoadIndex,
    SaveIndex {
        index: Value,
    },
    LoadMessages {
        thread_id: String,
    },
    SaveMessages {
        thread_id: String,
        messages: Vec<Value>,
    },
    ClearMessages {
        thread_id: String,
    },
}

fn validate_thread_id(raw: &str) -> Result<&str, (StatusCode, String)> {
    let trimmed = raw.trim();
    if trimmed.is_empty()
        || trimmed.len() > 96
        || !trimmed
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
    {
        return Err((
            StatusCode::BAD_REQUEST,
            "Invalid Dot thread_id: expected 1..=96 ASCII letters, digits, '-' or '_'".to_owned(),
        ));
    }
    Ok(trimmed)
}

fn dot_root(home_dir: &Path) -> PathBuf {
    home_dir.join(DOT_REL_DIR)
}

fn index_path(home_dir: &Path) -> PathBuf {
    dot_root(home_dir).join(INDEX_FILENAME)
}

fn thread_path(home_dir: &Path, thread_id: &str) -> PathBuf {
    dot_root(home_dir)
        .join(THREADS_DIR_NAME)
        .join(format!("{thread_id}.json"))
}

fn ensure_dir_private(dir: &Path) -> io::Result<()> {
    if dir.exists() {
        return Ok(());
    }
    let mut builder = fs::DirBuilder::new();
    builder.recursive(true);
    #[cfg(unix)]
    builder.mode(0o700);
    builder.create(dir)
}

fn write_atomic_json(target: &Path, bytes: &[u8]) -> io::Result<()> {
    if let Some(parent) = target.parent() {
        ensure_dir_private(parent)?;
    }
    let seq = DOT_TMP_SEQ.fetch_add(1, Ordering::Relaxed);
    let pid = std::process::id();
    let file_name = target
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("dot.json");
    let tmp = target.with_file_name(format!(".{file_name}.{pid}.{seq}.tmp"));

    let mut opts = OpenOptions::new();
    opts.create_new(true).write(true);
    #[cfg(unix)]
    opts.mode(0o600);
    let mut file = opts.open(&tmp)?;
    file.write_all(bytes)?;
    let _ = file.sync_all();
    drop(file);

    if let Err(err) = fs::rename(&tmp, target) {
        let _ = fs::remove_file(&tmp);
        return Err(err);
    }
    Ok(())
}

/// Reconciles interrupted streaming/queued Dot bubbles left behind by an app or bridge crash.
fn reconcile_interrupted_messages(messages: &mut Vec<Value>) -> usize {
    if messages.len() > MAX_PERSISTED_MESSAGES {
        let drop_count = messages.len() - MAX_PERSISTED_MESSAGES;
        messages.drain(0..drop_count);
    }
    let mut recovered = 0usize;
    for item in messages.iter_mut() {
        let Some(obj) = item.as_object_mut() else {
            continue;
        };
        if obj.get("type").and_then(Value::as_str) != Some("dot") {
            continue;
        }
        let status = obj
            .get("groupStatus")
            .and_then(Value::as_str)
            .unwrap_or("");
        if status == "STREAMING" || status == "QUEUED" {
            obj.insert("groupStatus".to_owned(), Value::String("ABORTED".to_owned()));
            recovered += 1;
        }
    }
    recovered
}

fn execute_action(
    plane: &TeamControlPlane,
    action: DotStoreAction,
) -> Result<Value, (StatusCode, String)> {
    match action {
        DotStoreAction::LoadIndex => {
            let result = plane.store.with_home_lock(|home| {
                let path = index_path(home);
                if !path.exists() {
                    return Ok(json!({ "exists": false, "index": Value::Null }));
                }
                let raw = fs::read_to_string(&path)?;
                let parsed: Value = serde_json::from_str(&raw).unwrap_or(Value::Null);
                let exists = parsed.is_object();
                Ok(json!({ "exists": exists, "index": parsed }))
            });
            result.map_err(|err| {
                (
                    StatusCode::INTERNAL_SERVER_ERROR,
                    format!("Failed to load Dot index: {err}"),
                )
            })
        }
        DotStoreAction::SaveIndex { index } => {
            if !index.is_object() {
                return Err((
                    StatusCode::BAD_REQUEST,
                    "Dot index payload must be a JSON object".to_owned(),
                ));
            }
            let bytes = serde_json::to_vec(&index).map_err(|err| {
                (
                    StatusCode::BAD_REQUEST,
                    format!("Failed to encode Dot index: {err}"),
                )
            })?;
            plane
                .store
                .with_home_lock(|home| write_atomic_json(&index_path(home), &bytes))
                .map_err(|err| {
                    (
                        StatusCode::INTERNAL_SERVER_ERROR,
                        format!("Failed to persist Dot index: {err}"),
                    )
                })?;
            Ok(json!({ "saved": true }))
        }
        DotStoreAction::LoadMessages { thread_id } => {
            let tid = validate_thread_id(&thread_id)?.to_owned();
            let result = plane.store.with_home_lock(|home| {
                let path = thread_path(home, &tid);
                if !path.exists() {
                    return Ok(json!({
                        "exists": false,
                        "threadId": tid,
                        "messages": [],
                        "recoveredCount": 0
                    }));
                }
                let raw = fs::read_to_string(&path)?;
                let mut messages: Vec<Value> = serde_json::from_str(&raw).unwrap_or_default();
                let recovered = reconcile_interrupted_messages(&mut messages);
                Ok(json!({
                    "exists": true,
                    "threadId": tid,
                    "messages": messages,
                    "recoveredCount": recovered
                }))
            });
            result.map_err(|err| {
                (
                    StatusCode::INTERNAL_SERVER_ERROR,
                    format!("Failed to load Dot messages: {err}"),
                )
            })
        }
        DotStoreAction::SaveMessages {
            thread_id,
            mut messages,
        } => {
            let tid = validate_thread_id(&thread_id)?.to_owned();
            if messages.len() > MAX_PERSISTED_MESSAGES {
                let drop_count = messages.len() - MAX_PERSISTED_MESSAGES;
                messages.drain(0..drop_count);
            }
            let saved_count = messages.len();
            let bytes = serde_json::to_vec(&messages).map_err(|err| {
                (
                    StatusCode::BAD_REQUEST,
                    format!("Failed to encode Dot messages: {err}"),
                )
            })?;
            plane
                .store
                .with_home_lock(|home| write_atomic_json(&thread_path(home, &tid), &bytes))
                .map_err(|err| {
                    (
                        StatusCode::INTERNAL_SERVER_ERROR,
                        format!("Failed to persist Dot messages: {err}"),
                    )
                })?;
            Ok(json!({
                "saved": true,
                "threadId": tid,
                "savedCount": saved_count
            }))
        }
        DotStoreAction::ClearMessages { thread_id } => {
            let tid = validate_thread_id(&thread_id)?.to_owned();
            plane
                .store
                .with_home_lock(|home| write_atomic_json(&thread_path(home, &tid), b"[]"))
                .map_err(|err| {
                    (
                        StatusCode::INTERNAL_SERVER_ERROR,
                        format!("Failed to clear Dot messages: {err}"),
                    )
                })?;
            Ok(json!({
                "cleared": true,
                "threadId": tid
            }))
        }
    }
}

pub(super) async fn handle(
    State(plane): State<TeamControlPlane>,
    Json(action): Json<DotStoreAction>,
) -> Response {
    match tokio::task::spawn_blocking(move || execute_action(&plane, action)).await {
        Ok(Ok(payload)) => ok_json(payload),
        Ok(Err((status, msg))) => err_json(status, msg),
        Err(_) => err_json(
            StatusCode::SERVICE_UNAVAILABLE,
            "Dot conversation store task unavailable",
        ),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::services::ws_hub::WsHub;

    fn test_plane() -> (tempfile::TempDir, TeamControlPlane) {
        let dir = tempfile::tempdir().unwrap();
        let plane = TeamControlPlane::new(dir.path().to_path_buf(), WsHub::new());
        plane.load_and_recover().unwrap();
        (dir, plane)
    }

    #[test]
    fn save_and_load_index_roundtrip() {
        let (_dir, plane) = test_plane();
        let initial = execute_action(&plane, DotStoreAction::LoadIndex).unwrap();
        assert_eq!(initial["exists"], false);

        let index = json!({
            "activeThreadId": "dot-stream-group",
            "threads": [{ "id": "dot-stream-group", "title": "Dot", "mode": "GROUP_CHAT" }],
            "hiddenBackendConversationIds": ["conv-1"]
        });
        execute_action(
            &plane,
            DotStoreAction::SaveIndex {
                index: index.clone(),
            },
        )
        .unwrap();

        let loaded = execute_action(&plane, DotStoreAction::LoadIndex).unwrap();
        assert_eq!(loaded["exists"], true);
        assert_eq!(loaded["index"], index);
    }

    #[test]
    fn save_and_load_messages_enforces_500_cap_and_reconciles_interrupted_streaming() {
        let (_dir, plane) = test_plane();
        let mut messages = Vec::new();
        for i in 0..505 {
            messages.push(json!({
                "type": "user",
                "id": format!("u-{i}"),
                "text": format!("msg {i}"),
                "ts": i as u64
            }));
        }
        messages.push(json!({
            "type": "dot",
            "id": "d-streaming",
            "text": "partial",
            "ts": 900,
            "groupStatus": "STREAMING"
        }));
        messages.push(json!({
            "type": "dot",
            "id": "d-queued",
            "text": "",
            "ts": 901,
            "groupStatus": "QUEUED"
        }));

        let saved = execute_action(
            &plane,
            DotStoreAction::SaveMessages {
                thread_id: "dot-stream-group".to_owned(),
                messages,
            },
        )
        .unwrap();
        assert_eq!(saved["savedCount"], MAX_PERSISTED_MESSAGES);

        let loaded = execute_action(
            &plane,
            DotStoreAction::LoadMessages {
                thread_id: "dot-stream-group".to_owned(),
            },
        )
        .unwrap();
        assert_eq!(loaded["exists"], true);
        assert_eq!(loaded["recoveredCount"], 2);
        let arr = loaded["messages"].as_array().unwrap();
        assert_eq!(arr.len(), MAX_PERSISTED_MESSAGES);
        assert_eq!(arr[0]["id"], "u-7");
        assert_eq!(arr[arr.len() - 2]["groupStatus"], "ABORTED");
        assert_eq!(arr[arr.len() - 1]["groupStatus"], "ABORTED");
    }

    #[test]
    fn rejects_path_traversal_thread_ids() {
        let (_dir, plane) = test_plane();
        let err = execute_action(
            &plane,
            DotStoreAction::LoadMessages {
                thread_id: "../etc/passwd".to_owned(),
            },
        )
        .unwrap_err();
        assert_eq!(err.0, StatusCode::BAD_REQUEST);
    }

    #[test]
    fn clear_messages_empties_thread_store() {
        let (_dir, plane) = test_plane();
        execute_action(
            &plane,
            DotStoreAction::SaveMessages {
                thread_id: "dot-stream-solo".to_owned(),
                messages: vec![json!({"type": "user", "id": "u-1", "text": "hi", "ts": 1})],
            },
        )
        .unwrap();
        execute_action(
            &plane,
            DotStoreAction::ClearMessages {
                thread_id: "dot-stream-solo".to_owned(),
            },
        )
        .unwrap();
        let loaded = execute_action(
            &plane,
            DotStoreAction::LoadMessages {
                thread_id: "dot-stream-solo".to_owned(),
            },
        )
        .unwrap();
        assert_eq!(loaded["messages"].as_array().unwrap().len(), 0);
    }
}
