//! One-shot, local observer. No service, model calls, or provider control.
use serde_json::{json, Map, Value};
use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Write};
use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
use std::path::Path;
use std::os::unix::process::ExitStatusExt;
use std::process::{Command, Stdio};
use std::time::{SystemTime, UNIX_EPOCH};

const MAX_PAYLOAD: u64 = 256 * 1024;
const STATUS_FIELDS: &[&str] = &[
    "conversation_id", "session_id", "version", "email", "plan_tier",
    "model", "context_window", "quota", "agent_state", "subagents",
    "task_count", "pending_input_count", "tool_confirmation_pending",
    "cost", "cycle_mode", "exceeds_200k_tokens", "product",
];

fn invalid() -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, "invalid feedback payload")
}

fn valid_directory(path: &Path) -> io::Result<()> {
    let meta = fs::symlink_metadata(path)?;
    if !path.is_absolute() || !meta.is_dir() || meta.uid() != unsafe { libc::geteuid() }
        || meta.mode() & 0o077 != 0
    {
        return Err(invalid());
    }
    Ok(())
}

fn status_projection(value: Value) -> io::Result<Value> {
    let obj = value.as_object().ok_or_else(invalid)?;
    if obj.get("product").and_then(Value::as_str).is_some_and(|p| p != "antigravity") {
        return Err(invalid());
    }
    let id = obj.get("conversation_id").and_then(Value::as_str).ok_or_else(invalid)?;
    if id.trim().is_empty() || id.len() > 256 {
        return Err(invalid());
    }
    if obj.get("session_id").and_then(Value::as_str).is_some_and(|other| other != id) {
        return Err(invalid());
    }
    // Do not project arbitrary transcript paths, prompts, or workspace content.
    // Preserve every native quota bucket and explicit null/zero.
    let filtered: Map<String, Value> = STATUS_FIELDS.iter()
        .filter_map(|key| obj.get(*key).map(|v| ((*key).to_owned(), v.clone())))
        .collect();
    Ok(Value::Object(filtered))
}

fn save(directory: &Path, name: &str, payload: Value) -> io::Result<()> {
    valid_directory(directory)?;
    let now = SystemTime::now().duration_since(UNIX_EPOCH).map_err(|_| invalid())?;
    let target = directory.join(name);
    let temp = directory.join(format!(".feedback-{}-{}", std::process::id(), now.as_nanos()));
    let result = (|| {
        let mut file = OpenOptions::new().write(true).create_new(true)
            .mode(0o600).custom_flags(libc::O_NOFOLLOW).open(&temp)?;
        serde_json::to_writer(&mut file, &json!({
            "observed_at_ms": now.as_millis() as u64,
            "payload": payload
        }))?;
        file.flush()?;
        fs::rename(&temp, target)?;
        Ok(())
    })();
    if result.is_err() { let _ = fs::remove_file(&temp); }
    result
}

fn collect_status(directory: &Path, input: impl Read) -> io::Result<()> {
    // Short non-blocking lock, scoped to a launch, prevents overlapping writers.
    valid_directory(directory)?;
    let lock: File = OpenOptions::new().write(true).create(true)
        .mode(0o600).custom_flags(libc::O_NOFOLLOW).open(directory.join("status.lock"))?;
    use std::os::fd::AsRawFd;
    if unsafe { libc::flock(lock.as_raw_fd(), libc::LOCK_EX | libc::LOCK_NB) } != 0 {
        return Ok(());
    }
    let mut data = Vec::new();
    input.take(MAX_PAYLOAD + 1).read_to_end(&mut data)?;
    if data.len() as u64 > MAX_PAYLOAD { return Err(invalid()); }
    let payload = status_projection(serde_json::from_slice(&data)?)?;
    save(directory, "statusline.json", payload)
}

const HOOK_EVENTS: &[&str] = &["SessionStart", "PreInvocation", "PostInvocation", "PostToolUse", "Stop"];

