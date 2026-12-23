//! Codex ProviderDriver backed directly by the native Rust Codex stdio host.

use super::codex_projection::{
    build_codex_snapshot, extract_config_options, merge_config_options, project_owned_codex_frame,
    publish_codex_resume,
};
use crate::{
    codex_attachment, codex_host,
    codex_stdio::{self, Codex},
    codex_turn_meta::RolloutPaths,
    permissions::codex as codex_perms,
    session_runtime::{
        driver::{BoxFuture, DriverContext, DriverError, ProviderDriver},
        store::SessionStore,
        types::{
            now_ms, ProviderId, RunPhase, RunState, SessionAttachment, SessionDelta, SessionKey,
            SessionSnapshot, SessionSummary,
        },
    },
};
use base64::Engine as _;
use serde_json::{json, Value};
use std::{
    collections::HashSet,
    sync::{Arc, Mutex},
    time::Duration,
};
use tokio::time::Instant;

const INLINE_IMAGE_BUDGET_BYTES: usize = 4 * 1024 * 1024;
const MAX_INLINE_TEXT_BYTES: usize = 512 * 1024;

#[cfg(test)]
type MockRpcFn = Arc<dyn Fn(&str, Value) -> Value + Send + Sync>;

#[derive(Clone)]
pub enum CodexSource {
    Direct(Codex),
    Hosted(codex_host::Host),
    #[cfg(test)]
    Mock(MockRpcFn, Option<RolloutPaths>),
}

pub struct CodexDriver {
    source: CodexSource,
    store: SessionStore,
    attached_generations: Arc<Mutex<HashSet<u64>>>,
    native_team: Option<(crate::services::mcp_team::TeamMcpState, std::net::SocketAddr)>,
}

impl CodexDriver {
    pub fn new(source: CodexSource, store: SessionStore) -> Self {
        Self {
            source,
            store,
            attached_generations: Arc::new(Mutex::new(HashSet::new())),
            native_team: None,
        }
    }

    pub(crate) fn with_native_team(mut self, team: Option<(crate::services::mcp_team::TeamMcpState, std::net::SocketAddr)>) -> Self {
        self.native_team = team;
        self
    }

    fn resolve_codex(&self, ctx: &DriverContext) -> Result<Codex, DriverError> {
        let codex = match &self.source {
            CodexSource::Direct(codex) => codex.clone(),
            CodexSource::Hosted(host) => host
                .resolve(ctx.codex_generation, ctx.instance_id.as_deref(), &ctx.profile)
                .map_err(|err| {
                    if err.kind() == std::io::ErrorKind::InvalidInput {
                        DriverError::conflict(err.to_string())
                    } else {
                        DriverError::unavailable(err.to_string())
                    }
                })?,
            #[cfg(test)]
            CodexSource::Mock(_, _) => {
                return Err(DriverError::unavailable("Mock Codex does not expose stdio handle"));
            }
        };
        if codex.profile() != ctx.profile {
            return Err(DriverError::conflict("Codex runtime is bound to a different storage profile"));
        }
        self.ensure_event_bridge(&codex);
        Ok(codex)
    }

    fn rollout_paths(&self, ctx: &DriverContext) -> Option<RolloutPaths> {
        match &self.source {
            #[cfg(test)]
            CodexSource::Mock(_, rollout) => rollout.clone(),
            _ => self.resolve_codex(ctx).ok().and_then(|c| c.rollout_paths()),
        }
    }

    async fn rpc(
        &self,
        ctx: &DriverContext,
        method: &str,
        params: Value,
        limit: Duration,
    ) -> Result<Value, DriverError> {
        #[cfg(test)]
        if let CodexSource::Mock(handler, _) = &self.source {
            return Ok(handler(method, params));
        }
        let codex = self.resolve_codex(ctx)?;
        Ok(codex.dispatch(method.to_owned(), params, limit).await)
    }

