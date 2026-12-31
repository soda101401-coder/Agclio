use serde::Deserialize;
use serde_json::{json, Value};
use sha2::{Digest,Sha256};
use std::{
    collections::BTreeMap,
    ffi::CString,
    fs::{File, OpenOptions},
    io::{self, BufRead, BufReader, Read, Seek, SeekFrom},
    os::{
        fd::{AsRawFd, FromRawFd},
        unix::{ffi::OsStrExt, fs::OpenOptionsExt},
    },
    path::{Component, Path, PathBuf},
};

#[derive(Clone, Deserialize)]
pub(crate) struct RolloutPaths {
    pub(crate) guest: PathBuf,
    pub(crate) host: PathBuf,
}

impl RolloutPaths {
    fn relative_rollout_path(&self, supplied: &Path) -> Option<PathBuf> {
        if let Ok(relative) = supplied.strip_prefix(&self.guest) {
            return Some(relative.to_path_buf());
        }
        // Compatibility for Codex SQLite rows migrated from legacy HOME/.codex paths:
        // safely extract `sessions/...` or `archived_sessions/...` after a `.codex` segment.
        let mut iter = supplied.components().peekable();
        while let Some(part) = iter.next() {
            if matches!(part, Component::Normal(name) if name == ".codex")
                && matches!(
                    iter.peek(),
                    Some(Component::Normal(dir)) if *dir == "sessions" || *dir == "archived_sessions"
                )
            {
                let mut rel = PathBuf::new();
                for next in iter {
                    match next {
                        Component::Normal(seg) => rel.push(seg),
                        _ => return None,
                    }
                }
                return Some(rel);
            }
        }
        None
    }

    fn open_rollout(&self, supplied: &Path) -> io::Result<File> {
        let invalid = || io::Error::other("Codex rollout is outside its session directories");
        let relative = self.relative_rollout_path(supplied).ok_or_else(invalid)?;
        let mut components = relative.components();
        let directory = components.next().ok_or_else(invalid)?;
        if !matches!(directory, Component::Normal(name) if name == "sessions" || name == "archived_sessions")
            || !components.all(|part| matches!(part, Component::Normal(_)))
            || supplied.extension().is_none_or(|ext| ext != "jsonl")
        {
            return Err(invalid());
        }
        let mut file = OpenOptions::new()
            .read(true)
            .custom_flags(libc::O_DIRECTORY | libc::O_NOFOLLOW)
            .open(&self.host)?;
        let mut parts = relative.components().peekable();
        while let Some(Component::Normal(part)) = parts.next() {
            let name = CString::new(part.as_bytes()).map_err(|_| invalid())?;
            let mut flags = libc::O_RDONLY | libc::O_CLOEXEC | libc::O_NOFOLLOW | libc::O_NONBLOCK;
            if parts.peek().is_some() {
                flags |= libc::O_DIRECTORY;
            }
            // Pin each directory while resolving the next component.
            let fd = unsafe { libc::openat(file.as_raw_fd(), name.as_ptr(), flags) };
            if fd < 0 {
                return Err(io::Error::last_os_error());
            }
            file = unsafe { File::from_raw_fd(fd) };
        }
        if !file.metadata()?.is_file() {
            return Err(invalid());
        }
        Ok(file)
    }

    pub(crate) fn read(&self, supplied: &Path) -> io::Result<BTreeMap<String, Value>> {
        parse(BufReader::new(self.open_rollout(supplied)?))
    }

