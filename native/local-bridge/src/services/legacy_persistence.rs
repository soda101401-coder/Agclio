//! Read existing Go persistence without changing its storage or inferring session identity.
//! Native snapshots/restores and mutating operations require separate ownership/runtime work.
use super::{collect_memories, SharedStoreState};
#[path = "persistence_write.rs"]
mod persistence_write;
pub(super) use persistence_write::{checkpoint_scope, checkpoint_cleanup, history_export, locked, memory_write, settings_read, checkpoint_project, checkpoint_projects, checkpoint_write, memory_name, extract_memory_blocks};
use serde::Deserialize;
use serde_json::{json, Value};
use sha1::{Digest, Sha1};
use std::{collections::{BTreeMap, BTreeSet, HashMap}, fs, io, path::{Component, Path, PathBuf}};

type Result<T> = io::Result<T>;
fn invalid(message: &str) -> io::Error { io::Error::new(io::ErrorKind::InvalidData, message) }
fn required<'a>(query: &'a HashMap<String, String>, key: &str) -> Result<&'a str> {
    query.get(key).map(String::as_str).filter(|s| !s.trim().is_empty())
        .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, format!("missing {key}")))
}

// Never follow symlinks in the legacy store or accept absolute/traversing paths from state.
fn regular(root: &Path, relative: &Path) -> Result<PathBuf> {
    let mut path = root.to_path_buf();
    let mut components = relative.components().peekable();
    if components.peek().is_none() { return Err(invalid("empty store path")); }
    while let Some(component) = components.next() {
        let Component::Normal(name) = component else { return Err(invalid("unsafe store path")); };
        path.push(name);
        let meta = fs::symlink_metadata(&path)?;
        if (components.peek().is_some() && !meta.is_dir()) ||
            (components.peek().is_none() && !meta.is_file()) {
            return Err(invalid("store path is not a regular file"));
        }
    }
    Ok(path)
}
fn store_file(root: &Path, path: &Path) -> Result<Option<Vec<u8>>> {
    match regular(root, path) {
        Ok(file) => fs::read(file).map(Some),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(None),
        Err(e) => Err(e),
    }
}
fn json_file<T: serde::de::DeserializeOwned>(root: &Path, path: &Path) -> Result<Option<T>> {
    store_file(root, path)?.map(|bytes| serde_json::from_slice(&bytes).map_err(io::Error::other)).transpose()
}
fn null_default<'de, D, T>(deserializer: D) -> std::result::Result<T, D::Error>
where D: serde::Deserializer<'de>, T: Deserialize<'de> + Default {
    Ok(Option::<T>::deserialize(deserializer)?.unwrap_or_default())
}
#[derive(Default, Deserialize)]
struct HistoryState {
    #[serde(default, deserialize_with = "null_default")]
    chats: BTreeMap<String, ChatEntry>,
    #[serde(default, deserialize_with = "null_default")]
    applied: BTreeMap<String, Value>,
    #[serde(default, deserialize_with = "null_default")]
    excluded: BTreeMap<String, i64>,
}
#[derive(Deserialize)]
struct ChatEntry {
    file: String,
    title: String,
    agent: String,
    project: String,
    started: i64,
    updated: i64,
    #[serde(default)]
    edited: bool,
}
fn history_state(state: &SharedStoreState) -> Result<HistoryState> {
    let saved = json_file(&state.home_dir, Path::new(&state.state_rel()))?;
    if saved.is_none() {
        // An existing archive without its mapping cannot safely be assigned chat IDs.
        let directory = state.memory_root().join("history");
        match fs::read_dir(directory) {
            Ok(mut entries) => {
                if entries.next().is_some() { return Err(invalid("history exists without state.json")); }
            },
            Err(e) if e.kind() == io::ErrorKind::NotFound => {},
            Err(e) => return Err(e),
        }
    }
    Ok(saved.unwrap_or_default())
}
fn chat_file(state: &SharedStoreState, entry: &ChatEntry) -> Result<PathBuf> {
    let segments: Vec<_> = entry.file.split('/').collect();
    if segments.len() != 3 || segments[0] != "history" ||
        segments.iter().any(|s| s.is_empty() || *s == "." || *s == ".." || s.contains('\\')) ||
        !segments[2].ends_with(".md") || segments[2].eq_ignore_ascii_case("INDEX.md") {
        return Err(invalid("invalid legacy history file"));
    }
    regular(&state.home_dir, &Path::new(&state.memory_rel()).join(&entry.file))
}
fn chat_value(state: &SharedStoreState, id: &str, entry: &ChatEntry) -> Result<Value> {
    let path = chat_file(state, entry)?;
    Ok(json!({"chat_id": id, "title": entry.title, "agent": entry.agent, "project": entry.project,
        "file": entry.file, "path": path, "started": entry.started, "updated": entry.updated,
        "edited": entry.edited, "size": fs::metadata(&path)?.len()}))
}
fn project_path(state: &SharedStoreState, input: &str) -> Result<String> {
    let input = input.trim().strip_prefix("file://").unwrap_or(input.trim()).trim();
    if input.is_empty() { return Err(io::Error::new(io::ErrorKind::InvalidInput, "missing project")); }
    if crate::bootstrap::runtime_core().is_some() && state.home_dir.parent().is_some_and(|p|p.file_name()==Some(std::ffi::OsStr::new("rootfs"))) {
        let guest = if input == "~" { "/root".to_owned() }
            else if let Some(tail) = input.strip_prefix("~/") { format!("/root/{tail}") }
            else { input.to_owned() };
        let path=Path::new(&guest);
        if !path.is_absolute() || path.components().any(|c|c==Component::ParentDir) ||
            guest.contains('\0') || guest.contains('\r') || guest.contains('\n') {
            return Err(io::Error::new(io::ErrorKind::InvalidInput,"invalid guest project identity"));
        }
        let normalized:PathBuf=path.components().collect();
        return normalized.to_str().map(str::to_owned).ok_or_else(||invalid("invalid guest project encoding"));
    }
    let path = if input == "~" { state.home_dir.clone() }
        else if let Some(relative) = input.strip_prefix("~/") { state.home_dir.join(relative) }
        else { PathBuf::from(input) };
    if !path.is_absolute() || path.components().any(|c| c == Component::ParentDir) {
        return Err(io::Error::new(io::ErrorKind::InvalidInput, "project must be an absolute normalized path"));
    }
    // Keep the recorded identity when a project no longer exists.
    let path = match fs::canonicalize(&path) {
        Ok(p) => p,
        Err(e) if e.kind() == io::ErrorKind::NotFound => path,
        Err(e) => return Err(e),
    };
    path.to_str().map(str::to_owned).ok_or_else(|| invalid("invalid project path encoding"))
}
// Match the former Go memory search tokenizer and weighting. Simple Unicode
// lowercase preserves the character positions used for history snippets.
fn search_lower(value: &str) -> String {
    value.chars().map(|c| c.to_lowercase().next().unwrap_or(c)).collect()
}
fn words(value: &str) -> BTreeSet<String> {
    const STOP: &str = "the and for are but not you your yours with this that these those from have has had was were
        will would can could should shall may might must into onto about above below over under again then than them they
        their there here what when where which who whom why how all any both each few more most other some such only own
        same too very just also our ours its it's let lets i'm don't doesn't didn't can't won't please want need make
        made like use used using get got does did doing done been being now new one two out off yes okay thanks hey
        hello hii tell show give take see look way thing things something anything everything want wants";
    let stop: BTreeSet<&str> = STOP.split_whitespace().collect();
    search_lower(value).split(|c: char| !c.is_alphanumeric())
        .filter(|s| s.chars().count() >= 3 && !stop.contains(s))
        .map(|s| {
            if s.len() > 5 {
                for suffix in ["ing", "ies", "es", "ed", "s"] {
                    if let Some(base) = s.strip_suffix(suffix) {
                        if base.len() >= 4 { return base.to_owned(); }
                    }
                }
            }
            s.to_owned()
        }).collect()
}
pub(super) fn memory_read(state: &SharedStoreState, route: &str, query: &HashMap<String, String>) -> Result<Value> {
    let saved = history_state(state)?;
    match route {
        "history/list" => {
            let mut chats = Vec::new();
            for (id, entry) in &saved.chats {
                if saved.excluded.contains_key(id) { continue; }
                let mut chat = chat_value(state, id, entry)?;
                let mut file = fs::File::open(chat_file(state, entry)?)?;
                let mut hash = sha2::Sha256::new();
                let mut buffer = [0u8; 32768];
                loop {
                    let count = std::io::Read::read(&mut file, &mut buffer)?;
                    if count == 0 { break; }
                    hash.update(&buffer[..count]);
                }
                chat["text_sha256"] = json!(hex::encode(hash.finalize()));
                chats.push(chat);
            }
            chats.sort_by_key(|c| std::cmp::Reverse(c["updated"].as_i64().unwrap_or(0)));
            Ok(json!({"success": true, "chats": chats}))
        }
        "history/get" => {
            let id = required(query, "chat_id")?;
            let entry = saved.chats.get(id).filter(|_| !saved.excluded.contains_key(id))
                .ok_or_else(|| io::Error::new(io::ErrorKind::NotFound, "this chat has no saved history"))?;
            let text = fs::read_to_string(chat_file(state, entry)?)?;
            Ok(json!({"success": true, "chat": chat_value(state, id, entry)?, "text": text}))
        }
        "applied" => {
            let key = required(query, "key")?;
            let mut applied = json!({"key": key, "found": false});
            if let Some(record) = saved.applied.get(key) {
                if !record.is_object() { return Err(invalid("invalid applied memory record")); }
                applied["found"] = json!(true);
                // Do not disclose the stored before-images or internal state.
                for field in ["action", "id", "description", "error", "undone", "at"] {
                    if let Some(value) = record.get(field) { applied[field] = value.clone(); }
                }
            }
            Ok(json!({"success": true, "applied": applied}))
        }
        "search" => {
            let terms = words(query.get("q").map(String::as_str).unwrap_or(""));
            let project = query.get("project").filter(|s| !s.trim().is_empty())
                .map(|p| project_path(state, p)).transpose()?;
            let matches_project = |p: &str| project.as_ref().is_none_or(|wanted| wanted.as_str() == p);
            let mut memories: Vec<_> = collect_memories(&state.memory_root())?.into_iter()
                .filter(|m| m.scope == "global" || matches_project(&m.project))
                .filter_map(|m| {
                    let head = words(&format!("{} {}", m.file.strip_suffix(".md").unwrap_or(&m.file), m.description));
                    let body = words(&m.text);
                    let score: usize = terms.iter().map(|w| if head.contains(w) { 3 }
                        else if body.contains(w) { 1 } else { 0 }).sum();
                    (score > 0).then_some((score, m))
                }).collect();
            memories.sort_by_key(|(score, m)| (std::cmp::Reverse(*score), m.scope != "project", std::cmp::Reverse(m.updated), m.id.clone()));
            let mut history = Vec::new();
            if !terms.is_empty() {
                for (id, entry) in &saved.chats {
                    if saved.excluded.contains_key(id) || !matches_project(&entry.project) { continue; }
                    let text = fs::read_to_string(chat_file(state, entry)?)?;
                    let lower = search_lower(&text);
                    let score: usize = terms.iter().map(|w| lower.matches(w.as_str()).count()).sum();
                    if score == 0 { continue; }
                    // Locate the snippet in the same Unicode string that was searched; no byte slicing.
                    let first = terms.iter().filter_map(|w| lower.find(w.as_str())).min().unwrap_or(0);
                    let start = lower[..first].chars().count().saturating_sub(50);
                    let snippet: String = text.chars().skip(start).take(180).collect();
                    let mut hit = chat_value(state, id, entry)?;
                    hit["snippet"] = json!(snippet.split_whitespace().collect::<Vec<_>>().join(" "));
                    hit["score"] = json!(score);
                    history.push(hit);
                }
            }
            history.sort_by_key(|h| (std::cmp::Reverse(h["score"].as_u64().unwrap_or(0)),
                std::cmp::Reverse(h["updated"].as_i64().unwrap_or(0))));
            history.truncate(20);
            Ok(json!({"success": true, "memories": memories.into_iter().map(|(_,m)| m).collect::<Vec<_>>(),
                "history": history}))
        }
        _ => Err(invalid("unsupported memory read")),
    }
}

