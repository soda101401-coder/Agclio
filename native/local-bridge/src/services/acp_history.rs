//! Read the native AGY 1.5 ACP history without starting a guest shell or agent.
use super::mcp_memory::{SharedStoreState, persistence_scope::{shared_profile, with_scope}};
use axum::{
    Json, Router,
    extract::State,
    http::{HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    routing::post,
};
use serde::Deserialize;
use serde_json::{Value, json};
use std::{
    fs::{self, File, OpenOptions},
    io::{self, BufRead, BufReader, Read, Seek, SeekFrom},
    os::unix::fs::OpenOptionsExt,
    path::{Path, PathBuf},
};

const LOG_LIMIT: u64 = 65_536;
const PROFILE_HEADER: &str = "x-agclio-agent-profile";
const DEFAULT_PROFILE: &str = "default";
const NOT_FOUND_ERR: &str = "未找到当前会话的原生记录。";

fn persistent_agy_home(files_dir: &Path, profile: &str) -> PathBuf {
    files_dir
        .join("agent-data")
        .join("profiles")
        .join(profile)
        .join("agy-home")
}

fn read_with_persistent_fallback(
    state: &SharedStoreState,
    headers: &HeaderMap,
    profile: &str,
    request: &Request,
) -> io::Result<Value> {
    let decoupled = persistent_agy_home(&state.home_dir, profile);
    if directory(&decoupled)? {
        match read(&decoupled, request) {
            Ok(body) => return Ok(body),
            Err(error) if error.kind() == io::ErrorKind::InvalidData && error.to_string() == NOT_FOUND_ERR => {}
            Err(error) => return Err(error),
        }
    }
    if profile!=DEFAULT_PROFILE { return Err(invalid(NOT_FOUND_ERR)); }
    with_scope(state, headers, |scoped| read(&scoped.home_dir, request))
}

#[derive(Deserialize)]
struct Request {
    root: String,
    selected: Option<String>,
    tasks: bool,
}

pub(super) fn routes<S: Clone + Send + Sync + 'static>(state: SharedStoreState) -> Router<S> {
    Router::new().route("/api/local/acp/agy/history", post(history)).with_state(state)
}

async fn history(State(state): State<SharedStoreState>, headers: HeaderMap, Json(request): Json<Request>) -> Response {
    if headers.get("x-agclio-persistence-environment").and_then(|value| value.to_str().ok()).is_none()
        || !native_id(&request.root)
        || request.selected.as_deref().is_some_and(|id| !native_id(id)) {
        return (StatusCode::BAD_REQUEST, Json(json!({"success": false, "error": "无效的 AGY 会话或运行环境。"}))).into_response();
    }
    let profile = match headers.get(PROFILE_HEADER).and_then(|value| value.to_str().ok()) {
        Some(raw) if shared_profile(raw) => raw.to_owned(),
        Some(_) => {
            return (StatusCode::BAD_REQUEST, Json(json!({"success": false, "error": "无效的配置档案名称。"}))).into_response();
        }
        None => DEFAULT_PROFILE.to_owned(),
    };
    match tokio::task::spawn_blocking(move || {
        read_with_persistent_fallback(&state, &headers, &profile, &request)
    }).await {
        Ok(Ok(body)) => Json(body).into_response(),
        Ok(Err(error)) => (StatusCode::UNPROCESSABLE_ENTITY,
            Json(json!({"success": false, "error": error.to_string()}))).into_response(),
        Err(_) => (StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({"success": false, "error": "无法读取 AGY 原生记录。"}))).into_response(),
    }
}

fn native_id(value: &str) -> bool {
    value.len() == 36 && value.bytes().enumerate().all(|(index, byte)| {
        if matches!(index, 8 | 13 | 18 | 23) { byte == b'-' } else { byte.is_ascii_hexdigit() }
    })
}

fn invalid(message: &str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, message)
}

fn directory(path: &Path) -> io::Result<bool> {
    match fs::symlink_metadata(path) {
        Ok(info) if info.is_dir() => Ok(true),
        Err(error) if error.kind() == io::ErrorKind::NotFound => Ok(false),
        _ => Err(invalid("无法安全读取 AGY 原生目录。")),
    }
}

