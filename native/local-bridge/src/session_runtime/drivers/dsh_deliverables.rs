//! Project only DSH's explicit native presentation event, never tool paths or prose.
//! The Android host still verifies and opens shared-project files; direct DSH hosts
//! have no established authenticated file-read contract.
use super::*;

fn exact_path(raw: &str, cwd: Option<&str>) -> Option<String> {
    use std::path::{Component, Path};
    if raw.trim().is_empty() || raw.len() > 4096 || raw.contains(['\0', '\r', '\n', '\\'])
        || raw.contains("://") || raw.ends_with('/') {
        return None;
    }
    let p = Path::new(raw);
    if p.components().any(|part| part == Component::ParentDir) {
        return None;
    }
    let full = if p.is_absolute() {
        p.to_path_buf()
    } else {
        Path::new(cwd.filter(|dir| dir.starts_with('/'))?).join(p)
    };
    full.file_name()?;
    if full.components().any(|part| part == Component::ParentDir) {
        return None;
    }
    full.to_str().map(str::to_owned)
}

pub(super) fn project(
    store: &SessionStore, key: &SessionKey, event: &Value, owner: &EndpointOwner, envelope_seq: Option<u64>,
) -> bool {
    if event["type"] != "deliverables/presented" {
        return false;
    }
    if !matches!(owner, EndpointOwner::Hosted { .. }) {
        return true;
    }
    let Some(seq) = event["seq"].as_u64().or(envelope_seq) else { return true; };
    let Some(items) = event["data"]["files"].as_array() else { return true; };
    let Some(cwd) = store.inspect_snapshot(key, |snapshot| snapshot.canonical_meta.cwd.clone()) else { return true; };
    let mut seen = std::collections::BTreeSet::new();
    let files: Vec<_> = items.iter().take(32).filter_map(|file| {
        let path = exact_path(file["path"].as_str()?, cwd.as_deref())?;
        if !seen.insert(path.clone()) { return None; }
        let name = std::path::Path::new(&path).file_name()?.to_str()?;
        let summary = file["description"].as_str().unwrap_or("").chars().take(512).collect::<String>();
        Some(json!({ "path": path, "name": name, "summary": summary }))
    }).collect();
    if files.is_empty() { return true; }

    let owner = serde_json::to_value(owner).expect("DSH owner serializes");
    let message_id = format!("dsh-delivery-{seq}");
    let id = message_id.clone();
    let _ = store.apply_delta_if(key, SessionDelta::MessageUpsert {
        message: SessionMessage {
            id, role: "assistant".into(), text: String::new(), thought: None, tool_calls: Vec::new(),
            turn_id: None, streaming: false, meta: json!({ "dshPresentedFiles": files }),
            updated_at_ms: now_ms(), blocks: Vec::new(), content_rev: 0,
        },
    }, |snapshot| snapshot.is_some_and(|s| s.native_ext["dshOwner"] == owner
        && s.canonical_meta.cwd == cwd && !s.messages.iter().any(|row| row.id == message_id)));
    true
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_exact_paths_from_presented_files_can_name_a_workspace_file() {
        assert_eq!(exact_path("reports/weekly.pdf", Some("/workspace")).as_deref(),
                   Some("/workspace/reports/weekly.pdf"));
        assert_eq!(exact_path("/workspace/result #1.zip", None).as_deref(),
                   Some("/workspace/result #1.zip"));
        for invalid in ["../secret", "/workspace/../secret", "https://site/test.pdf", "dir/", ""] {
            assert!(exact_path(invalid, Some("/workspace")).is_none(), "{invalid}");
        }
        assert!(exact_path("relative.pdf", None).is_none());
    }

    #[test]
    fn hosted_presented_event_emits_one_owned_row_and_replay_is_idempotent() {
        let store = SessionStore::new();
        let key = SessionKey::validated("test", ProviderId::Dsh, "chat").unwrap();
        let owner = EndpointOwner::Hosted { runtime_id: "app:linux".into(), generation: "1".into() };
        let stale = EndpointOwner::Hosted { runtime_id: "app:linux".into(), generation: "2".into() };
        let direct = EndpointOwner::Direct {
            base_url: "https://example.com".into(), authority: "remote".into(), generation: "1".into(),
        };
        let mut snapshot = SessionSnapshot::empty(key.clone());
        // The store derives canonical_meta from the native extension on replacement.
        snapshot.native_ext = json!({"dshOwner": owner, "cwd": "/workspace"});
        store.replace_snapshot(snapshot);
        assert_eq!(store.snapshot(&key).unwrap().canonical_meta.cwd.as_deref(), Some("/workspace"));
        let event = json!({"seq":9,"type":"deliverables/presented","data":{"files":[
            {"path":"reports/q1.pdf"},{"path":"reports/q1.pdf"},{"path":"../secret"}]}});
        assert!(!project(&store, &key, &json!({"type":"tool_call","data":event["data"]}), &owner, None));
        assert!(project(&store, &key, &event, &stale, None));
        assert!(project(&store, &key, &event, &direct, None));
        assert!(store.snapshot(&key).unwrap().messages.is_empty());
        assert!(project(&store, &key, &event, &owner, None));
        assert!(project(&store, &key, &event, &owner, None));
        let messages = store.snapshot(&key).unwrap().messages;
        assert_eq!(messages.len(), 1);
        assert_eq!(messages[0].id, "dsh-delivery-9");
        assert_eq!(messages[0].meta["dshPresentedFiles"],
                   json!([{"path":"/workspace/reports/q1.pdf","name":"q1.pdf","summary":""}]));
    }
}