    /// One event projector per native process, using its launch profile.
    fn ensure_event_bridge(&self, codex: &Codex) {
        let key = codex.generation();
        {
            let mut guard = self.attached_generations.lock().unwrap();
            if !guard.insert(key) {
                return;
            }
        }
        let mut rx = codex.subscribe_events();
        let requests = codex.native_requests();
        let store = self.store.clone();
        let profile = codex.profile().to_owned();
        let attached = self.attached_generations.clone();
        tokio::spawn(async move {
            loop {
                match rx.recv().await {
                    Ok(raw) => {
                        if let Ok(frame) = serde_json::from_str::<Value>(raw.as_str()) {
                            project_owned_codex_frame(&store, &profile, &requests, &frame).await;
                        }
                    }
                    Err(tokio::sync::broadcast::error::RecvError::Lagged(skipped)) => {
                        eprintln!("[codex_driver] event bridge lagged by {skipped} frames (gen={key})");
                        continue;
                    }
                    Err(tokio::sync::broadcast::error::RecvError::Closed) => break,
                }
            }
            attached.lock().unwrap().remove(&key);
        });
    }
}

#[path = "codex_commands.rs"]
mod commands;
#[path = "codex_team.rs"]
mod team;
#[path = "codex_history.rs"]
mod history;