fn file(path: &Path) -> io::Result<Option<File>> {
    match OpenOptions::new().read(true).custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK).open(path) {
        Ok(file) if file.metadata()?.is_file() => Ok(Some(file)),
        Err(error) if error.kind() == io::ErrorKind::NotFound => Ok(None),
        _ => Err(invalid("无法安全读取 AGY 原生文件。")),
    }
}

fn root_dir(home: &Path, id: &str) -> io::Result<PathBuf> {
    let data = home.join(".gemini");
    let mut found = None;
    if directory(&data)? {
        for profile in ["antigravity-cli", "antigravity-acp"] {
            let profile = data.join(profile);
            let brain = profile.join("brain");
            if directory(&profile)? && directory(&brain)? && directory(&brain.join(id))? {
                if found.is_some() { return Err(invalid("多个原生数据目录包含当前会话，无法确认归属。")); }
                found = Some(brain);
            }
        }
    }
    found.ok_or_else(|| invalid(NOT_FOUND_ERR))
}

fn json_files(path: &Path) -> io::Result<impl Iterator<Item = PathBuf> + use<>> {
    let entries = if directory(path)? {
        Some(fs::read_dir(path).map_err(|_| invalid("无法读取 AGY 原生目录。"))?)
    } else { None };
    Ok(entries.into_iter().flatten().filter_map(Result::ok)
        .map(|entry| entry.path()).filter(|path| path.extension().is_some_and(|ext| ext == "json")))
}

fn object(path: &Path, budget: &mut usize) -> io::Result<Value> {
    let mut data = Vec::new();
    file(path)?.ok_or_else(|| invalid("AGY 原生记录已变化。"))?
        .take(32_769).read_to_end(&mut data).map_err(|_| invalid("无法读取 AGY 原生记录。"))?;
    if data.len() > 32_768 || data.len() > *budget {
        return Err(invalid("原生记录超出读取范围，请使用官方终端。"));
    }
    *budget -= data.len();
    let row: Value = serde_json::from_slice(&data).map_err(|_| invalid("无效的 AGY 原生 JSON。"))?;
    if !row.is_object() { return Err(invalid("无效的 AGY 原生记录。")); }
    Ok(row)
}

fn log(path: &Path, tasks: bool) -> io::Result<(Option<Vec<Value>>, bool, usize)> {
    let logs = path.join("logs");
    if !directory(&logs)? { return Ok((None, false, 0)); }
    let names = if tasks { ["transcript_full.jsonl", "transcript.jsonl"] } else { ["transcript.jsonl", "transcript_full.jsonl"] };
    for name in names {
        let Some(mut file) = file(&logs.join(name))? else { continue };
        let size = file.metadata()?.len();
        let truncated = size > LOG_LIMIT;
        if truncated { file.seek(SeekFrom::Start(size - LOG_LIMIT))?; }
        let mut reader = BufReader::new(file.take(LOG_LIMIT));
        if truncated { reader.read_until(b'\n', &mut Vec::new())?; }
        let mut records = Vec::new();
        let mut skipped = 0;
        for line in reader.split(b'\n') {
            let line = line?;
            if line.iter().all(u8::is_ascii_whitespace) { continue; }
            match serde_json::from_slice::<Value>(&line) {
                Ok(value) if value.is_object() => records.push(value),
                _ => skipped += 1,
            }
        }
        return Ok((Some(records), truncated, skipped));
    }
    Ok((None, false, 0))
}