fn hook_projection(event: &str, value: Value) -> io::Result<Value> {
    if !HOOK_EVENTS.contains(&event) { return Err(invalid()); }
    let obj = value.as_object().ok_or_else(invalid)?;
    let id = obj.get("conversationId").and_then(Value::as_str).ok_or_else(invalid)?;
    if id.trim().is_empty() || id.len() > 256 { return Err(invalid()); }
    if obj.get("hookEventName").and_then(Value::as_str).is_some_and(|name| name != event) {
        return Err(invalid());
    }
    let mut fields = Map::new();
    for key in ["conversationId", "parentConversationId", "rootConversationId", "modelName",
        "executionNum", "invocationNum", "initialNumSteps", "stepIdx", "fullyIdle",
        "terminationReason", "continuationActive"] {
        if let Some(v) = obj.get(key) {
            if v.is_null() || v.is_boolean() || v.is_u64() ||
                v.as_str().is_some_and(|s| s.len() <= 512) {
                fields.insert(key.to_owned(), v.clone());
            }
        }
    }
    // Do not persist the prompt, tool arguments, transcripts, or model output.
    // Error is a native runtime field; bound its size.
    if let Some(error) = obj.get("error").and_then(Value::as_str) {
        fields.insert("error".into(), Value::String(error.chars().take(512).collect()));
    }
    if let Some(tool) = obj.get("toolCall").and_then(Value::as_object) {
        let safe: Map<String, Value> = ["id", "name"].iter().filter_map(|key| {
            let value = tool.get(*key)?;
            value.as_str().filter(|s| s.len() <= 256)?;
            Some(((*key).to_owned(), value.clone()))
        }).collect();
        fields.insert("toolCall".into(), Value::Object(safe));
    }
    Ok(json!({"event":event, "fields":fields}))
}

fn collect_hook(directory: &Path, event: &str, input: impl Read) -> io::Result<()> {
    valid_directory(directory)?;
    let mut data = Vec::new();
    input.take(MAX_PAYLOAD + 1).read_to_end(&mut data)?;
    if data.len() as u64 > MAX_PAYLOAD { return Err(invalid()); }
    let projected = hook_projection(event, serde_json::from_slice(&data)?)?;
    use std::os::fd::AsRawFd;
    let lock = OpenOptions::new().write(true).create(true)
        .mode(0o600).custom_flags(libc::O_NOFOLLOW).open(directory.join("hooks.lock"))?;
    if unsafe { libc::flock(lock.as_raw_fd(), libc::LOCK_EX | libc::LOCK_NB) } != 0 {
        // Observations are best effort; never delay the native execution loop.
        return Ok(());
    }
    let old = OpenOptions::new().read(true).custom_flags(libc::O_NOFOLLOW)
        .open(directory.join("hooks.json"));
    let mut events: Vec<Value> = match old {
        Ok(file) => {
            let mut data = Vec::new();
            file.take(MAX_PAYLOAD + 1).read_to_end(&mut data)?;
            if data.len() as u64 > MAX_PAYLOAD { return Err(invalid()); }
            let snapshot: Value = serde_json::from_slice(&data)?;
            snapshot.get("payload").and_then(Value::as_array).cloned().ok_or_else(invalid)?
        }
        Err(e) if e.kind() == io::ErrorKind::NotFound => Vec::new(),
        Err(e) => return Err(e),
    };
    let next = events.last().and_then(|e| e.get("sequence")).and_then(Value::as_u64)
        .unwrap_or(0).checked_add(1).ok_or_else(invalid)?;
    let now = SystemTime::now().duration_since(UNIX_EPOCH).map_err(|_| invalid())?;
    events.push(json!({"sequence":next, "observed_at_ms":now.as_millis() as u64, "payload":projected}));
    if events.len() > 48 { events.drain(..events.len() - 48); }
    // Bound snapshot by bytes too, independent of how many events it contains.
    while serde_json::to_vec(&events)?.len() > (MAX_PAYLOAD as usize - 1024) && events.len() > 1 {
        events.remove(0);
    }
    save(directory, "hooks.json", Value::Array(events))
}

fn neutral_hook_reply(event: &str) -> &'static str {
    if event == "Stop" { r#"{"decision":""}"# } else { "{}" }
}