fn resolve_codex_native_action(
    action: &str,
    thread_id: &str,
    params: Value,
) -> Result<(&'static str, Value, Duration), DriverError> {
    let mut obj = params.as_object().cloned().unwrap_or_default();
    let short = Duration::from_secs(30);
    let long = Duration::from_secs(60);

    match action {
        "account/read" | "account.read" | "account_read" => {
            obj.entry("refreshToken".to_owned())
                .or_insert_with(|| json!(false));
            Ok(("account/read", Value::Object(obj), short))
        }
        "account/login/start" | "account.login.start" | "login_start" => {
            if !obj.contains_key("type") {
                let device = obj
                    .remove("deviceCode")
                    .and_then(|v| v.as_bool())
                    .unwrap_or(false);
                obj.insert(
                    "type".to_owned(),
                    json!(if device {
                        "chatgptDeviceCode"
                    } else {
                        "chatgpt"
                    }),
                );
            }
            Ok(("account/login/start", Value::Object(obj), long))
        }
        "account/login/cancel" | "account.login.cancel" | "login_cancel" => {
            Ok(("account/login/cancel", Value::Object(obj), short))
        }
        "account/logout" | "account.logout" | "logout" => {
            Ok(("account/logout", Value::Object(obj), short))
        }
        "account/rateLimits/read" | "account.rateLimits.read" | "rate_limits" => {
            Ok(("account/rateLimits/read", Value::Object(obj), short))
        }
        "model/list" | "model.list" | "models" => {
            obj.entry("limit".to_owned()).or_insert_with(|| json!(100));
            Ok(("model/list", Value::Object(obj), short))
        }
        "collaborationMode/list" | "collaboration_modes" => {
            Ok(("collaborationMode/list", Value::Object(obj), short))
        }
        "thread/queue/add" | "queue_add" => {
            obj.insert("threadId".to_owned(), json!(thread_id));
            Ok(("thread/queue/add", Value::Object(obj), short))
        }
        "thread/queue/list" | "queue_list" => {
            obj.insert("threadId".to_owned(), json!(thread_id));
            Ok(("thread/queue/list", Value::Object(obj), short))
        }
        "thread/queue/start" | "queue_start" => {
            obj.insert("threadId".to_owned(), json!(thread_id));
            Ok(("thread/queue/start", Value::Object(obj), short))
        }
        "thread/queue/delete" | "queue_delete" => {
            obj.insert("threadId".to_owned(), json!(thread_id));
            Ok(("thread/queue/delete", Value::Object(obj), short))
        }
        "review/start" | "review_start" => {
            obj.insert("threadId".to_owned(), json!(thread_id));
            if !obj.contains_key("target") {
                let target = match obj
                    .remove("instructions")
                    .and_then(|v| v.as_str().map(str::to_owned))
                    .filter(|s| !s.trim().is_empty())
                {
                    Some(inst) => json!({ "type": "custom", "instructions": inst }),
                    None => json!({ "type": "uncommittedChanges" }),
                };
                obj.insert("target".to_owned(), target);
            }
            Ok(("review/start", Value::Object(obj), long))
        }
        "hooks/list" | "hooks_list" => {
            normalize_cwds(&mut obj);
            Ok(("hooks/list", Value::Object(obj), short))
        }
        "thread/goal/dispatch" => {
            let arg = obj.get("argument").and_then(Value::as_str).unwrap_or("").trim();
            let force_objective = obj.get("forceObjective").and_then(Value::as_bool).unwrap_or(false);
            let mut budget = match obj.get("tokenBudget").filter(|value| !value.is_null()) {
                Some(value) => Some(value.as_i64().filter(|num| *num > 0)
                    .ok_or_else(|| DriverError::bad_request("Goal budget must be a positive integer"))?),
                None => None,
            };
            let lower = arg.to_ascii_lowercase();
            let mut native = serde_json::Map::new();
            native.insert("threadId".to_owned(), json!(thread_id));
            if !force_objective && (lower.is_empty() || lower == "status") {
                return Ok(("thread/goal/get", Value::Object(native), short));
            }
            native.insert("origin".to_owned(), json!("user"));
            if !force_objective && lower == "clear" {
                return Ok(("thread/goal/clear", Value::Object(native), short));
            }
            if !force_objective && lower == "pause" {
                native.insert("status".to_owned(), json!("paused"));
            } else if !force_objective && lower == "resume" {
                native.insert("status".to_owned(), json!("active"));
            } else if !force_objective && lower.split_whitespace().next() == Some("budget") {
                budget = Some(arg.get("budget".len()..).and_then(|value| value.trim().parse::<i64>().ok())
                    .filter(|num| *num > 0)
                    .ok_or_else(|| DriverError::bad_request("Goal budget must be a positive integer"))?);
            } else {
                if arg.is_empty() { return Err(DriverError::bad_request("Goal objective is empty")); }
                native.insert("objective".to_owned(), json!(arg));
                native.insert("status".to_owned(), json!("active"));
            }
            if let Some(value) = budget {
                native.insert("tokenBudget".to_owned(), json!(value));
            }
            Ok(("thread/goal/set", Value::Object(native), short))
        }
        "thread/goal/get" | "goal_get" => {
            obj.insert("threadId".to_owned(), json!(thread_id));
            Ok(("thread/goal/get", Value::Object(obj), short))
        }
        "thread/goal/set" | "goal_set" => {
            obj.insert("threadId".to_owned(), json!(thread_id));
            obj.entry("origin".to_owned())
                .or_insert_with(|| json!("user"));
            Ok(("thread/goal/set", Value::Object(obj), short))
        }
        "thread/goal/clear" | "goal_clear" => {
            obj.insert("threadId".to_owned(), json!(thread_id));
            obj.entry("origin".to_owned())
                .or_insert_with(|| json!("user"));
            Ok(("thread/goal/clear", Value::Object(obj), short))
        }
        "thread/memory/read" | "memory_read" => {
            obj.insert("threadId".to_owned(), json!(thread_id));
            Ok(("thread/memory/read", Value::Object(obj), short))
        }
        "mcpServer/oauth/login" | "mcp_oauth_login" => {
            if !obj.contains_key("name") {
                return Err(DriverError::bad_request(
                    "mcpServer/oauth/login requires 'name'",
                ));
            }
            obj.entry("threadId".to_owned())
                .or_insert_with(|| json!(thread_id));
            Ok(("mcpServer/oauth/login", Value::Object(obj), long))
        }
        "mcpServerStatus/list" | "mcp_status" => {
            obj.entry("detail".to_owned())
                .or_insert_with(|| json!("toolsAndAuthOnly"));
            Ok(("mcpServerStatus/list", Value::Object(obj), long))
        }
        "skills/list" | "skills_list" => {
            normalize_cwds(&mut obj);
            Ok(("skills/list", Value::Object(obj), short))
        }
        "turn/steer" => {
            obj.insert("threadId".to_owned(), json!(thread_id));
            Ok(("turn/steer", Value::Object(obj), short))
        }
        "thread/read" => {
            obj.insert("threadId".to_owned(), json!(thread_id));
            Ok(("thread/read", Value::Object(obj), short))
        }
        "tasks/get" => {
            obj.entry("threadId".to_owned())
                .or_insert_with(|| json!(thread_id));
            Ok(("tasks/get", Value::Object(obj), short))
        }
        "tasks/update" => {
            obj.entry("threadId".to_owned())
                .or_insert_with(|| json!(thread_id));
            Ok(("tasks/update", Value::Object(obj), short))
        }
        "config/read" | "config_read" => {
            obj.entry("excludeOrigins".to_owned())
                .or_insert_with(|| json!(true));
            Ok(("config/read", Value::Object(obj), short))
        }
        "experimentalFeature/list" => {
            obj.entry("compact".to_owned())
                .or_insert_with(|| json!(true));
            Ok(("experimentalFeature/list", Value::Object(obj), short))
        }
        _ => Err(DriverError::not_implemented(format!(
            "Codex native action '{action}' is not supported"
        ))),
    }
}