    /// Accounting asks only for the exact current native turn on its first usage
    /// receipt, not a full conversation parse or the UI's current model.
    pub(crate) fn read_turn_model(&self, supplied: &Path, thread: &str, turn: &str) -> io::Result<Option<String>> {
        const MAX_RECORD: u64 = 1024 * 1024;
        const MAX_TAIL: u64 = 4 * 1024 * 1024;
        let file = self.open_rollout(supplied)?;
        let len = file.metadata()?.len();
        let mut reader = BufReader::new(file);
        let mut line = Vec::new();
        (&mut reader).take(MAX_RECORD + 1).read_until(b'\n', &mut line)?;
        if line.len() as u64 > MAX_RECORD { return Ok(None); }
        let Ok(header) = serde_json::from_slice::<Value>(&line) else { return Ok(None); };
        if header["type"] != "session_meta" || header["payload"]["id"].as_str() != Some(thread) {
            return Ok(None);
        }
        let offset = len.saturating_sub(MAX_TAIL);
        reader.seek(SeekFrom::Start(offset))?;
        let mut reader = reader.take(len.saturating_sub(offset));
        if offset > 0 { reader.skip_until(b'\n')?; }
        let mut selected: Option<String> = None;
        loop {
            line.clear();
            if (&mut reader).take(MAX_RECORD + 1).read_until(b'\n', &mut line)? == 0 { break; }
            if line.len() as u64 > MAX_RECORD {
                if line.last() != Some(&b'\n') { reader.skip_until(b'\n')?; }
                continue;
            }
            let Ok(record) = serde_json::from_slice::<Value>(&line) else { continue; };
            let data = &record["payload"];
            if record["type"] != "turn_context" || data["turn_id"].as_str() != Some(turn) { continue; }
            let Some(model) = data["model"].as_str().map(str::trim).filter(|m| !m.is_empty() &&
                m.len() <= 256 && !m.chars().any(char::is_control) &&
                !matches!(m.to_ascii_lowercase().as_str(), "default" | "auto" | "unknown")) else { continue; };
            if selected.as_deref().is_some_and(|prior| prior != model) { return Ok(None); }
            selected = Some(model.to_owned());
        }
        Ok(selected)
    }

    /// Codex owns the registration. Resume never invents a local registration.
    pub(crate) fn read_dynamic_tools(&self, supplied: &Path, thread: &str) -> io::Result<Option<Vec<Value>>> {
        let file = self.open_rollout(supplied)?;
        if file.metadata()?.len() > 64 * 1024 * 1024 {
            return Ok(None);
        }
        read_dynamic_tools(BufReader::new(file.take(64 * 1024 * 1024 + 1)), thread)
    }
}

// Mirrors Codex history's latest_dynamic_tools: first SessionMeta, then latest
// owner-specific DynamicToolsUpdated or Compacted resume metadata. Fail closed
// if the bounded native history cannot establish the catalog.
fn read_dynamic_tools(mut input: impl BufRead, thread: &str) -> io::Result<Option<Vec<Value>>> {
    let mut first = true;
    let mut tools = None;
    let mut line = Vec::new();
    let mut total = 0;
    loop {
        line.clear();
        let len = (&mut input).take(16 * 1024 * 1024 + 1).read_until(b'\n', &mut line)?;
        if len == 0 { break; }
        total += len;
        if len > 16 * 1024 * 1024 || total > 64 * 1024 * 1024 {
            return Ok(None);
        }
        let Ok(record) = serde_json::from_slice::<Value>(&line) else {
            return Ok(None);
        };
        let payload = &record["payload"];
        if first {
            first = false;
            if record["type"] != "session_meta" || payload["id"].as_str() != Some(thread) {
                return Ok(None);
            }
            tools = payload["dynamic_tools"].as_array().cloned();
            continue;
        }
        let update = match record["type"].as_str() {
            Some("dynamic_tools_updated") => payload,
            Some("compacted") => &payload["resume_metadata"]["dynamic_tools"],
            _ => continue,
        };
        if update["thread_id"].as_str() == Some(thread) {
            tools = update["tools"].as_array().cloned();
        }
    }
    Ok(tools)
}

