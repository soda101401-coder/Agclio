//! Codex Cloud turn execution via `codex exec [resume <thread>] --cloud --json`.
//!
//! Aligned with AGY Cloud's wire contract (`native_ext.cloud = true`,
//! `native_ext.cloudProjectId`, `native_ext.cloudProfile` ownership fence) while
//! launching through the same runtime/proot envelope as `codex app-server`.

use std::{
    collections::{BTreeMap, HashMap},
    io::Read,
    path::Path,
    sync::{Arc, Mutex, OnceLock},
};

use serde_json::{json, Value};
use tokio::{
    io::{AsyncBufReadExt, AsyncReadExt},
    sync::oneshot,
};

use super::super::{
    driver::{DriverContext, DriverError},
    store::SessionStore,
    types::{
        now_ms, PlanEntry, ProviderId, RunPhase, RunState, SessionDelta, SessionKey,
        SessionMessage, SessionPlan, SessionSnapshot, ToolRecord, UsageSummary,
    },
};

#[derive(Clone, Debug)]
pub(crate) struct CodexCloudLaunch {
    pub core: String,
    pub binary: String,
    pub cwd: String,
    pub env: BTreeMap<String, String>,
}

static ACTIVE_CLOUD_TURNS: OnceLock<Mutex<HashMap<SessionKey, oneshot::Sender<()>>>> =
    OnceLock::new();

fn active_turns() -> &'static Mutex<HashMap<SessionKey, oneshot::Sender<()>>> {
    ACTIVE_CLOUD_TURNS.get_or_init(|| Mutex::new(HashMap::new()))
}

pub(crate) fn is_cloud_params(params: &Value) -> bool {
    params.get("cloud").and_then(Value::as_bool) == Some(true)
        || params.get("isCloud").and_then(Value::as_bool) == Some(true)
        || params
            .get("cloudProjectId")
            .or_else(|| params.get("cloudEnv"))
            .or_else(|| params.get("agclioComposer").and_then(|c| c.get("projectId")))
            .and_then(Value::as_str)
            .is_some_and(|s| !s.trim().is_empty())
}

pub(crate) fn is_cloud_session(store: &SessionStore, key: &SessionKey, params: &Value) -> bool {
    if is_cloud_params(params) || key.conversation_id.starts_with("codex-cloud-") {
        return true;
    }
    store
        .inspect_snapshot(key, |s| {
            s.native_ext.get("cloud").and_then(Value::as_bool) == Some(true)
                || s.native_ext.get("isCloud").and_then(Value::as_bool) == Some(true)
        })
        .unwrap_or(false)
}

fn extract_cloud_env(store: &SessionStore, key: &SessionKey, params: &Value) -> Option<String> {
    params
        .get("cloudProjectId")
        .or_else(|| params.get("cloudEnv"))
        .or_else(|| params.get("env"))
        .or_else(|| params.get("agclioComposer").and_then(|c| c.get("projectId")))
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned)
        .or_else(|| {
            store
                .inspect_snapshot(key, |s| {
                    s.native_ext
                        .get("cloudProjectId")
                        .and_then(Value::as_str)
                        .map(str::trim)
                        .filter(|v| !v.is_empty())
                        .map(str::to_owned)
                })
                .flatten()
        })
}

fn extract_prompt_text(input: &Value) -> String {
    if let Some(s) = input.as_str() {
        return s.trim().to_owned();
    }
    if let Some(s) = input.get("text").and_then(Value::as_str) {
        return s.trim().to_owned();
    }
    if let Some(arr) = input.as_array() {
        let joined = arr
            .iter()
            .filter_map(|item| {
                item.as_str()
                    .or_else(|| item.get("text").and_then(Value::as_str))
            })
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .collect::<Vec<_>>()
            .join("\n");
        if !joined.is_empty() {
            return joined;
        }
    }
    String::new()
}

pub(crate) const DEFAULT_CLOUD_ENV_ID: &str = "asenvcfg_base";