fn normalize_cwds(obj: &mut serde_json::Map<String, Value>) {
    if !obj.contains_key("cwds") {
        if let Some(cwd) = obj
            .remove("cwd")
            .and_then(|v| v.as_str().map(str::to_owned))
            .filter(|s| !s.is_empty())
        {
            obj.insert("cwds".to_owned(), json!([cwd]));
        }
    }
}

fn normalize_codex_config_patch(patch: &Value) -> Result<Value, DriverError> {
    let Some(src) = patch.as_object() else {
        return Err(DriverError::bad_request(
            "Config patch must be a JSON object",
        ));
    };
    let mut out = src.clone();

    if let Some(mode) = out
        .remove("permissionMode")
        .or_else(|| out.remove("mode"))
        .and_then(|v| v.as_str().map(str::to_owned))
        .filter(|s| !s.is_empty())
    {
        let model = out.get("model").and_then(Value::as_str).map(str::to_owned);
        let effort = out
            .get("effort")
            .or_else(|| out.get("reasoningEffort"))
            .and_then(Value::as_str)
            .map(str::to_owned);
        let plan_mode = out
            .remove("planMode")
            .and_then(|v| v.as_bool())
            .unwrap_or(false);
        let built = codex_perms::build_params(
            &mode,
            true,
            model.as_deref(),
            effort.as_deref(),
            plan_mode,
        )
        .map_err(DriverError::bad_request)?;
        if let Some(p) = built["params"].as_object() {
            for (k, v) in p {
                out.insert(k.clone(), v.clone());
            }
        }
        if !built["collaborationMode"].is_null() && !out.contains_key("collaborationMode") {
            out.insert("collaborationMode".to_owned(), built["collaborationMode"].clone());
        }
    } else if let Some(plan_mode) = out.remove("planMode").and_then(|v| v.as_bool()) {
        let model = out.get("model").and_then(Value::as_str);
        let effort = out
            .get("effort")
            .or_else(|| out.get("reasoningEffort"))
            .and_then(Value::as_str);
        let collab = codex_perms::build_collaboration_mode(model, effort, plan_mode);
        if !collab.is_null() && !out.contains_key("collaborationMode") {
            out.insert("collaborationMode".to_owned(), collab);
        }
    }

    if let Some(sandbox_mode) = out
        .remove("sandboxMode")
        .and_then(|v| v.as_str().map(str::to_owned))
        .filter(|s| !s.is_empty())
    {
        let normalized_mode = match sandbox_mode.as_str() {
            "read-only" | "readOnly" => "read-only",
            "danger-full-access" | "dangerFullAccess" | "full" => "full",
            "workspace-write" | "workspaceWrite" | "auto" => "auto",
            other => {
                return Err(DriverError::bad_request(format!(
                    "Unknown Codex sandboxMode: {other}"
                )));
            }
        };
        if !out.contains_key("sandboxPolicy") {
            out.insert(
                "sandboxPolicy".to_owned(),
                codex_perms::sandbox_policy(normalized_mode),
            );
        }
    }

    if let Some(approval) = out.get("approvalPolicy").and_then(Value::as_str) {
        if !matches!(
            approval,
            "untrusted" | "on-request" | "never" | "on-failure"
        ) {
            return Err(DriverError::bad_request(format!(
                "Unknown Codex approvalPolicy: {approval}"
            )));
        }
    }

    Ok(Value::Object(out))
}