fn correlate(root: &str, child: &str, record: &Value, messages: &[Value]) -> Option<Value> {
    if record.get("conversationId").is_some_and(|id| id.as_str() != Some(child)) {
        return None;
    }
    let mut launch = None;
    for message in messages {
        if message["sender"].as_str() != Some(root) { continue; }
        let tool = &message["sourceMetadata"]["tool"];
        if tool.get("conversationId").is_some_and(|id| id.as_str() != Some(root)) { continue; }
        let call = &tool["toolCall"];
        let Some(id) = call["id"].as_str().filter(|id| !id.trim().is_empty() && id.len() <= 256) else { continue };
        let Some(name @ ("invoke_subagent" | "swarm")) = call["name"].as_str() else { continue };
        if name == "swarm" && !call["argumentsJson"].as_str().and_then(|args| serde_json::from_str::<Value>(args).ok())
            .and_then(|args| args["action"].as_str().map(|action| action.eq_ignore_ascii_case("add"))).unwrap_or(false) {
            continue;
        }
        if let Some((previous_id, previous_name, _)) = launch {
            if (previous_id, previous_name) != (id, name) { return None; }
        } else {
            launch = Some((id, name, message["content"].as_str().unwrap_or_default()));
        }
    }
    let (id, name, prompt) = launch?;
    let descriptor = &record["subagentDescriptor"];
    Some(json!({
        "sessionId": child, "launchToolId": id, "launchTool": name, "prompt": prompt,
        "role": descriptor["role"].as_str().unwrap_or_default(),
        "typeName": descriptor["typeName"].as_str().unwrap_or_default(),
        "nativeState": record["state"].as_str(),
    }))
}

fn read(home: &Path, request: &Request) -> io::Result<Value> {
    let brain = root_dir(home, &request.root)?;
    let parent = brain.join(&request.root).join(".system_generated");
    if !directory(&parent)? { return Err(invalid("未找到当前会话的原生记录。")); }
    if request.tasks {
        let (history, truncated, skipped) = log(&parent, true)?;
        return Ok(json!({"success": true, "history": history, "truncated": truncated, "skipped": skipped}));
    }

    let mut budget = 262_144;
    let mut children = Vec::new();
    let mut unverified = 0;
    let mut child_log = (None, false, 0);
    for record in json_files(&parent.join("subagents"))? {
        let Some(child) = record.file_stem().and_then(|name| name.to_str()).filter(|id| native_id(id)) else { continue };
        if child == request.root || request.selected.as_deref().is_some_and(|id| id != child) { continue; }
        if children.len() + unverified == 64 { return Err(invalid("原生记录超出读取范围，请使用官方终端。")); }
        let data = object(&record, &mut budget)?;
        let child_dir = brain.join(child);
        let child_data = child_dir.join(".system_generated");
        let mut messages = Vec::new();
        if directory(&child_dir)? && directory(&child_data)? {
            for inbox in json_files(&child_data.join("messages"))? {
                if inbox.file_name().is_some_and(|name| name == "read.json") { continue; }
                if messages.len() == 256 { return Err(invalid("原生记录超出读取范围，请使用官方终端。")); }
                messages.push(object(&inbox, &mut budget)?);
            }
        }
        if let Some(child) = correlate(&request.root, child, &data, &messages) {
            if request.selected.is_some() { child_log = log(&child_data, false)?; }
            children.push(child);
        } else {
            unverified += 1;
        }
    }
    if request.selected.is_some() && children.len() != 1 {
        return Err(invalid("无法确认子会话归属。"));
    }
    children.sort_by(|left, right| left["sessionId"].as_str().cmp(&right["sessionId"].as_str()));
    let (history, truncated, skipped) = child_log;
    Ok(json!({"success": true, "children": children, "unverifiedCount": unverified, "history": history,
        "truncated": truncated, "skipped": skipped}))
}

#[derive(Debug, Clone)]
pub(crate) struct LocalAcpSession {
    pub(crate) session_id: String,
    pub(crate) title: String,
    pub(crate) updated_at_ms: i64,
    pub(crate) archived: bool,
}

fn meta_store_path(home_dir: &Path, profile: &str) -> PathBuf {
    debug_assert!(shared_profile(profile));
    home_dir
        .join("agent-data")
        .join("profiles")
        .join(profile)
        .join("acp-session-meta.json")
}

fn load_meta_map(home_dir: &Path, profile: &str) -> serde_json::Map<String, Value> {
    let path = meta_store_path(home_dir, profile);
    fs::read(&path)
        .ok()
        .and_then(|bytes| serde_json::from_slice::<Value>(&bytes).ok())
        .and_then(|v| v.as_object().cloned())
        .unwrap_or_default()
}

