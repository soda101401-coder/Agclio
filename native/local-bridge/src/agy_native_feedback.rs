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

// Store only diagnostic enums, numeric codes and strictly shaped recovery
// values. Free-text messages may contain prompts, credentials or tool args;
// inspect for known native markers, never persist the message itself.
const ERROR_ENUMS: &[&str] = &[
    "QUOTA_EXHAUSTED", "RESOURCE_EXHAUSTED", "UNAUTHENTICATED", "PERMISSION_DENIED",
    "MODEL_NOT_FOUND", "MODEL_UNAVAILABLE", "CONTEXT_LENGTH_EXCEEDED",
    "CONTEXT_WINDOW_EXCEEDED", "INTERNAL", "UNAVAILABLE", "DEADLINE_EXCEEDED",
    "INVALID_ARGUMENT", "NOT_FOUND", "FAILED_PRECONDITION", "ABORTED", "CANCELLED",
    "RATE_LIMIT_EXCEEDED", "TOO_MANY_REQUESTS", "ERROR", "UNKNOWN",
    "MAX_INVOCATIONS", "MAX_FORCED_INVOCATIONS", "MAX_TOKEN_BUDGET_EXCEEDED",
    "MAX_STEPS_EXCEEDED",
];

fn diagnostic_enum(text: &str) -> Option<&'static str> {
    ERROR_ENUMS.iter().copied().find(|v| v.eq_ignore_ascii_case(text.trim()))
}

fn recovery_stamp(text: &str) -> bool {
    let b = text.as_bytes();
    if !(20..=35).contains(&b.len()) { return false; }
    // RFC3339 lexical shape; the consumer verifies the calendar and offset.
    let fixed = [4, 7, 10, 13, 16];
    if b[4] != b'-' || b[7] != b'-' || b[10] != b'T' || b[13] != b':' || b[16] != b':' ||
        !(0..19).all(|i| fixed.contains(&i) || b[i].is_ascii_digit()) { return false; }
    let mut tail = &b[19..];
    if tail.first() == Some(&b'.') {
        tail = &tail[1..];
        let n = tail.iter().take_while(|c| c.is_ascii_digit()).count();
        if n == 0 || n > 9 { return false; }
        tail = &tail[n..];
    }
    tail == b"Z" || (tail.len() == 6 && matches!(tail[0], b'+' | b'-') &&
        tail[3] == b':' && [1, 2, 4, 5].iter().all(|i| tail[*i].is_ascii_digit()))
}

fn recovery_delay(text: &str) -> bool {
    if text.is_empty() || text.len() > 80 { return false; }
    let mut rest = text;
    let mut parts = 0;
    while !rest.is_empty() {
        let n = rest.bytes().take_while(|c| c.is_ascii_digit()).count();
        if n == 0 { return false; }
        rest = &rest[n..];
        if let Some(after) = rest.strip_prefix('.') {
            let n = after.bytes().take_while(|c| c.is_ascii_digit()).count();
            if n == 0 { return false; }
            rest = &after[n..];
        }
        let Some(unit) = ["ns", "us", "µs", "μs", "ms", "h", "m", "s"].iter()
            .find(|unit| rest.starts_with(**unit)) else { return false; };
        rest = &rest[unit.len()..];
        parts += 1;
        if parts > 8 { return false; }
    }
    true
}

fn recovery_fields(source: &Map<String, Value>) -> Map<String, Value> {
    let mut result = Map::new();
    for key in ["quotaResetTimeStamp", "quotaResetDelay", "retryDelay"] {
        if let Some(value) = source.get(key).and_then(Value::as_str) {
            if if key == "quotaResetTimeStamp" { recovery_stamp(value) } else { recovery_delay(value) } {
                result.insert(key.into(), Value::String(value.into()));
            }
        }
    }
    result
}

fn text_diagnostics(text: &str) -> Map<String, Value> {
    let mut result = Map::new();
    if let Some(reason) = diagnostic_enum(text) {
        result.insert("reason".into(), json!(reason));
    }
    // Whole transport markers observed by RimZ / T3; do not combine
    // arbitrary status words and numbers found in unrelated message text.
    let resource = text.contains("(ResourceExhausted, HTTP 429)") ||
        text.contains("RESOURCE_EXHAUSTED (code 429)") ||
        text.contains("Error 429, Message:");
    if resource { result.insert("code".into(), json!(429)); }
    let reset = text.rsplit_once("Resets in ").and_then(|(_, tail)| tail.split_whitespace().next())
        .map(|s| s.trim_end_matches(['.', ':'])).filter(|s| recovery_delay(s));
    let quota = text.split_whitespace().any(|s| s.trim_matches(|c: char| !c.is_ascii_alphabetic()).eq_ignore_ascii_case("quota"));
    let explicit = text.match_indices("reason:").any(|(i, _)| {
        text[i + 7..].trim_start().split(|c: char| !c.is_ascii_alphanumeric() && c != '_').next() == Some("QUOTA_EXHAUSTED")
    });
    if explicit || (resource && quota && reset.is_some()) {
        result.insert("reason".into(), json!("QUOTA_EXHAUSTED"));
    }
    let mut metadata = Map::new();
    for key in ["quotaResetTimeStamp", "quotaResetDelay", "retryDelay"] {
        let marker = format!("{key}:");
        if let Some(value) = text.rsplit_once(marker.as_str()).and_then(|(_, tail)| tail.trim_start().split_whitespace().next())
            .map(|s| s.trim_end_matches([']', ',', ';', '.'])) {
            if if key == "quotaResetTimeStamp" { recovery_stamp(value) } else { recovery_delay(value) } {
                metadata.insert(key.into(), json!(value));
            }
        }
    }
    if let Some(delay) = reset { metadata.entry("quotaResetDelay".to_owned()).or_insert_with(|| json!(delay)); }
    if !metadata.is_empty() { result.insert("metadata".into(), Value::Object(metadata)); }
    result
}