// Native rollout provenance, never user text pattern matching. The item, exact
// turn and raw text must all agree with the app-server history at projection.
fn realtime_presentation(record: &Value) -> Option<(String, Value)> {
    let payload = &record["payload"];
    if record["type"] != "response_item" || payload["type"] != "message" || payload["role"] != "user" {
        return None;
    }
    let id = payload["id"].as_str().filter(|id| !id.is_empty())?;
    let [part] = payload["content"].as_array()?.as_slice() else { return None; };
    if part["type"] != "input_text" { return None; }
    let text = part["text"].as_str()?;
    let handoff = &record["metadata"]["realtime_handoff"];
    let mode = handoff["mode"].as_str().filter(|mode| matches!(*mode,"start"|"steer"))
        .filter(|_| ["handoff_id","event_id","realtime_session_id"].iter().all(|key| handoff[*key].as_str().is_some_and(|value| !value.is_empty())));
    let typed = payload["internal_chat_message_metadata_passthrough"]["content_item_kinds"] == json!(["realtime_conversation.delegation"]);
    if mode.is_none() && !typed { return None; }
    let id = id.strip_prefix("msg_input_").unwrap_or(id);
    if id.is_empty() { return None; }
    Some((id.to_owned(),json!({"rawDigest":format!("{:x}", Sha256::digest(text.as_bytes())),"mode":mode})))
}