fn save_meta_map(
    home_dir: &Path,
    profile: &str,
    map: &serde_json::Map<String, Value>,
) -> io::Result<()> {
    let path = meta_store_path(home_dir, profile);
    crate::services::storage::write_json_atomic(&path, &Value::Object(map.clone()))
        .map_err(io::Error::other)
}

pub(crate) fn update_session_meta(
    home_dir: &Path,
    profile: &str,
    session_id: &str,
    title: Option<&str>,
    archived: Option<bool>,
) -> io::Result<()> {
    if !shared_profile(profile){return Err(invalid("无效的配置档案名称。"));}
    let mut map = load_meta_map(home_dir, profile);
    let entry = map
        .entry(session_id.to_owned())
        .or_insert_with(|| json!({}));
    if !entry.is_object() {
        *entry = json!({});
    }
    if let Some(obj) = entry.as_object_mut() {
        if let Some(t) = title {
            obj.insert("title".to_owned(), Value::String(t.to_owned()));
        }
        if let Some(a) = archived {
            obj.insert("archived".to_owned(), Value::Bool(a));
        }
        obj.insert("updatedAtMs".to_owned(), json!(chrono::Utc::now().timestamp_millis()));
    }
    save_meta_map(home_dir, profile, &map)
}

pub(crate) fn delete_session_meta(
    home_dir: &Path,
    profile: &str,
    session_id: &str,
) -> io::Result<()> {
    if !shared_profile(profile){return Err(invalid("无效的配置档案名称。"));}
    let mut map = load_meta_map(home_dir, profile);
    if map.remove(session_id).is_some() {
        save_meta_map(home_dir, profile, &map)?;
    }
    Ok(())
}

pub(crate) fn list_local_sessions(home_dir: &Path, profile: &str) -> Vec<LocalAcpSession> {
    if !shared_profile(profile){return Vec::new();}
    let meta = load_meta_map(home_dir, profile);
    let mut seen = std::collections::BTreeMap::<String, LocalAcpSession>::new();
    let mut homes=vec![persistent_agy_home(home_dir,profile)];
    if profile==DEFAULT_PROFILE {homes.push(home_dir.to_path_buf());}
    for root in homes {
        let data = root.join(".gemini");
        if !directory(&data).unwrap_or(false) {
            continue;
        }
        for variant in ["antigravity-acp", "antigravity-cli"] {
            let brain = data.join(variant).join("brain");
            if !directory(&brain).unwrap_or(false) {
                continue;
            }
            let Ok(entries) = fs::read_dir(&brain) else { continue };
            for entry in entries.flatten() {
                let Some(name) = entry.file_name().to_str().map(str::to_owned) else { continue };
                if !native_id(&name) || !entry.file_type().is_ok_and(|t| t.is_dir()) {
                    continue;
                }
                let mtime_ms = entry
                    .metadata()
                    .ok()
                    .and_then(|m| m.modified().ok())
                    .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
                    .map(|d| d.as_millis() as i64)
                    .unwrap_or(0);
                let row_meta = meta.get(&name).and_then(Value::as_object);
                let title = row_meta
                    .and_then(|m| m.get("title"))
                    .and_then(Value::as_str)
                    .filter(|s| !s.is_empty())
                    .unwrap_or(&name)
                    .to_owned();
                let archived = row_meta
                    .and_then(|m| m.get("archived"))
                    .and_then(Value::as_bool)
                    .unwrap_or(false);
                seen.entry(name.clone())
                    .and_modify(|existing| {
                        if mtime_ms > existing.updated_at_ms {
                            existing.updated_at_ms = mtime_ms;
                        }
                    })
                    .or_insert(LocalAcpSession {
                        session_id: name,
                        title,
                        updated_at_ms: mtime_ms,
                        archived,
                    });
            }
        }
    }
    let mut rows: Vec<_> = seen.into_values().collect();
    rows.sort_by(|a, b| b.updated_at_ms.cmp(&a.updated_at_ms));
    rows
}