fn error_projection(value: &Value, depth: usize, budget: &mut usize) -> Option<Value> {
    if depth > 5 || *budget == 0 { return None; }
    *budget -= 1;
    match value {
        Value::Null | Value::Bool(false) => None,
        Value::String(text) if text.trim().is_empty() => None,
        Value::String(text) => {
            let mut fields = text_diagnostics(text);
            fields.insert("present".into(), json!(true));
            Some(Value::Object(fields))
        }
        Value::Object(obj) if obj.is_empty() => None,
        Value::Object(obj) => {
            let mut fields = Map::new();
            if let Some(code) = obj.get("code").and_then(|v| v.as_i64().or_else(|| v.as_str()?.parse::<i64>().ok()))
                .filter(|v| (-32768..=-32000).contains(v) || (100..=599).contains(v) || (0..=16).contains(v)) {
                fields.insert("code".into(), json!(code));
            }
            for key in ["reason", "status", "type"] {
                if let Some(reason) = obj.get(key).and_then(Value::as_str).and_then(diagnostic_enum) {
                    fields.insert(key.into(), json!(reason));
                }
            }
            let mut metadata = recovery_fields(obj);
            if let Some(native) = obj.get("metadata").and_then(Value::as_object) {
                metadata.extend(recovery_fields(native));
            }
            if !metadata.is_empty() { fields.insert("metadata".into(), Value::Object(metadata)); }
            // Traverse only documented error-envelope containers, not arbitrary
            // objects, headers, credentials, tool parameters, prompt or output.
            for key in ["error", "data", "details", "message"] {
                if let Some(projected) = obj.get(key).and_then(|v| error_projection(v, depth + 1, budget)) {
                    // The message is represented by sanitized diagnostic fields,
                    // never by its original content.
                    fields.insert(key.into(), projected);
                }
            }
            fields.insert("present".into(), json!(true));
            Some(Value::Object(fields))
        }
        Value::Array(values) if values.is_empty() => None,
        Value::Array(values) => {
            let selected: Vec<Value> = values.iter().take(8)
                .filter_map(|v| error_projection(v, depth + 1, budget)).collect();
            Some(if selected.is_empty() { json!({"present":true}) } else { Value::Array(selected) })
        }
        _ => Some(json!({"present":true})),
    }
}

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
    // No arbitrary free-text diagnostics, including nested message strings.
    // Bound both the traversal and serialized projection.
    let mut budget = 32;
    if let Some(error) = obj.get("error").and_then(|v| error_projection(v, 0, &mut budget)) {
        let bounded = if serde_json::to_vec(&error)?.len() <= 8192 { error } else { json!({"present":true}) };
        fields.insert("error".into(), bounded);
    }
    if let Some(tool) = obj.get("toolCall").and_then(Value::as_object) {
        let safe: Map<String, Value> = ["id", "name"].iter().filter_map(|key| {
            let value = tool.get(*key)?;
            value.as_str().filter(|s| s.len() <= 256)?;
            Some(((*key).to_owned(), value.clone()))
        }).collect();
        fields.insert("toolCall".into(), Value::Object(safe));
        if event == "PostToolUse" {
            let name = tool.get("name").and_then(Value::as_str).unwrap_or_default();
            let args = tool.get("args").and_then(Value::as_object);
            let identifier = |key: &str| args.and_then(|a| a.get(key)).and_then(Value::as_str)
                .filter(|s| !s.is_empty() && s.len() <= 256 &&
                    s.bytes().all(|c| c.is_ascii_alphanumeric() || matches!(c, b'_' | b'-' | b'.')));
            if name == "manage_task" {
                if let Some(action) = args.and_then(|a| a.get("Action")).and_then(Value::as_str)
                    .filter(|a| matches!(*a, "list" | "status" | "kill" | "send_input")) {
                    let mut task = json!({"action":action});
                    let prefix = format!("{id}/task-");
                    if let Some(task_id) = args.and_then(|a| a.get("TaskId")).and_then(Value::as_str)
                        .filter(|s| s.len() <= 280 && s.strip_prefix(prefix.as_str())
                            .is_some_and(|n| !n.is_empty() && n.len() <= 19 && n.bytes().all(|b| b.is_ascii_digit()))) {
                        task["taskId"] = json!(task_id);
                    }
                    fields.insert("taskOperation".into(), task);
                }
            } else if name == "call_mcp_tool" {
                if let (Some(server), Some(tool_name)) = (identifier("ServerName"), identifier("ToolName")) {
                    fields.insert("mcpIdentity".into(), json!({"server":server, "tool":tool_name}));
                }
            }
            // Never copy args, Input, CommandLine, Arguments or output.
        }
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
        assert_eq!(value["fields"]["error"]["present"], true);
        assert!(!value.to_string().contains("exit status 1"));
        assert!(value["fields"]["toolCall"].get("args").is_none());
        assert!(value["fields"].get("lastUserInput").is_none());
        assert_eq!(neutral_hook_reply("Stop"), r#"{"decision":""}"#);
        assert_eq!(neutral_hook_reply("PreInvocation"), "{}");
        assert!(hook_projection("PreToolUse", json!({"conversationId":"c"})).is_err());
        assert_eq!(hook_projection("Stop", json!({"conversationId":"c","fullyIdle":false}))
            .unwrap()["fields"]["fullyIdle"], false);
    }
    #[test]
    fn native_task_and_mcp_identifiers_are_projected_without_arguments() {
        let root = "12345678-1234-1234-1234-123456789abc";
        let id = format!("{root}/task-7");
        let task = hook_projection("PostToolUse", json!({"conversationId":root,"stepIdx":8,
            "toolCall":{"id":"call","name":"manage_task","args":{"Action":"send_input","TaskId":id,"Input":"secret"}}})).unwrap();
        assert_eq!(task["fields"]["taskOperation"]["taskId"], id);
        assert_eq!(task["fields"]["taskOperation"]["action"], "send_input");
        assert!(!task.to_string().contains("secret"));
        let foreign = hook_projection("PostToolUse", json!({"conversationId":root,
            "toolCall":{"name":"manage_task","args":{"Action":"kill","TaskId":"other/task-7"}}})).unwrap();
        assert!(foreign["fields"]["taskOperation"].get("taskId").is_none());
        let mcp = hook_projection("PostToolUse", json!({"conversationId":root,
            "toolCall":{"name":"call_mcp_tool","args":{"ServerName":"s_1","ToolName":"lookup","Arguments":{"token":"secret"}}}})).unwrap();
        assert_eq!(mcp["fields"]["mcpIdentity"]["server"], "s_1");
        assert_eq!(mcp["fields"]["mcpIdentity"]["tool"], "lookup");
        assert!(!mcp.to_string().contains("secret"));
    }
    #[test]
    fn structured_hook_errors_keep_only_bounded_diagnostics() {
        let value = hook_projection("Stop", json!({
            "conversationId":"root", "terminationReason":"ERROR",
            "error":{"code":429,"status":"RESOURCE_EXHAUSTED",
                "message":"private prompt secret-token",
                "details":[{"reason":"QUOTA_EXHAUSTED","metadata":{
                    "quotaResetTimeStamp":"2026-11-30T12:00:00Z",
                    "quotaResetDelay":"1h2.5s","apiKey":"secret-token"
                },"args":{"prompt":"private prompt"}}],
                "headers":{"Authorization":"secret-token"}}
        })).unwrap();
        let error = &value["fields"]["error"];
        assert_eq!(error["code"], 429);
        assert_eq!(error["details"][0]["reason"], "QUOTA_EXHAUSTED");
        assert_eq!(error["details"][0]["metadata"]["quotaResetDelay"], "1h2.5s");
        assert_eq!(error["details"][0]["metadata"]["quotaResetTimeStamp"], "2026-11-30T12:00:00Z");
        assert!(!value.to_string().contains("secret-token"));
        assert!(!value.to_string().contains("private prompt"));
        let legacy = hook_projection("Stop", json!({"conversationId":"root",
            "error":"RESOURCE_EXHAUSTED (code 429): Individual quota reached. Resets in 121h44m54s. secret-token"})).unwrap();
        assert_eq!(legacy["fields"]["error"]["reason"], "QUOTA_EXHAUSTED");
        assert_eq!(legacy["fields"]["error"]["metadata"]["quotaResetDelay"], "121h44m54s");
        assert!(!legacy.to_string().contains("secret-token"));
        assert!(!recovery_delay("1s-secret-token"));
        assert!(!recovery_stamp("2026-11-30T12:00:00Z-secret-token"));
        let mut budget = 32;
        let huge = json!({"details": vec![json!({"reason":"QUOTA_EXHAUSTED"}); 100]});
        assert_eq!(error_projection(&huge, 0, &mut budget).unwrap()["details"].as_array().unwrap().len(), 8);
        let mut budget = 32;
        assert!(error_projection(&json!(""), 0, &mut budget).is_none());
        assert!(error_projection(&json!(false), 0, &mut budget).is_none());
    }
    #[test]
    fn rejects_empty_and_conflicting_identity() {
        assert!(status_projection(json!({"conversation_id":""})).is_err());
        assert!(status_projection(json!({"conversation_id":"a","session_id":"b"})).is_err());
    }
}