pub(crate) fn build_cloud_exec_argv(
    binary: &str,
    prompt: &str,
    env_id: Option<&str>,
    model: Option<&str>,
    thread_id: Option<&str>,
) -> Vec<String> {
    let mut argv = vec![binary.to_owned(), "exec".to_owned()];
    if let Some(tid) = thread_id.map(str::trim).filter(|s| !s.is_empty()) {
        argv.push("resume".to_owned());
        argv.push(tid.to_owned());
    }
    argv.push("--cloud".to_owned());
    if let Some(env) = env_id
        .map(str::trim)
        .filter(|s| !s.is_empty() && *s != DEFAULT_CLOUD_ENV_ID)
    {
        argv.push("--env".to_owned());
        argv.push(env.to_owned());
    }
    if let Some(m) = model.map(str::trim).filter(|s| !s.is_empty()) {
        argv.push("--model".to_owned());
        argv.push(m.to_owned());
    }
    argv.push("--json".to_owned());
    argv.push("--".to_owned());
    argv.push(prompt.to_owned());
    argv
}

fn cloud_id(prefix: &str) -> Result<String, DriverError> {
    let mut bytes = [0u8; 16];
    std::fs::File::open("/dev/urandom")
        .and_then(|mut file| file.read_exact(&mut bytes))
        .map_err(|e| DriverError::internal(format!("Failed to allocate Codex Cloud ID: {e}")))?;
    Ok(format!("{prefix}{}", hex::encode(bytes)))
}

pub(crate) fn create_cloud_session(
    store: &SessionStore,
    ctx: &DriverContext,
    params: Value,
) -> Result<SessionSnapshot, DriverError> {
    let conv_id = cloud_id("codex-cloud-")?;
    let key = SessionKey::validated(&ctx.profile, ProviderId::Codex, &conv_id)
        .map_err(DriverError::internal)?;
    let env_id = params
        .get("cloudProjectId")
        .or_else(|| params.get("cloudEnv"))
        .and_then(Value::as_str)
        .map(str::trim)
        .unwrap_or("")
        .to_owned();
    let mut snapshot = SessionSnapshot::empty(key);
    snapshot.native_ext = json!({
        "cloud": true,
        "cloudProjectId": env_id,
        "cloudProfile": ctx.profile,
        "cloudThreadId": Value::Null,
    });
    Ok(store.replace_snapshot(snapshot))
}

pub(crate) fn cancel_cloud_turn(key: &SessionKey) -> bool {
    if let Some(tx) = active_turns().lock().unwrap().remove(key) {
        let _ = tx.send(());
        true
    } else {
        false
    }
}