pub(crate) fn read_session_transcript(
    home_dir: &Path,
    profile: &str,
    session_id: &str,
) -> Option<Vec<Value>> {
    if !shared_profile(profile) || !native_id(session_id) {
        return None;
    }
    let mut homes=vec![persistent_agy_home(home_dir,profile)];
    if profile==DEFAULT_PROFILE {homes.push(home_dir.to_path_buf());}
    for root in homes {
        if let Ok(brain) = root_dir(&root, session_id) {
            let parent = brain.join(session_id).join(".system_generated");
            if let Ok((Some(records), _, _)) = log(&parent, true) {
                return Some(records);
            }
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    const ROOT: &str = "11111111-1111-1111-1111-111111111111";
    const CHILD: &str = "22222222-2222-2222-2222-222222222222";
    const OTHER: &str = "33333333-3333-3333-3333-333333333333";

    fn launch(sender: &str, owner: Option<&str>, id: &str, name: &str, args: Option<&str>) -> Value {
        let mut tool = json!({"toolCall": {"id": id, "name": name, "argumentsJson": args}});
        if let Some(owner) = owner { tool["conversationId"] = json!(owner); }
        json!({"sender": sender, "content": "Inspect the repository", "sourceMetadata": {"tool":tool}})
    }

    #[test]
    fn correlates_only_a_unique_native_launch_and_retains_native_state() {
        let record = json!({"conversationId": CHILD, "state": "SUBAGENT_STATE_ALIVE",
            "subagentDescriptor": {"typeName": "research", "role": "Researcher"}});
        let invoke = launch(ROOT, Some(ROOT), "call_1", "invoke_subagent", None);
        let send = launch(ROOT, Some(ROOT), "call_2", "send_message", None);
        let observed = correlate(ROOT, CHILD, &record, &[invoke.clone(), send]).unwrap();
        assert_eq!(observed["role"], "Researcher");
        assert_eq!(observed["nativeState"], "SUBAGENT_STATE_ALIVE");
        assert_eq!(observed["launchToolId"], "call_1");
        assert!(correlate(ROOT, CHILD, &record, &[launch(ROOT, None, "call_1", "invoke_subagent", None)]).is_some());
        assert!(correlate(ROOT, CHILD, &record, &[launch(ROOT, Some(OTHER), "call_1", "invoke_subagent", None)]).is_none());
        assert!(correlate(ROOT, CHILD, &record, &[launch(OTHER, Some(ROOT), "call_1", "invoke_subagent", None)]).is_none());
        assert!(correlate(ROOT, CHILD, &record, &[invoke.clone(), launch(ROOT, None, "call_2", "invoke_subagent", None)]).is_none());
        assert!(correlate(ROOT, CHILD, &json!({"conversationId": OTHER}), &[invoke]).is_none());
        assert!(correlate(ROOT, CHILD, &record, &[]).is_none());
        for (action, expected) in [(r#"{"action":"Add"}"#, true), (r#"{"action":"remove"}"#, false), ("", false)] {
            let message = launch(ROOT, Some(ROOT), "call_1", "swarm", Some(action));
            assert_eq!(correlate(ROOT, CHILD, &record, &[message]).is_some(), expected);
        }
    }

    #[test]
    fn reads_owned_child_and_tasks_from_the_native_profile() {
        let home = tempfile::tempdir().unwrap();
        let brain = home.path().join(".gemini/antigravity-acp/brain");
        let parent = brain.join(ROOT).join(".system_generated");
        let child = brain.join(CHILD).join(".system_generated");
        fs::create_dir_all(parent.join("subagents")).unwrap();
        fs::create_dir_all(parent.join("logs")).unwrap();
        fs::create_dir_all(child.join("logs")).unwrap();
        fs::create_dir_all(child.join("messages")).unwrap();
        fs::write(parent.join("subagents").join(format!("{CHILD}.json")), json!({
            "conversationId": CHILD, "state": "SUBAGENT_STATE_KILLED",
        }).to_string()).unwrap();
        fs::write(child.join("messages/launch.json"), launch(ROOT, Some(ROOT), "call_1", "invoke_subagent", None).to_string()).unwrap();
        fs::write(child.join("logs/transcript.jsonl"), b"{\"child\":1}\nbad\n").unwrap();
        fs::write(parent.join("logs/transcript_full.jsonl"), b"{\"root\":1}\n").unwrap();

        let selected = Request { root: ROOT.into(), selected: Some(CHILD.into()), tasks: false };
        let response = read(home.path(), &selected).unwrap();
        assert_eq!(response["children"][0]["nativeState"], "SUBAGENT_STATE_KILLED");
        assert_eq!(response["history"], json!([{"child":1}]));
        assert_eq!(response["skipped"], 1);
        let tasks = Request { root: ROOT.into(), selected: None, tasks: true };
        assert_eq!(read(home.path(), &tasks).unwrap()["history"], json!([{"root":1}]));

        fs::remove_file(child.join("messages/launch.json")).unwrap();
        assert!(read(home.path(), &selected).is_err());
        assert!(!native_id("../foreign"));
        fs::create_dir_all(home.path().join(".gemini/antigravity-cli/brain").join(ROOT)).unwrap();
        assert!(read(home.path(), &tasks).is_err());
    }

    #[test]
    fn native_legacy_history_is_only_owned_by_default_profile() {
        let home=tempfile::tempdir().unwrap();
        let root=home.path().join(".gemini/antigravity-acp/brain").join(ROOT).join(".system_generated/logs");
        fs::create_dir_all(&root).unwrap();fs::write(root.join("transcript_full.jsonl"),b"{\"origin\":\"default\"}\n").unwrap();
        assert_eq!(list_local_sessions(home.path(),"default").len(),1);
        assert!(list_local_sessions(home.path(),"work").is_empty());assert!(list_local_sessions(home.path(),"../bad").is_empty());
        assert!(read_session_transcript(home.path(),"work",ROOT).is_none());assert!(read_session_transcript(home.path(),"../bad",ROOT).is_none());
        assert!(read_session_transcript(home.path(),"default",ROOT).is_some());
        let work=persistent_agy_home(home.path(),"work").join(".gemini/antigravity-acp/brain").join(ROOT).join(".system_generated/logs");fs::create_dir_all(&work).unwrap();fs::write(work.join("transcript_full.jsonl"),b"{\"origin\":\"work\"}\n").unwrap();
        assert_eq!(read_session_transcript(home.path(),"work",ROOT).unwrap(),vec![json!({"origin":"work"})]);
        assert_eq!(read_session_transcript(home.path(),"default",ROOT).unwrap(),vec![json!({"origin":"default"})]);
    }

    #[test]
    fn reads_decoupled_persistent_agy_home_when_rootfs_stub_is_empty() {
        let files_dir = tempfile::tempdir().unwrap();
        // Empty bind-mount stub inside Linux rootfs
        fs::create_dir_all(files_dir.path().join("linux-runtimes/agclio-ubuntu/rootfs/root/.gemini")).unwrap();
        // Real decoupled persistent store
        let brain = files_dir
            .path()
            .join("agent-data/profiles/work/agy-home/.gemini/antigravity-acp/brain");
        let root_logs = brain.join(ROOT).join(".system_generated/logs");
        fs::create_dir_all(&root_logs).unwrap();
        fs::write(root_logs.join("transcript_full.jsonl"), b"{\"decoupled\":true}\n").unwrap();

        let state = SharedStoreState { home_dir: files_dir.path().to_path_buf(), memory_namespace: None };
        let mut headers = HeaderMap::new();
        headers.insert("x-agclio-persistence-environment", "agclio-ubuntu".parse().unwrap());
        let request = Request { root: ROOT.into(), selected: None, tasks: true };

        let response = read_with_persistent_fallback(&state, &headers, "work", &request).unwrap();
        assert_eq!(response["history"], json!([{"decoupled": true}]));
        assert!(shared_profile("work-1_prod"));
        assert!(!shared_profile("../escape"));
    }
}