fn parse(mut input: impl BufRead) -> io::Result<BTreeMap<String, Value>> {
    const MAX_RECORD: usize = 1024 * 1024;
    let mut turns = BTreeMap::new();
    let mut roots = BTreeMap::new();
    let mut line = Vec::new();
    loop {
        line.clear();
        if (&mut input)
            .take(MAX_RECORD as u64 + 1)
            .read_until(b'\n', &mut line)?
            == 0
        {
            break;
        }
        if line.len() > MAX_RECORD {
            if line.last() != Some(&b'\n') {
                input.skip_until(b'\n')?;
            }
            continue;
        }
        let Ok(record) = serde_json::from_slice::<Value>(&line) else {
            continue;
        };
        let payload = &record["payload"];
        let Some(id) = payload["turn_id"].as_str().filter(|id| !id.is_empty()) else {
            continue;
        };
        if let Some(root) = payload["root_turn_id"]
            .as_str()
            .filter(|root| !root.is_empty() && *root != id)
        {
            roots.insert(id.to_owned(), root.to_owned());
        }
        if let Some((item, receipt)) = realtime_presentation(&record) {
            let turn = turns.entry(id.to_owned()).or_insert_with(|| json!({}));
            let items = &mut turn["realtimePresentationItems"];
            if items.is_null() { *items = json!({}); }
            if let Some(existing) = items.get(&item) {
                if existing != &receipt { items[item] = Value::Null; }
            } else { items[item] = receipt; }
            continue;
        }
        let fields = match record["type"].as_str() {
            Some("turn_context") => [("model", &payload["model"]), ("effort", &payload["effort"])],
            Some("token_usage_record") => {
                [("usage", &payload["turn_token_usage"]), ("", &Value::Null)]
            }
            _ if payload["type"] == "task_complete" => {
                [("duration_ms", &payload["duration_ms"]), ("", &Value::Null)]
            }
            _ => continue,
        };
        let turn = turns.entry(id.to_owned()).or_insert_with(|| json!({}));
        for (key, value) in fields {
            if !value.is_null() {
                turn[key] = value.clone();
            }
        }
    }
    for (inner, root) in roots {
        if turns.get(&root).is_none_or(|turn| {
            turn["model"].as_str().is_none_or(str::is_empty) && turn["usage"].is_null()
        }) {
            if let Some(turn) = turns.get(&inner) {
                let mut root_telemetry = turn.clone();
                if let Some(map)=root_telemetry.as_object_mut(){map.remove("realtimePresentationItems");}
                if let Some(existing)=turns.get(&root).and_then(|existing|existing.get("realtimePresentationItems")) {
                    root_telemetry["realtimePresentationItems"]=existing.clone();
                }
                turns.insert(root, root_telemetry);
            }
        }
    }
    Ok(turns)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_native_realtime_rollout_evidence_produces_a_presentation_receipt() {
        let mut record = json!({"type":"response_item","payload":{"type":"message","id":"msg_input_item","turn_id":"turn","role":"user","content":[{"type":"input_text","text":"<realtime_delegation><input>你好</input></realtime_delegation>"}]}});
        assert!(realtime_presentation(&record).is_none());
        record["metadata"]=json!({"realtime_handoff":{"event_id":"event","realtime_session_id":"voice","handoff_id":"handoff","mode":"steer"}});
        let result=parse(format!("{record}\n").as_bytes()).unwrap();
        assert_eq!(result["turn"]["realtimePresentationItems"]["item"]["mode"],"steer");
        assert!(result["turn"]["realtimePresentationItems"]["item"]["rawDigest"].as_str().is_some());
    }

    #[test]
    fn native_dynamic_registration_follows_only_the_owner_and_latest_receipt() {
        let log = |lines: &[Value]| lines.iter().map(Value::to_string).collect::<Vec<_>>().join("\n");
        let first = json!({"type":"session_meta","payload":{"id":"actual","dynamic_tools":[{"name":"a"}]}});
        let ancestor = json!({"type":"dynamic_tools_updated","payload":{"thread_id":"other","tools":[{"name":"bad"}]}});
        let update = json!({"type":"compacted","payload":{"resume_metadata":{"dynamic_tools":{"thread_id":"actual","tools":[{"name":"b"}]}}}});
        let clear = json!({"type":"dynamic_tools_updated","payload":{"thread_id":"actual","tools":[]}});
        assert_eq!(read_dynamic_tools(log(&[first.clone(), ancestor.clone(), update]).as_bytes(),"actual").unwrap(),Some(vec![json!({"name":"b"})]));
        assert_eq!(read_dynamic_tools(log(&[first.clone(), ancestor, clear]).as_bytes(),"actual").unwrap(),Some(vec![]));
        assert_eq!(read_dynamic_tools(log(&[first]).as_bytes(),"other").unwrap(),None);
    }

    #[test]
    fn merges_review_and_keeps_latest_usage_after_large_record() {
        let mut log = br#"{"type":"turn_context","payload":{"turn_id":"inner","root_turn_id":"outer","model":"codex","effort":"high"}}
{"type":"token_usage_record","payload":{"turn_id":"inner","turn_token_usage":{"total_tokens":3}}}
"#.to_vec();
        log.extend(std::iter::repeat_n(b'x', 1024 * 1024 + 10));
        log.extend_from_slice(
            br#"
{"type":"token_usage_record","payload":{"turn_id":"inner","turn_token_usage":{"total_tokens":7}}}
{"type":"event_msg","payload":{"type":"task_complete","turn_id":"inner","duration_ms":42}}"#,
        );
        let turns = parse(log.as_slice()).unwrap();
        assert_eq!(
            turns["outer"],
            json!({
                "model": "codex", "effort": "high", "usage": {"total_tokens": 7}, "duration_ms": 42
            })
        );
    }

    #[test]
    fn resolves_canonical_and_legacy_codex_rollout_paths_safely() {
        let dir = tempfile::tempdir().unwrap();
        let session = dir.path().join("sessions/2026/05/rollout.jsonl");
        std::fs::create_dir_all(session.parent().unwrap()).unwrap();
        std::fs::write(
            &session,
            r#"{"type":"turn_context","payload":{"turn_id":"t1","model":"gpt-5","effort":"medium"}}"#,
        )
        .unwrap();

        let paths = RolloutPaths {
            guest: PathBuf::from("/opt/agclio/agent-data/profiles/default/codex"),
            host: dir.path().to_path_buf(),
        };
        let canonical = paths
            .read(Path::new("/opt/agclio/agent-data/profiles/default/codex/sessions/2026/05/rollout.jsonl"))
            .unwrap();
        assert_eq!(canonical["t1"]["model"], "gpt-5");

        let legacy = paths
            .read(Path::new("/root/.codex/sessions/2026/05/rollout.jsonl"))
            .unwrap();
        assert_eq!(legacy["t1"]["effort"], "medium");

        assert!(paths.read(Path::new("/root/.codex/sessions/../auth.json")).is_err());
        assert!(paths.read(Path::new("/root/.codex/config.toml")).is_err());
    }
}