pub(crate) async fn send_cloud_turn(
    store: SessionStore,
    ctx: &DriverContext,
    launch: CodexCloudLaunch,
    key: SessionKey,
    input: Value,
    params: Value,
) -> Result<Value, DriverError> {
    let stored_profile = store
        .inspect_snapshot(&key, |s| {
            s.native_ext
                .get("cloudProfile")
                .and_then(Value::as_str)
                .map(str::to_owned)
        })
        .flatten();
    if stored_profile.as_deref().is_some_and(|p| p != ctx.profile) {
        return Err(DriverError::conflict(
            "Codex Cloud session belongs to another profile",
        ));
    }
    let prompt = extract_prompt_text(&input);
    if prompt.is_empty() {
        return Err(DriverError::bad_request("Codex Cloud prompt is empty"));
    }
    let env_id = extract_cloud_env(&store, &key, &params);
    let model = params
        .get("model")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned);
    let cloud_thread_id = store
        .inspect_snapshot(&key, |s| {
            s.native_ext
                .get("cloudThreadId")
                .and_then(Value::as_str)
                .map(str::trim)
                .filter(|v| !v.is_empty())
                .map(str::to_owned)
        })
        .flatten();
    let argv = build_cloud_exec_argv(
        &launch.binary,
        &prompt,
        env_id.as_deref(),
        model.as_deref(),
        cloud_thread_id.as_deref(),
    );
    let frame = serde_json::to_vec(&json!({
        "argv": argv,
        "env": launch.env,
        "owned_tree": true,
    }))
    .map_err(|e| DriverError::internal(format!("Failed to encode Codex Cloud launch: {e}")))?;

    let turn_id = cloud_id("cloud-turn-")?;
    let (mut child, _stdin, mut stdout, mut stderr) = crate::runtime_stdio::launch_runtime(
        Path::new(&launch.core),
        Path::new(&launch.cwd),
        &frame,
        None,
    )
    .await
    .map_err(|e| DriverError::internal(format!("Failed to launch Codex Cloud CLI: {e}")))?;

    let user_msg_id = format!("user-{turn_id}");
    store.apply_delta(
        &key,
        SessionDelta::MessageUpsert {
            message: SessionMessage {
                id: user_msg_id,
                role: "user".to_owned(),
                text: prompt,
                thought: None,
                tool_calls: Vec::new(),
                turn_id: Some(turn_id.clone()),
                streaming: false,
                meta: Value::Null,
                updated_at_ms: now_ms(),
                blocks: Vec::new(),
                content_rev: 0,
            },
        },
    );
    store.apply_delta(
        &key,
        SessionDelta::RunStateChanged {
            run_state: RunState {
                phase: RunPhase::Running,
                active_turn_id: Some(turn_id.clone()),
                status_text: Some("Codex Cloud".to_owned()),
                error: None,
            },
        },
    );

    let (cancel_tx, mut cancel_rx) = oneshot::channel::<()>();
    if let Some(prev) = active_turns().lock().unwrap().insert(key.clone(), cancel_tx) {
        let _ = prev.send(());
    }

    let turn_id_for_task = turn_id.clone();
    tokio::spawn(async move {
        let stderr_buf = Arc::new(tokio::sync::Mutex::new(Vec::<u8>::new()));
        let stderr_sink = stderr_buf.clone();
        let stderr_task = tokio::spawn(async move {
            let mut chunk = [0u8; 4096];
            while let Ok(n) = stderr.read(&mut chunk).await {
                if n == 0 {
                    break;
                }
                let mut guard = stderr_sink.lock().await;
                guard.extend_from_slice(&chunk[..n]);
                if guard.len() > 8192 {
                    let drop_n = guard.len() - 8192;
                    guard.drain(..drop_n);
                }
            }
        });

        let mut line = String::new();
        let mut saw_terminal = false;
        let mut canceled = false;
        loop {
            line.clear();
            tokio::select! {
                _ = &mut cancel_rx => {
                    canceled = true;
                    let _ = crate::runtime_stdio::terminate(&mut child).await;
                    break;
                }
                res = stdout.read_line(&mut line) => {
                    match res {
                        Ok(0) => break,
                        Ok(_) => {
                            let trimmed = line.trim();
                            if trimmed.is_empty() { continue; }
                            if let Ok(ev) = serde_json::from_str::<Value>(trimmed) {
                                if apply_cloud_jsonl_event(&store, &key, &turn_id_for_task, &ev) {
                                    saw_terminal = true;
                                }
                            }
                        }
                        Err(_) => break,
                    }
                }
            }
        }
        let status = child.wait().await.ok();
        let _ = stderr_task.await;
        active_turns().lock().unwrap().remove(&key);
        if canceled {
            store.apply_delta(
                &key,
                SessionDelta::RunStateChanged {
                    run_state: RunState {
                        phase: RunPhase::Idle,
                        active_turn_id: None,
                        status_text: None,
                        error: None,
                    },
                },
            );
        } else if !saw_terminal {
            let ok = status.is_some_and(|s| s.success());
            let err_text = if ok {
                None
            } else {
                let raw = String::from_utf8_lossy(&stderr_buf.lock().await).trim().to_owned();
                Some(if raw.is_empty() {
                    "Codex Cloud process exited with an error".to_owned()
                } else {
                    raw
                })
            };
            store.apply_delta(
                &key,
                SessionDelta::RunStateChanged {
                    run_state: RunState {
                        phase: if ok { RunPhase::Idle } else { RunPhase::Error },
                        active_turn_id: None,
                        status_text: None,
                        error: err_text,
                    },
                },
            );
        }
    });

    Ok(json!({ "turn": { "id": turn_id }, "cloud": true }))
}