/// Forward the original native statusline command exactly once. Its input is
/// streamed unchanged, even when too large or malformed to collect. No raw
/// JSON file is written, no stdout/stderr from the collector, no persistent
/// settings changes. Preserve original rendering and exit status.
fn forward_status(directory: &Path, command: &str, mut input: impl Read) -> io::Result<i32> {
    let mut child = match Command::new("sh").arg("-c").arg(command)
        .stdin(Stdio::piped()).stdout(Stdio::inherit()).stderr(Stdio::inherit()).spawn() {
        Ok(child) => child,
        Err(_) => return Ok(127),
    };
    let mut child_input = child.stdin.take();
    let mut captured = Vec::new();
    let mut complete = true;
    let mut collect = true;
    let mut buf = [0u8; 8192];
    loop {
        let n = match input.read(&mut buf) {
            Ok(0) => break,
            Ok(n) => n,
            Err(error) if error.kind() == io::ErrorKind::Interrupted => continue,
            Err(_) => { complete = false; break; }
        };
        if collect {
            if captured.len() + n <= MAX_PAYLOAD as usize {
                captured.extend_from_slice(&buf[..n]);
            } else {
                collect = false;
                captured.clear();
            }
        }
        if let Some(writer) = child_input.as_mut() {
            if writer.write_all(&buf[..n]).is_err() {
                // The original command may deliberately stop reading early.
                // Close its pipe but keep draining the original stdin.
                child_input = None;
            }
        }
    }
    drop(child_input);
    if collect && complete { let _ = collect_status(directory, captured.as_slice()); }
    let status = child.wait()?;
    Ok(status.code().unwrap_or_else(|| 128 + status.signal().unwrap_or(1)))
}

pub fn run(args: &[String]) -> io::Result<i32> {
    if let [kind, directory, command] = args {
        if kind == "statusline-forward" {
            return forward_status(Path::new(directory), command, io::stdin().lock());
        }
    }
    if let [kind, directory] = args {
        if kind == "statusline" {
            // With stack_with_default, empty stdout retains the built-in bar.
            // Malformed input or storage failure must not fail the CLI.
            let _ = collect_status(Path::new(directory), io::stdin().lock());
            return Ok(0);
        }
    }
    if let [kind, directory, event] = args {
        if kind == "hook" && HOOK_EVENTS.contains(&event.as_str()) {
            let _ = collect_hook(Path::new(directory), event, io::stdin().lock());
            println!("{}", neutral_hook_reply(event));
            return Ok(0);
        }
    }
    Err(invalid())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn projection_retains_zero_unknown_and_all_quota_groups() {
        let value = status_projection(json!({
            "conversation_id":"c", "session_id":"c", "product":"antigravity",
            "task_count":0, "pending_input_count":null,
            "quota":{"gemini":{"remaining_fraction":0}, "third-party":{"remaining_amount":8}},
            "lastUserInput":"private", "transcript_path":"/private"
        })).unwrap();
        assert_eq!(value["task_count"], 0);
        assert!(value["pending_input_count"].is_null());
        assert_eq!(value["quota"]["third-party"]["remaining_amount"], 8);
        assert!(value.get("lastUserInput").is_none());
        assert!(value.get("transcript_path").is_none());
    }

    #[test]
    fn hooks_are_observational_and_preserve_native_result() {
        let value = hook_projection("PostToolUse", json!({
            "conversationId":"child", "stepIdx":0, "toolCall":{"id":"t", "name":"run_command", "args":{"secret":"x"}},
            "error":"exit status 1", "lastUserInput":"private", "modelOutput":"private"
        })).unwrap();
        assert_eq!(value["fields"]["stepIdx"], 0);
        assert_eq!(value["fields"]["error"], "exit status 1");
        assert!(value["fields"]["toolCall"].get("args").is_none());
        assert!(value["fields"].get("lastUserInput").is_none());
        assert_eq!(neutral_hook_reply("Stop"), r#"{"decision":""}"#);
        assert_eq!(neutral_hook_reply("PreInvocation"), "{}");
        assert!(hook_projection("PreToolUse", json!({"conversationId":"c"})).is_err());
        assert_eq!(hook_projection("Stop", json!({"conversationId":"c","fullyIdle":false}))
            .unwrap()["fields"]["fullyIdle"], false);
    }
    #[test]
    fn rejects_empty_and_conflicting_identity() {
        assert!(status_projection(json!({"conversation_id":""})).is_err());
        assert!(status_projection(json!({"conversation_id":"a","session_id":"b"})).is_err());
    }
}