fn apply_permission_overrides(params: &mut Value, for_turn: bool) -> Result<(), DriverError> {
    let has_mode = params.get("permissionMode").is_some()
        || params.get("mode").is_some()
        || params.get("sandboxMode").is_some()
        || params.get("planMode").is_some();
    if !has_mode {
        return Ok(());
    }
    if for_turn {
        *params = normalize_codex_config_patch(params)?;
    }
    Ok(())
}

async fn build_codex_turn_inputs(
    input: &Value,
    attachments: &[SessionAttachment],
    params: &Value,
    rollout: Option<RolloutPaths>,
) -> Result<Vec<Value>, DriverError> {
    let mut items = Vec::new();
    let mut notes = Vec::new();

    if let Some(arr) = input.as_array() {
        items.extend(arr.iter().cloned());
    } else if let Some(text) = input.as_str() {
        if !text.trim().is_empty() {
            items.push(json!({ "type": "text", "text": text }));
        }
    } else if let Some(obj) = input.as_object() {
        if let Some(text) = obj.get("text").and_then(Value::as_str).filter(|s| !s.trim().is_empty()) {
            items.push(json!({ "type": "text", "text": text }));
        }
    } else if input.is_null() {
        if let Some(arr) = params.get("input").and_then(Value::as_array) {
            items.extend(arr.iter().cloned());
        }
    }

    let mut inline_used = 0usize;
    for att in attachments {
        append_codex_attachment(att, &rollout, &mut inline_used, &mut items, &mut notes).await?;
    }

    if !notes.is_empty() {
        let joined = notes.join("\n\n");
        if let Some(first_text) = items
            .iter_mut()
            .find(|item| item["type"].as_str() == Some("text") && item["text"].is_string())
        {
            let existing = first_text["text"].as_str().unwrap_or("");
            first_text["text"] = json!(format!("{existing}\n\n{joined}"));
        } else {
            items.insert(0, json!({ "type": "text", "text": joined }));
        }
    }

    Ok(items)
}

async fn append_codex_attachment(
    att: &SessionAttachment,
    rollout: &Option<RolloutPaths>,
    inline_used: &mut usize,
    items: &mut Vec<Value>,
    notes: &mut Vec<String>,
) -> Result<(), DriverError> {
    let b64 = att.base64.as_deref().map(str::trim).filter(|s| !s.is_empty());
    if att.reference && b64.is_none() && !att.path.is_empty() {
        return Ok(());
    }
    let name = if att.name.is_empty() {
        att.path
            .rsplit(['/', '\\'])
            .next()
            .filter(|s| !s.is_empty())
            .unwrap_or("attachment")
            .to_owned()
    } else {
        att.name.clone()
    };
    let mime = att.mime_type.as_deref().unwrap_or("");
    let is_image = att.is_image || mime.starts_with("image/");
    let is_audio = att.is_audio || mime.starts_with("audio/");

    let Some(raw_b64) = b64 else {
        if let Some(url) = att.url.as_deref().filter(|s| !s.is_empty()) {
            if is_image {
                items.push(json!({ "type": "image", "url": url }));
            } else {
                notes.push(format!("Attached file: {url}"));
            }
            return Ok(());
        }
        if att.path.starts_with('/') {
            if is_image {
                items.push(json!({ "type": "localImage", "path": att.path }));
            } else if is_audio {
                items.push(json!({ "type": "localAudio", "path": att.path }));
            } else {
                notes.push(format!("Attached file: {}", att.path));
            }
        }
        return Ok(());
    };

    let clean_b64 = raw_b64
        .split_once(";base64,")
        .map(|(_, data)| data)
        .unwrap_or(raw_b64);

    if is_image && clean_b64.len() <= INLINE_IMAGE_BUDGET_BYTES.saturating_sub(*inline_used) {
        let img_mime = if mime.is_empty() { "image/png" } else { mime };
        let url = format!("data:{img_mime};base64,{clean_b64}");
        *inline_used = inline_used.saturating_add(url.len());
        items.push(json!({ "type": "image", "url": url }));
        return Ok(());
    }

    let bytes = base64::engine::general_purpose::STANDARD
        .decode(clean_b64.as_bytes())
        .map_err(|_| DriverError::bad_request(format!("Invalid base64 in attachment '{name}'")))?;

    if !is_image && !is_audio && bytes.len() <= MAX_INLINE_TEXT_BYTES && !bytes.contains(&0) {
        if let Ok(text) = std::str::from_utf8(&bytes) {
            items.push(json!({
                "type": "text",
                "text": format!("Attached file: {name}\n{text}")
            }));
            return Ok(());
        }
    }

    if let Some(home) = rollout.clone() {
        let save_name = name.clone();
        let saved = tokio::task::spawn_blocking(move || codex_attachment::save(&home, &save_name, &bytes))
            .await
            .map_err(|e| DriverError::internal(e.to_string()))?
            .map_err(|e| DriverError::internal(format!("Failed to save Codex attachment: {e}")))?;
        let path_str = saved.to_string_lossy().into_owned();
        if is_image {
            items.push(json!({ "type": "localImage", "path": path_str }));
        } else if is_audio {
            items.push(json!({ "type": "localAudio", "path": path_str }));
        } else {
            notes.push(format!("Attached file `{name}` (saved at {path_str})"));
        }
    } else if is_image {
        let img_mime = if mime.is_empty() { "image/png" } else { mime };
        items.push(json!({ "type": "image", "url": format!("data:{img_mime};base64,{clean_b64}") }));
    } else {
        notes.push(format!("Attached file `{name}`"));
    }
    Ok(())
}