#[derive(Deserialize)]
struct CheckpointUnit {
    #[serde(default, deserialize_with = "null_default")]
    skipped: Vec<String>,
}
#[derive(Deserialize)]
struct CheckpointRecord {
    id: String,
    time: i64,
    kind: String,
    #[serde(default, deserialize_with = "null_default")]
    keys: Vec<String>,
    units: Vec<CheckpointUnit>,
    #[serde(flatten)]
    fields: BTreeMap<String, Value>,
}
impl CheckpointRecord {
    fn summary(&self) -> Value {
        let mut out = json!({"id": self.id, "time": self.time, "kind": self.kind,
            "repos": self.units.len(), "skipped": self.units.iter().map(|u| u.skipped.len()).sum::<usize>()});
        for name in ["agent","chat_id","title","mid_turn","late","took_ms","restored_from"] {
            if let Some(v) = self.fields.get(name) { out[name] = v.clone(); }
        }
        out
    }
}
const CHECKPOINT_PROJECTS: &str = ".antigem_bridge/checkpoints/projects";

fn checkpoint_project_key(project: &str) -> String {
    hex::encode(&Sha1::digest(project.as_bytes())[..8])
}

fn checkpoint_relative(project: &str) -> String {
    format!("{CHECKPOINT_PROJECTS}/{}", checkpoint_project_key(project))
}

