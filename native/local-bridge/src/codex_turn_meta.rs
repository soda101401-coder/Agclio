use serde::Deserialize;
use serde_json::{json, Value};
use std::{
    collections::BTreeMap,
    ffi::CString,
    fs::{File, OpenOptions},
    io::{self, BufRead, BufReader, Read},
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

    pub(crate) fn read(&self, supplied: &Path) -> io::Result<BTreeMap<String, Value>> {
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
        parse(BufReader::new(file))
    }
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
                turns.insert(root, turn.clone());
            }
        }
    }
    Ok(turns)
}

#[cfg(test)]
mod tests {
    use super::*;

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