fn is_method_not_found(reply: &Value) -> bool {
    let code = reply["code"]
        .as_i64()
        .or_else(|| reply["errorCode"].as_i64());
    if code == Some(-32601) {
        return true;
    }
    let msg = reply["error"].as_str().unwrap_or("").to_ascii_lowercase();
    msg.contains("method not found") || msg.contains("unknown method") || msg.contains("-32601")
}

fn extract_rpc_result(reply: &Value) -> Result<&Value, DriverError> {
    if reply["success"] == true {
        Ok(&reply["result"])
    } else {
        let mut error = DriverError::internal(reply["error"].as_str().unwrap_or("Codex RPC failed"));
        error.outcome = match reply["outcome"].as_str() {
            Some("notDispatched") => Some("notDispatched"),
            Some("unknown") => Some("unknown"),
            _ => None,
        };
        Err(error)
    }
}

#[cfg(test)]
#[path = "codex_tests.rs"]
mod tests;

#[cfg(test)]
#[test]
fn native_goal_dispatch_preserves_status_budget_and_literal_objectives() {
    for (argument, forced, budget, method, expected) in [
        ("status", false, None, "thread/goal/get", json!({"threadId":"thread"})),
        ("pause", false, None, "thread/goal/set", json!({"threadId":"thread","origin":"user","status":"paused"})),
        ("resume", false, Some(9), "thread/goal/set", json!({"threadId":"thread","origin":"user","status":"active","tokenBudget":9})),
        ("budget 31", false, None, "thread/goal/set", json!({"threadId":"thread","origin":"user","tokenBudget":31})),
        ("pause", true, Some(21), "thread/goal/set", json!({"threadId":"thread","origin":"user","objective":"pause","status":"active","tokenBudget":21})),
        ("clear", false, None, "thread/goal/clear", json!({"threadId":"thread","origin":"user"})),
    ] {
        let (actual, params, _) = resolve_codex_native_action("thread/goal/dispatch", "thread",
            json!({"argument":argument,"forceObjective":forced,"tokenBudget":budget})).unwrap();
        assert_eq!(actual, method);
        assert_eq!(params, expected);
    }
    for arg in ["budget 0", "budget -1", "budget 3 extra"] {
        assert!(resolve_codex_native_action("thread/goal/dispatch", "thread", json!({"argument":arg})).is_err());
    }
    assert!(resolve_codex_native_action("thread/goal/dispatch", "thread", json!({"argument":"","forceObjective":true})).is_err());
}