fn checkpoint_directory_exists(root: &Path, directory: &Path, project: &str) -> Result<bool> {
    let meta: Option<Value> = json_file(root, &directory.join("project.json"))?;
    match meta {
        Some(meta) if meta.get("path").and_then(Value::as_str) == Some(project) => Ok(true),
        Some(_) => Err(invalid("checkpoint project identity mismatch")),
        None => match fs::symlink_metadata(root.join(directory)) {
            Ok(_) => Err(invalid("checkpoint project metadata missing")),
            Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(false),
            Err(e) => Err(e),
        },
    }
}

fn checkpoint_records(state: &SharedStoreState, input: &str) -> Result<Vec<CheckpointRecord>> {
    let project = project_path(state, input)?;
    let relative = checkpoint_relative(&project);
    let directory = Path::new(&relative);
    if !checkpoint_directory_exists(&state.home_dir, directory, &project)? {
        return Ok(Vec::new());
    }
    let mut records: Vec<CheckpointRecord> = json_file::<Option<Vec<CheckpointRecord>>>(&state.home_dir, &directory.join("records.json"))?
        .flatten().unwrap_or_default();
    // Legacy records are appended oldest-first. Prefer the most recently
    // published checkpoint when two records share a millisecond.
    records.reverse();
    records.sort_by_key(|r| std::cmp::Reverse(r.time));
    Ok(records)
}
pub(super) fn checkpoint_history(state: &SharedStoreState, query: &HashMap<String, String>) -> Result<Value> {
    let records = checkpoint_records(state, required(query, "project")?)?;
    let limit = query.get("limit").and_then(|s| s.parse::<usize>().ok()).filter(|n| *n > 0)
        .unwrap_or(records.len());
    Ok(json!({"success": true, "checkpoints": records.iter().take(limit).map(CheckpointRecord::summary).collect::<Vec<_>>()}))
}
pub(super) fn checkpoint_lookup(state: &SharedStoreState, body: &Value) -> Result<Value> {
    let project = body.get("project").and_then(Value::as_str).ok_or_else(|| invalid("missing project"))?;
    let keys = body.get("keys").and_then(Value::as_array).ok_or_else(|| invalid("missing keys"))?;
    let keys: BTreeSet<&str> = keys.iter().map(|key| key.as_str().ok_or_else(|| invalid("invalid key")))
        .collect::<Result<_>>()?;
    let mut out = BTreeMap::new();
    for record in checkpoint_records(state, project)? {
        if record.kind != "turn" { continue; }
        for key in &record.keys {
            if keys.contains(key.as_str()) { out.entry(key.clone()).or_insert_with(|| record.summary()); }
        }
    }
    Ok(json!({"success": true, "checkpoints": out}))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn memory_search_matches_legacy_stemming_and_stop_words() {
        assert_eq!(words("Please running tests updated projects the"), BTreeSet::from([
            "runn".to_owned(), "tests".to_owned(), "updat".to_owned(), "project".to_owned()
        ]));
        assert_eq!(words("the and please"), BTreeSet::new());
        assert_eq!(search_lower("İ测试"), "i测试");
    }
    #[test]
    fn reads_existing_history_without_changing_state() {
        let home = tempfile::tempdir().unwrap();
        let state = SharedStoreState { home_dir: home.path().into(), memory_namespace: None };
        let file = home.path().join(".antigem/memory/history/no-project/chat.md");
        fs::create_dir_all(file.parent().unwrap()).unwrap();
        fs::write(&file, "# preserved\n\n中文 searchable text").unwrap();
        let path = home.path().join(".antigem_bridge/memory/state.json");
        fs::create_dir_all(path.parent().unwrap()).unwrap();
        let original = json!({"chats":{"a":{"file":"history/no-project/chat.md","title":"preserved",
            "agent":"codex","project":"","started":1,"updated":2,"turns":3,"edited":true}},
            "applied":{},"excluded":{}});
        fs::write(&path, original.to_string()).unwrap();
        let reply = memory_read(&state,"history/get",&HashMap::from([("chat_id".into(),"a".into())])).unwrap();
        assert_eq!(reply["chat"]["edited"], true);
        assert_eq!(reply["text"], "# preserved\n\n中文 searchable text");
        assert_eq!(fs::read_to_string(&path).unwrap(), original.to_string());
        fs::write(&path, "{broken").unwrap();
        assert!(memory_read(&state,"history/list",&HashMap::new()).is_err());
    }
    #[test]
    fn checkpoint_lookup_keeps_newest_turn_and_legacy_counts() {
        let home = tempfile::tempdir().unwrap();
        let state = SharedStoreState { home_dir: home.path().into(), memory_namespace: None };
        let project = home.path().canonicalize().unwrap().join("gone");
        let project = project.to_str().unwrap();
        let hash = hex::encode(Sha1::digest(project.as_bytes()));
        let dir = home.path().join(".antigem_bridge/checkpoints/projects").join(&hash[..16]);
        fs::create_dir_all(&dir).unwrap();
        fs::write(dir.join("project.json"),json!({"path":project}).to_string()).unwrap();
        fs::write(dir.join("records.json"),json!([
            {"id":"a","time":1,"kind":"turn","keys":["k"],"units":[{}]},
            {"id":"b","time":2,"kind":"turn","keys":["k"],"units":[{"skipped":["big"]}]}
        ]).to_string()).unwrap();
        let reply=checkpoint_lookup(&state,&json!({"project":project,"keys":["k"]})).unwrap();
        assert_eq!(reply["checkpoints"]["k"]["id"],"b");
        assert_eq!(reply["checkpoints"]["k"]["skipped"],1);
    }
    #[test]
    fn rejects_traversal_and_symlink_in_saved_history() {
        let home = tempfile::tempdir().unwrap();
        let state = SharedStoreState { home_dir: home.path().into(), memory_namespace: None };
        let entry = ChatEntry {file:"history/../private.md".into(), title:"".into(),agent:"".into(),
            project:"".into(),started:0,updated:0,edited:false};
        assert!(chat_file(&state,&entry).is_err());
        let dir = home.path().join(".antigem/memory");
        fs::create_dir_all(&dir).unwrap();
        std::os::unix::fs::symlink(home.path(),dir.join("history")).unwrap();
        assert!(regular(home.path(),Path::new(".antigem/memory/history/test.md")).is_err());
    }
}
