//! One-shot, local observer. No service, model calls, or provider control.
use serde_json::{json, Map, Value};
use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Write};
use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
use std::path::Path;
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

pub fn run(args: &[String]) -> io::Result<i32> {
    if let [kind, directory] = args {
        if kind == "statusline" {
            // With stack_with_default, empty stdout retains the built-in bar.
            // Malformed input or storage failure must not fail the CLI.
            let _ = collect_status(Path::new(directory), io::stdin().lock());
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
    fn rejects_empty_and_conflicting_identity() {
        assert!(status_projection(json!({"conversation_id":""})).is_err());
        assert!(status_projection(json!({"conversation_id":"a","session_id":"b"})).is_err());
    }
}