/// Apply one `codex exec --cloud --json` JSONL event to `SessionStore`.
/// Returns `true` when the event is a terminal turn completion or failure.
pub(crate) fn apply_cloud_jsonl_event(
    store: &SessionStore,
    key: &SessionKey,
    turn_id: &str,
    ev: &Value,
) -> bool {
    let msg_id = format!("assistant-{turn_id}");
    match ev["type"].as_str() {
        Some("thread.started") => {
            if let Some(tid) = ev["thread_id"].as_str().filter(|s| !s.is_empty()) {
                store.apply_delta(
                    key,
                    SessionDelta::NativeExtPatched {
                        patch: json!({ "cloud": true, "cloudThreadId": tid }),
                    },
                );
            }
            false
        }
        Some("item.started" | "item.updated" | "item.completed") => {
            let completed = ev["type"].as_str() == Some("item.completed");
            let item = &ev["item"];
            let item_id = item["id"].as_str().unwrap_or(turn_id);
            match item["type"].as_str() {
                Some("agent_message") => {
                    let text = item["text"].as_str().unwrap_or("").to_owned();
                    store.apply_delta(
                        key,
                        SessionDelta::MessageUpsert {
                            message: SessionMessage {
                                id: format!("cloud-msg-{item_id}"),
                                role: "assistant".to_owned(),
                                text,
                                thought: None,
                                tool_calls: Vec::new(),
                                turn_id: Some(turn_id.to_owned()),
                                streaming: !completed,
                                meta: Value::Null,
                                updated_at_ms: now_ms(),
                                blocks: Vec::new(),
                                content_rev: 0,
                            },
                        },
                    );
                }
                Some("reasoning") => {
                    if let Some(text) = item["text"].as_str().filter(|s| !s.is_empty()) {
                        store.apply_delta(
                            key,
                            SessionDelta::ThoughtAppend {
                                message_id: msg_id,
                                turn_id: Some(turn_id.to_owned()),
                                delta: text.to_owned(),
                            },
                        );
                    }
                }
                Some("todo_list") => {
                    if let Some(items) = item["items"].as_array() {
                        let entries: Vec<PlanEntry> = items
                            .iter()
                            .filter_map(|e| {
                                let content = e["text"].as_str()?.trim();
                                if content.is_empty() { return None; }
                                let status = if e["completed"].as_bool().unwrap_or(false) {
                                    "completed"
                                } else {
                                    "pending"
                                };
                                Some(PlanEntry {
                                    content: content.to_owned(),
                                    status: status.to_owned(),
                                    priority: None,
                                })
                            })
                            .collect();
                        store.apply_delta(
                            key,
                            SessionDelta::PlanUpdated {
                                plan: SessionPlan {
                                    plan_id: turn_id.to_owned(),
                                    kind: "items".to_owned(),
                                    path: None,
                                    explanation: None,
                                    markdown: None,
                                    entries,
                                },
                            },
                        );
                    }
                }
                Some(other @ ("command_execution" | "file_change" | "mcp_tool_call" | "web_search")) => {
                    let status = match item["status"].as_str() {
                        Some("completed") => "SUCCESS",
                        Some("failed") => "FAILED",
                        _ => if completed { "SUCCESS" } else { "RUNNING" },
                    };
                    let kind = match other {
                        "command_execution" => "bash",
                        "file_change" => "edit_file",
                        "web_search" => "search",
                        _ => "mcp",
                    };
                    let command = item["command"]
                        .as_str()
                        .or_else(|| item["query"].as_str())
                        .or_else(|| item["tool"].as_str())
                        .map(str::to_owned);
                    let output = item["aggregated_output"]
                        .as_str()
                        .unwrap_or("")
                        .to_owned();
                    store.apply_delta(
                        key,
                        SessionDelta::ToolRecordUpsert {
                            message_id: msg_id,
                            turn_id: Some(turn_id.to_owned()),
                            tool: ToolRecord {
                                id: item_id.to_owned(),
                                kind: kind.to_owned(),
                                name: other.to_owned(),
                                status: status.to_owned(),
                                command,
                                output,
                                exit_code: item["exit_code"].as_i64().map(|v| v as i32),
                                meta: item.clone(),
                            },
                        },
                    );
                }
                _ => {}
            }
            false
        }
        Some("turn.completed") => {
            if let Some(u) = ev.get("usage") {
                let input_tokens = u["input_tokens"].as_u64().unwrap_or(0);
                let cached = u["cached_input_tokens"].as_u64().unwrap_or(0);
                let output_tokens = u["output_tokens"].as_u64().unwrap_or(0);
                store.apply_delta(
                    key,
                    SessionDelta::UsageUpdated {
                        usage: UsageSummary {
                            input_tokens,
                            output_tokens,
                            cached_input_tokens: cached,
                            total_tokens: input_tokens.saturating_add(output_tokens),
                            ..UsageSummary::default()
                        },
                    },
                );
            }
            store.apply_delta(
                key,
                SessionDelta::RunStateChanged {
                    run_state: RunState {
                        phase: RunPhase::Idle,
                        active_turn_id: None,
                        status_text: None,
                        error: None,
                    },
                },
            );
            true
        }
        Some("turn.failed" | "error") => {
            let err_msg = ev["error"]["message"]
                .as_str()
                .or_else(|| ev["message"].as_str())
                .unwrap_or("Codex Cloud turn failed")
                .to_owned();
            store.apply_delta(
                key,
                SessionDelta::RunStateChanged {
                    run_state: RunState {
                        phase: RunPhase::Error,
                        active_turn_id: None,
                        status_text: None,
                        error: Some(err_msg),
                    },
                },
            );
            true
        }
        _ => false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn builds_cloud_exec_argv_omits_default_managed_env_id() {
        let argv = build_cloud_exec_argv(
            "/usr/bin/codex",
            "check status",
            Some(DEFAULT_CLOUD_ENV_ID),
            Some("gpt-6.2-sol"),
            None,
        );
        assert_eq!(
            argv,
            vec![
                "/usr/bin/codex",
                "exec",
                "--cloud",
                "--model",
                "gpt-6.2-sol",
                "--json",
                "--",
                "check status",
            ]
        );
    }

    #[test]
    fn builds_cloud_exec_argv_for_new_and_resumed_threads() {
        let fresh = build_cloud_exec_argv("/usr/bin/codex", "fix tests", Some("env-1"), Some("gpt-5.4"), None);
        assert_eq!(
            fresh,
            vec!["/usr/bin/codex", "exec", "--cloud", "--env", "env-1", "--model", "gpt-5.4", "--json", "--", "fix tests"]
        );
        let resumed = build_cloud_exec_argv("/usr/bin/codex", "continue", None, None, Some("thr-9"));
        assert_eq!(
            resumed,
            vec!["/usr/bin/codex", "exec", "resume", "thr-9", "--cloud", "--json", "--", "continue"]
        );
    }

    #[test]
    fn projects_codex_exec_cloud_jsonl_stream() {
        let store = SessionStore::new();
        let key = SessionKey::validated("default", ProviderId::Codex, "codex-cloud-1").unwrap();
        assert!(!apply_cloud_jsonl_event(&store, &key, "t1", &json!({ "type": "thread.started", "thread_id": "thr-cloud-7" })));
        assert!(!apply_cloud_jsonl_event(&store, &key, "t1", &json!({
            "type": "item.completed",
            "item": { "id": "i1", "type": "agent_message", "text": "Patched cloud repo." }
        })));
        assert!(apply_cloud_jsonl_event(&store, &key, "t1", &json!({
            "type": "turn.completed",
            "usage": { "input_tokens": 100, "cached_input_tokens": 20, "output_tokens": 50 }
        })));
        let snap = store.snapshot(&key).expect("snapshot");
        assert_eq!(snap.native_ext["cloud"], true);
        assert_eq!(snap.native_ext["cloudThreadId"], "thr-cloud-7");
        assert_eq!(snap.messages[0].text, "Patched cloud repo.");
        assert_eq!(snap.usage.total_tokens, 150);
        assert_eq!(snap.run_state.phase, RunPhase::Idle);
    }
}
