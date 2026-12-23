//! Codex & Claude P1 peripheral endpoints:
//! - `GET/POST /api/v2/codex/cloud/workspaces`
//! - `POST     /api/v2/codex/goal`
//! - `GET      /api/v2/claude/quota-groups`
//! - `GET      /api/v2/claude/voice-token`

use super::storage::{reply_err, resolve_profile, write_json_atomic, ProfileLocks};
use axum::{
    extract::State,
    http::{HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    routing::{get, post},
    Json, Router,
};
use chrono::Utc;
use serde::{Deserialize, Serialize};
use serde_json::json;
use std::{
    collections::{BTreeMap, HashMap, HashSet},
    fmt, fs, io,
    path::{Path, PathBuf},
};

const EXPIRY_REFRESH_BUFFER_MS: i64 = 120_000;
const CLAUDE_QUOTA_ALL_ID: &str = "all";
const MAX_WORKSPACES: usize = 256;

#[derive(Clone)]
struct ExtrasState {
    home_dir: PathBuf,
    locks: ProfileLocks,
}

impl ExtrasState {
    fn store_path(&self, profile: &str) -> PathBuf {
        self.home_dir
            .join(".agclio")
            .join("provider_extras")
            .join(format!("{profile}.json"))
    }

    fn claude_credentials_path(&self) -> PathBuf {
        self.home_dir.join(".claude").join(".credentials.json")
    }

    fn claude_usage_cache_path(&self, profile: &str) -> PathBuf {
        let scoped = self
            .home_dir
            .join(".agclio")
            .join("provider_extras")
            .join(format!("claude_usage.{profile}.json"));
        if scoped.is_file() {
            scoped
        } else {
            self.home_dir.join(".claude").join("usage.json")
        }
    }
}

pub(crate) fn routes<S: Clone + Send + Sync + 'static>(home_dir: PathBuf) -> Router<S> {
    let state = ExtrasState {
        home_dir,
        locks: ProfileLocks::new(),
    };
    Router::new()
        .route(
            "/api/v2/codex/cloud/workspaces",
            get(list_codex_cloud_workspaces).post(mutate_codex_cloud_workspaces),
        )
        .route("/api/v2/codex/goal", post(dispatch_codex_goal))
        .route("/api/v2/claude/quota-groups", get(get_claude_quota_groups))
        .route("/api/v2/claude/voice-token", get(get_claude_voice_token))
        .with_state(state)
}

fn now_ms() -> i64 {
    Utc::now().timestamp_millis()
}

fn invalid_input(msg: impl Into<String>) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidInput, msg.into())
}

fn read_store(path: &Path) -> io::Result<ExtrasStore> {
    match fs::read(path) {
        Ok(bytes) => serde_json::from_slice(&bytes).map_err(|err| {
            io::Error::new(
                io::ErrorKind::InvalidData,
                format!("corrupt extras store: {err}"),
            )
        }),
        Err(err) if err.kind() == io::ErrorKind::NotFound => Ok(ExtrasStore::default()),
        Err(err) => Err(err),
    }
}

fn format_iso_utc(epoch_seconds: i64) -> String {
    let days = epoch_seconds.div_euclid(86_400);
    let secs_of_day = epoch_seconds.rem_euclid(86_400);
    let hour = secs_of_day / 3_600;
    let minute = (secs_of_day % 3_600) / 60;
    let second = secs_of_day % 60;

    // Howard Hinnant's civil_from_days algorithm (days since 1970-01-01).
    let z = days + 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = (z - era * 146_097) as u64;
    let yoe = (doe - doe / 1_460 + doe / 36_524 - doe / 146_096) / 365;
    let mut year = yoe as i64 + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let day = doy - (153 * mp + 2) / 5 + 1;
    let month = if mp < 10 { mp + 3 } else { mp - 9 };
    if month <= 2 {
        year += 1;
    }
    format!("{year:04}-{month:02}-{day:02}T{hour:02}:{minute:02}:{second:02}Z")
}

// -----------------------------------------------------------------------------
// Persistent Store
// -----------------------------------------------------------------------------

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
struct ExtrasStore {
    #[serde(default)]
    workspaces: Vec<CodexCloudWorkspaceDto>,
    #[serde(default)]
    goals: BTreeMap<String, CodexGoalDto>,
}

// -----------------------------------------------------------------------------
// 1. Codex Cloud Workspaces (/api/v2/codex/cloud/workspaces)
// -----------------------------------------------------------------------------

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct CodexCloudWorkspaceDto {
    pub id: String,
    pub label: String,
    #[serde(default)]
    pub thread_id: Option<String>,
    #[serde(default)]
    pub model_id: Option<String>,
    #[serde(default)]
    pub updated_at_ms: i64,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CodexCloudWorkspaceMutationRequest {
    #[serde(default = "default_upsert_action")]
    pub action: String,
    #[serde(default)]
    pub id: Option<String>,
    #[serde(default)]
    pub label: Option<String>,
    #[serde(default)]
    pub thread_id: Option<String>,
    #[serde(default)]
    pub model_id: Option<String>,
    #[serde(default)]
    pub workspaces: Option<Vec<CodexCloudWorkspaceDto>>,
    #[serde(default)]
    pub prompt: Option<String>,
}

fn default_upsert_action() -> String {
    "upsert".to_owned()
}

fn validate_env_id(raw: &str) -> io::Result<String> {
    let clean = raw.trim();
    if clean.is_empty() || clean.starts_with('-') || clean.chars().any(char::is_whitespace) {
        return Err(invalid_input("invalid Codex cloud workspace id"));
    }
    Ok(clean.to_owned())
}

pub fn build_cloud_exec_argv(
    prompt: &str,
    env_id: Option<&str>,
    model_id: Option<&str>,
    resume_thread_id: Option<&str>,
) -> Vec<String> {
    let mut argv = vec!["codex".to_owned(), "exec".to_owned()];
    if let Some(tid) = resume_thread_id.map(str::trim).filter(|s| !s.is_empty()) {
        argv.push("resume".to_owned());
        argv.push(tid.to_owned());
    }
    argv.push("--cloud".to_owned());
    if let Some(env) = env_id
        .map(str::trim)
        .filter(|s| !s.is_empty() && !s.starts_with('-'))
    {
        argv.push("--env".to_owned());
        argv.push(env.to_owned());
    }
    if let Some(model) = model_id
        .map(str::trim)
        .filter(|s| !s.is_empty() && !s.starts_with('-'))
    {
        argv.push("--model".to_owned());
        argv.push(model.to_owned());
    }
    argv.push("--json".to_owned());
    argv.push("--".to_owned());
    argv.push(prompt.to_owned());
    argv
}

async fn list_codex_cloud_workspaces(
    State(state): State<ExtrasState>,
    headers: HeaderMap,
) -> Response {
    let profile = match resolve_profile(&headers) {
        Ok(p) => p,
        Err(err) => return reply_err(err),
    };
    let lock = state.locks.for_profile(&profile);
    let _guard = lock.read().await;
    match read_store(&state.store_path(&profile)) {
        Ok(store) => (
            StatusCode::OK,
            Json(json!({
                "success": true,
                "profile": profile,
                "workspaces": store.workspaces,
            })),
        )
            .into_response(),
        Err(err) => reply_err(err),
    }
}

async fn mutate_codex_cloud_workspaces(
    State(state): State<ExtrasState>,
    headers: HeaderMap,
    Json(req): Json<CodexCloudWorkspaceMutationRequest>,
) -> Response {
    let profile = match resolve_profile(&headers) {
        Ok(p) => p,
        Err(err) => return reply_err(err),
    };
    let action = req.action.trim().to_ascii_lowercase();
    let lock = state.locks.for_profile(&profile);
    let _guard = lock.write().await;
    let path = state.store_path(&profile);
    let mut store = match read_store(&path) {
        Ok(s) => s,
        Err(err) => return reply_err(err),
    };
    let ts = now_ms();
    let mut preview_argv: Option<Vec<String>> = None;

    match action.as_str() {
        "upsert" | "create" => {
            let id = match req
                .id
                .as_deref()
                .ok_or_else(|| invalid_input("missing workspace id"))
                .and_then(validate_env_id)
            {
                Ok(id) => id,
                Err(err) => return reply_err(err),
            };
            let label = req
                .label
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .unwrap_or(&id)
                .to_owned();
            let entry = CodexCloudWorkspaceDto {
                id: id.clone(),
                label,
                thread_id: req
                    .thread_id
                    .as_deref()
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .map(str::to_owned),
                model_id: req
                    .model_id
                    .as_deref()
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .map(str::to_owned),
                updated_at_ms: ts,
            };
            store.workspaces.retain(|w| w.id != id);
            if store.workspaces.len() >= MAX_WORKSPACES {
                return reply_err(invalid_input("too many cached Codex cloud workspaces"));
            }
            if let Some(prompt) = req.prompt.as_deref().filter(|s| !s.trim().is_empty()) {
                preview_argv = Some(build_cloud_exec_argv(
                    prompt,
                    Some(&entry.id),
                    entry.model_id.as_deref(),
                    entry.thread_id.as_deref(),
                ));
            }
            store.workspaces.push(entry);
        }
        "sync" | "replace" => {
            let incoming = req.workspaces.unwrap_or_default();
            if incoming.len() > MAX_WORKSPACES {
                return reply_err(invalid_input("too many cached Codex cloud workspaces"));
            }
            let mut normalized = Vec::with_capacity(incoming.len());
            for item in incoming {
                let id = match validate_env_id(&item.id) {
                    Ok(id) => id,
                    Err(err) => return reply_err(err),
                };
                let label = if item.label.trim().is_empty() {
                    id.clone()
                } else {
                    item.label.trim().to_owned()
                };
                normalized.retain(|w: &CodexCloudWorkspaceDto| w.id != id);
                normalized.push(CodexCloudWorkspaceDto {
                    id,
                    label,
                    thread_id: item.thread_id.filter(|s| !s.trim().is_empty()),
                    model_id: item.model_id.filter(|s| !s.trim().is_empty()),
                    updated_at_ms: if item.updated_at_ms > 0 {
                        item.updated_at_ms
                    } else {
                        ts
                    },
                });
            }
            store.workspaces = normalized;
        }
        "delete" | "remove" => {
            let id = match req.id.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
                Some(id) => id,
                None => return reply_err(invalid_input("missing workspace id")),
            };
            store.workspaces.retain(|w| w.id != id);
        }
        "argv" => {
            let prompt = match req.prompt.as_deref().filter(|s| !s.trim().is_empty()) {
                Some(p) => p,
                None => return reply_err(invalid_input("missing prompt for argv preview")),
            };
            preview_argv = Some(build_cloud_exec_argv(
                prompt,
                req.id.as_deref(),
                req.model_id.as_deref(),
                req.thread_id.as_deref(),
            ));
        }
        _ => {
            return reply_err(invalid_input(format!(
                "unsupported workspace action: {action}"
            )))
        }
    }

    if action != "argv" {
        if let Err(err) = write_json_atomic(&path, &store) {
            return reply_err(err);
        }
    }

    (
        StatusCode::OK,
        Json(json!({
            "success": true,
            "profile": profile,
            "workspaces": store.workspaces,
            "argv": preview_argv,
        })),
    )
        .into_response()
}

// -----------------------------------------------------------------------------
// 2. Codex /goal (/api/v2/codex/goal)
// -----------------------------------------------------------------------------

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct CodexGoalDto {
    pub thread_id: String,
    pub objective: String,
    pub status: String,
    #[serde(default)]
    pub token_budget: Option<i64>,
    #[serde(default)]
    pub tokens_used: i64,
    #[serde(default)]
    pub time_used_seconds: i64,
    #[serde(default)]
    pub updated_at_ms: i64,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CodexGoalRequest {
    pub thread_id: String,
    #[serde(default)]
    pub argument: String,
    #[serde(default)]
    pub force_objective: bool,
    #[serde(default)]
    pub token_budget: Option<i64>,
}

#[derive(Debug, PartialEq, Eq)]
enum ParsedGoalCommand {
    Status,
    Pause,
    Resume,
    Clear,
    Budget(i64),
    SetObjective {
        objective: String,
        token_budget: Option<i64>,
    },
}

fn parse_goal_command(
    argument: &str,
    force_objective: bool,
    initial_budget: Option<i64>,
) -> io::Result<ParsedGoalCommand> {
    let arg = argument.trim();
    if let Some(b) = initial_budget {
        if b <= 0 {
            return Err(invalid_input("tokenBudget must be a positive integer"));
        }
    }
    if !force_objective {
        if arg.is_empty() || arg.eq_ignore_ascii_case("status") {
            return Ok(ParsedGoalCommand::Status);
        }
        if arg.eq_ignore_ascii_case("pause") {
            return Ok(ParsedGoalCommand::Pause);
        }
        if arg.eq_ignore_ascii_case("resume") {
            return Ok(ParsedGoalCommand::Resume);
        }
        if arg.eq_ignore_ascii_case("clear") {
            return Ok(ParsedGoalCommand::Clear);
        }
        let op = arg.split_once(' ').map(|(h, _)| h).unwrap_or(arg);
        if op.eq_ignore_ascii_case("budget") {
            let rest = arg.split_once(' ').map(|(_, t)| t.trim()).unwrap_or("");
            let budget = rest
                .parse::<i64>()
                .ok()
                .filter(|&v| v > 0)
                .ok_or_else(|| invalid_input("usage: /goal budget <positive integer tokens>"))?;
            return Ok(ParsedGoalCommand::Budget(budget));
        }
    }
    if arg.is_empty() {
        return Err(invalid_input("goal objective cannot be empty"));
    }
    Ok(ParsedGoalCommand::SetObjective {
        objective: arg.to_owned(),
        token_budget: initial_budget,
    })
}

async fn dispatch_codex_goal(
    State(state): State<ExtrasState>,
    headers: HeaderMap,
    Json(req): Json<CodexGoalRequest>,
) -> Response {
    let profile = match resolve_profile(&headers) {
        Ok(p) => p,
        Err(err) => return reply_err(err),
    };
    let thread_id = req.thread_id.trim().to_owned();
    if thread_id.is_empty() {
        return reply_err(invalid_input("missing threadId"));
    }
    let command = match parse_goal_command(&req.argument, req.force_objective, req.token_budget) {
        Ok(c) => c,
        Err(err) => return reply_err(err),
    };
    let lock = state.locks.for_profile(&profile);
    let _guard = lock.write().await;
    let path = state.store_path(&profile);
    let mut store = match read_store(&path) {
        Ok(s) => s,
        Err(err) => return reply_err(err),
    };
    let ts = now_ms();

    let (action, rpc_method, rpc_params, goal, summary) = match command {
        ParsedGoalCommand::Status => {
            let existing = store.goals.get(&thread_id).cloned();
            let text = match &existing {
                Some(g) => format!(
                    "{} · {}/{} Token · {}s · {}",
                    g.status,
                    g.tokens_used,
                    g.token_budget
                        .map_or_else(|| "unlimited".to_owned(), |b| b.to_string()),
                    g.time_used_seconds,
                    g.objective
                ),
                None => "No active goal for this thread".to_owned(),
            };
            (
                "status",
                "thread/goal/get",
                json!({ "threadId": thread_id }),
                existing,
                text,
            )
        }
        ParsedGoalCommand::Clear => {
            store.goals.remove(&thread_id);
            (
                "clear",
                "thread/goal/clear",
                json!({ "threadId": thread_id, "origin": "user" }),
                None,
                "Goal cleared".to_owned(),
            )
        }
        ParsedGoalCommand::Pause => {
            let updated = store
                .goals
                .entry(thread_id.clone())
                .or_insert_with(|| CodexGoalDto {
                    thread_id: thread_id.clone(),
                    objective: String::new(),
                    status: "paused".to_owned(),
                    token_budget: None,
                    tokens_used: 0,
                    time_used_seconds: 0,
                    updated_at_ms: ts,
                });
            updated.status = "paused".to_owned();
            updated.updated_at_ms = ts;
            let g = updated.clone();
            (
                "pause",
                "thread/goal/set",
                json!({ "threadId": thread_id, "origin": "user", "status": "paused" }),
                Some(g),
                "Goal paused".to_owned(),
            )
        }
        ParsedGoalCommand::Resume => {
            let updated = store
                .goals
                .entry(thread_id.clone())
                .or_insert_with(|| CodexGoalDto {
                    thread_id: thread_id.clone(),
                    objective: String::new(),
                    status: "active".to_owned(),
                    token_budget: None,
                    tokens_used: 0,
                    time_used_seconds: 0,
                    updated_at_ms: ts,
                });
            updated.status = "active".to_owned();
            updated.updated_at_ms = ts;
            let g = updated.clone();
            (
                "resume",
                "thread/goal/set",
                json!({ "threadId": thread_id, "origin": "user", "status": "active" }),
                Some(g),
                "Goal resumed".to_owned(),
            )
        }
        ParsedGoalCommand::Budget(budget) => {
            let updated = store
                .goals
                .entry(thread_id.clone())
                .or_insert_with(|| CodexGoalDto {
                    thread_id: thread_id.clone(),
                    objective: String::new(),
                    status: "active".to_owned(),
                    token_budget: Some(budget),
                    tokens_used: 0,
                    time_used_seconds: 0,
                    updated_at_ms: ts,
                });
            updated.token_budget = Some(budget);
            updated.updated_at_ms = ts;
            let g = updated.clone();
            (
                "budget",
                "thread/goal/set",
                json!({ "threadId": thread_id, "origin": "user", "tokenBudget": budget }),
                Some(g),
                format!("Goal budget set to {budget} tokens"),
            )
        }
        ParsedGoalCommand::SetObjective {
            objective,
            token_budget,
        } => {
            let g = CodexGoalDto {
                thread_id: thread_id.clone(),
                objective: objective.clone(),
                status: "active".to_owned(),
                token_budget,
                tokens_used: 0,
                time_used_seconds: 0,
                updated_at_ms: ts,
            };
            let mut params = json!({
                "threadId": thread_id,
                "origin": "user",
                "objective": objective,
                "status": "active",
            });
            if let Some(budget) = token_budget {
                params["tokenBudget"] = json!(budget);
            }
            store.goals.insert(thread_id.clone(), g.clone());
            (
                "set",
                "thread/goal/set",
                params,
                Some(g),
                format!("Goal set: {objective}"),
            )
        }
    };

    if action != "status" {
        if let Err(err) = write_json_atomic(&path, &store) {
            return reply_err(err);
        }
    }

    (
        StatusCode::OK,
        Json(json!({
            "success": true,
            "profile": profile,
            "action": action,
            "rpcMethod": rpc_method,
            "rpcParams": rpc_params,
            "goal": goal,
            "summary": summary,
        })),
    )
        .into_response()
}

// -----------------------------------------------------------------------------
// 3. Claude Quota Groups (/api/v2/claude/quota-groups)
// -----------------------------------------------------------------------------

#[derive(Debug, Clone, Default, Deserialize)]
pub struct ClaudeLimitWindow {
    #[serde(default)]
    pub utilization: Option<f64>,
    #[serde(default)]
    pub resets_at: Option<String>,
}

#[derive(Debug, Clone, Default, Deserialize)]
pub struct ClaudeLimitScopeModel {
    #[serde(default)]
    pub display_name: Option<String>,
}

#[derive(Debug, Clone, Default, Deserialize)]
pub struct ClaudeLimitScope {
    #[serde(default)]
    pub model: Option<ClaudeLimitScopeModel>,
}

#[derive(Debug, Clone, Default, Deserialize)]
pub struct ClaudeLimitEntry {
    #[serde(default)]
    pub kind: String,
    #[serde(default)]
    pub percent: f64,
    #[serde(default)]
    pub resets_at: Option<String>,
    #[serde(default)]
    pub scope: Option<ClaudeLimitScope>,
}

#[derive(Debug, Clone, Default, Deserialize)]
pub struct ClaudeModelScopedLimit {
    #[serde(default)]
    pub display_name: Option<String>,
    #[serde(default)]
    pub utilization: Option<f64>,
    #[serde(default)]
    pub resets_at: Option<String>,
}

#[derive(Debug, Clone, Default, Deserialize)]
pub struct ClaudeRateLimits {
    #[serde(default)]
    pub five_hour: Option<ClaudeLimitWindow>,
    #[serde(default)]
    pub seven_day: Option<ClaudeLimitWindow>,
    #[serde(default)]
    pub seven_day_opus: Option<ClaudeLimitWindow>,
    #[serde(default)]
    pub seven_day_sonnet: Option<ClaudeLimitWindow>,
    #[serde(default)]
    pub limits: Vec<ClaudeLimitEntry>,
    #[serde(default)]
    pub model_scoped: Vec<ClaudeModelScopedLimit>,
}

#[derive(Debug, Clone, Default, Deserialize)]
pub struct ClaudeUnifiedWindow {
    #[serde(default)]
    pub utilization: f64,
    #[serde(default, alias = "resetsAt")]
    pub resets_at: Option<i64>,
}

#[derive(Debug, Clone, Default, Deserialize)]
pub struct ClaudeUsageSnapshot {
    #[serde(default)]
    pub subscription_type: Option<String>,
    #[serde(default)]
    pub rate_limits_available: bool,
    #[serde(default)]
    pub rate_limits: Option<ClaudeRateLimits>,
    #[serde(default, alias = "unifiedWindows")]
    pub unified_windows: HashMap<String, ClaudeUnifiedWindow>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct ClaudeQuotaWindowDto {
    pub label: String,
    pub remaining: f32,
    pub used_percent: f64,
    #[serde(default)]
    pub reset_iso: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct ClaudeQuotaGroupDto {
    pub id: String,
    pub title: String,
    #[serde(default)]
    pub five_hour: Option<ClaudeQuotaWindowDto>,
    #[serde(default)]
    pub weekly: Vec<ClaudeQuotaWindowDto>,
}

#[derive(Debug, Clone)]
struct ScopedLimit {
    name: String,
    used: f64,
    resets_at: Option<String>,
}

fn remaining_fraction(used: f64) -> f32 {
    (1.0 - used).clamp(0.0, 1.0) as f32
}

fn normalize_used_ratio(raw: f64) -> f64 {
    if raw > 1.0 {
        (raw / 100.0).clamp(0.0, 1.0)
    } else {
        raw.clamp(0.0, 1.0)
    }
}

fn scoped_limits(rl: &ClaudeRateLimits) -> Vec<ScopedLimit> {
    let mut ordered = Vec::<ScopedLimit>::new();
    let mut seen = HashSet::<String>::new();
    let mut push_unique = |name: &str, used: f64, resets_at: Option<String>| {
        let trimmed = name.trim();
        if trimmed.is_empty() {
            return;
        }
        let key = trimmed.to_ascii_lowercase();
        if seen.insert(key) {
            ordered.push(ScopedLimit {
                name: trimmed.to_owned(),
                used: used.clamp(0.0, 1.0),
                resets_at,
            });
        }
    };

    for entry in &rl.limits {
        if entry.kind == "weekly_scoped" {
            if let Some(name) = entry
                .scope
                .as_ref()
                .and_then(|s| s.model.as_ref())
                .and_then(|m| m.display_name.as_deref())
            {
                push_unique(
                    name,
                    (entry.percent / 100.0).clamp(0.0, 1.0),
                    entry.resets_at.clone(),
                );
            }
        }
    }

    for entry in &rl.model_scoped {
        if let (Some(name), Some(util)) = (entry.display_name.as_deref(), entry.utilization) {
            push_unique(name, normalize_used_ratio(util), entry.resets_at.clone());
        }
    }

    if let Some(opus) = &rl.seven_day_opus {
        if let Some(util) = opus.utilization {
            push_unique("Opus", normalize_used_ratio(util), opus.resets_at.clone());
        }
    }
    if let Some(sonnet) = &rl.seven_day_sonnet {
        if let Some(util) = sonnet.utilization {
            push_unique(
                "Sonnet",
                normalize_used_ratio(util),
                sonnet.resets_at.clone(),
            );
        }
    }

    ordered
}

pub fn normalize_claude_quota_groups(snapshot: &ClaudeUsageSnapshot) -> Vec<ClaudeQuotaGroupDto> {
    let rl = snapshot.rate_limits.as_ref();

    let five_hour = snapshot
        .unified_windows
        .get("five_hour")
        .map(|live| {
            let used = normalize_used_ratio(live.utilization);
            ClaudeQuotaWindowDto {
                label: "5h".to_owned(),
                remaining: remaining_fraction(used),
                used_percent: used * 100.0,
                reset_iso: live.resets_at.map(format_iso_utc),
            }
        })
        .or_else(|| {
            rl.and_then(|r| r.five_hour.as_ref())
                .and_then(|w| w.utilization.map(|u| (u, w.resets_at.clone())))
                .map(|(u, reset)| {
                    let used = normalize_used_ratio(u);
                    ClaudeQuotaWindowDto {
                        label: "5h".to_owned(),
                        remaining: remaining_fraction(used),
                        used_percent: used * 100.0,
                        reset_iso: reset,
                    }
                })
        });

    let seven_day_all = snapshot
        .unified_windows
        .get("seven_day")
        .map(|live| {
            let used = normalize_used_ratio(live.utilization);
            ClaudeQuotaWindowDto {
                label: "7d".to_owned(),
                remaining: remaining_fraction(used),
                used_percent: used * 100.0,
                reset_iso: live.resets_at.map(format_iso_utc),
            }
        })
        .or_else(|| {
            rl.and_then(|r| r.seven_day.as_ref())
                .and_then(|w| w.utilization.map(|u| (u, w.resets_at.clone())))
                .map(|(u, reset)| {
                    let used = normalize_used_ratio(u);
                    ClaudeQuotaWindowDto {
                        label: "7d".to_owned(),
                        remaining: remaining_fraction(used),
                        used_percent: used * 100.0,
                        reset_iso: reset,
                    }
                })
        });

    let scoped = rl.map(scoped_limits).unwrap_or_default();
    if five_hour.is_none() && seven_day_all.is_none() && scoped.is_empty() {
        return Vec::new();
    }

    let mut groups = Vec::with_capacity(1 + scoped.len());
    groups.push(ClaudeQuotaGroupDto {
        id: CLAUDE_QUOTA_ALL_ID.to_owned(),
        title: "All models".to_owned(),
        five_hour: five_hour.clone(),
        weekly: seven_day_all.clone().into_iter().collect(),
    });

    for item in scoped {
        let mut weekly = vec![ClaudeQuotaWindowDto {
            label: "7d".to_owned(),
            remaining: remaining_fraction(item.used),
            used_percent: item.used * 100.0,
            reset_iso: item.resets_at,
        }];
        if let Some(all_win) = &seven_day_all {
            let mut copy = all_win.clone();
            copy.label = "7d all".to_owned();
            weekly.push(copy);
        }
        groups.push(ClaudeQuotaGroupDto {
            id: format!("model:{}", item.name.to_ascii_lowercase()),
            title: item.name,
            five_hour: five_hour.clone(),
            weekly,
        });
    }

    groups
}

async fn get_claude_quota_groups(
    State(state): State<ExtrasState>,
    headers: HeaderMap,
) -> Response {
    let profile = match resolve_profile(&headers) {
        Ok(p) => p,
        Err(err) => return reply_err(err),
    };
    let path = state.claude_usage_cache_path(&profile);
    let snapshot: ClaudeUsageSnapshot = match fs::read(&path) {
        Ok(bytes) => match serde_json::from_slice(&bytes) {
            Ok(s) => s,
            Err(err) => {
                return reply_err(io::Error::new(
                    io::ErrorKind::InvalidData,
                    format!("corrupt claude usage cache: {err}"),
                ))
            }
        },
        Err(err) if err.kind() == io::ErrorKind::NotFound => ClaudeUsageSnapshot::default(),
        Err(err) => return reply_err(err),
    };

    let groups = normalize_claude_quota_groups(&snapshot);
    (
        StatusCode::OK,
        Json(json!({
            "success": true,
            "profile": profile,
            "subscriptionType": snapshot.subscription_type,
            "rateLimitsAvailable": snapshot.rate_limits_available || !groups.is_empty(),
            "groups": groups,
        })),
    )
        .into_response()
}

// -----------------------------------------------------------------------------
// 4. Claude Voice OAuth Token (/api/v2/claude/voice-token)
// -----------------------------------------------------------------------------

#[derive(Deserialize)]
struct ClaudeCredentialsFile {
    #[serde(default, rename = "claudeAiOauth")]
    claude_ai_oauth: Option<ClaudeOAuthBlock>,
}

#[derive(Deserialize)]
struct ClaudeOAuthBlock {
    #[serde(default, rename = "accessToken")]
    access_token: Option<String>,
    #[serde(default, rename = "expiresAt")]
    expires_at: Option<i64>,
    #[serde(default, rename = "subscriptionType")]
    subscription_type: Option<String>,
}

#[derive(Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct ClaudeVoiceTokenStatusDto {
    pub available: bool,
    pub status: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub access_token: Option<String>,
    #[serde(default)]
    pub expires_at_ms: Option<i64>,
    #[serde(default)]
    pub needs_refresh: bool,
    #[serde(default)]
    pub subscription_type: Option<String>,
}

impl fmt::Debug for ClaudeVoiceTokenStatusDto {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("ClaudeVoiceTokenStatusDto")
            .field("available", &self.available)
            .field("status", &self.status)
            .field(
                "access_token",
                &self.access_token.as_ref().map(|_| "<redacted>"),
            )
            .field("expires_at_ms", &self.expires_at_ms)
            .field("needs_refresh", &self.needs_refresh)
            .field("subscription_type", &self.subscription_type)
            .finish()
    }
}

pub fn read_claude_voice_token_at(path: &Path, current_ms: i64) -> ClaudeVoiceTokenStatusDto {
    let raw = match fs::read(path) {
        Ok(b) => b,
        Err(err) if err.kind() == io::ErrorKind::NotFound => {
            return ClaudeVoiceTokenStatusDto {
                available: false,
                status: "missing_credentials".to_owned(),
                access_token: None,
                expires_at_ms: None,
                needs_refresh: false,
                subscription_type: None,
            };
        }
        Err(_) => {
            return ClaudeVoiceTokenStatusDto {
                available: false,
                status: "read_error".to_owned(),
                access_token: None,
                expires_at_ms: None,
                needs_refresh: false,
                subscription_type: None,
            };
        }
    };

    let parsed: ClaudeCredentialsFile = match serde_json::from_slice(&raw) {
        Ok(p) => p,
        Err(_) => {
            return ClaudeVoiceTokenStatusDto {
                available: false,
                status: "corrupt_credentials".to_owned(),
                access_token: None,
                expires_at_ms: None,
                needs_refresh: false,
                subscription_type: None,
            };
        }
    };

    let Some(oauth) = parsed.claude_ai_oauth else {
        return ClaudeVoiceTokenStatusDto {
            available: false,
            status: "missing_oauth".to_owned(),
            access_token: None,
            expires_at_ms: None,
            needs_refresh: false,
            subscription_type: None,
        };
    };

    let token = oauth
        .access_token
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned);
    let Some(access_token) = token else {
        return ClaudeVoiceTokenStatusDto {
            available: false,
            status: "missing_token".to_owned(),
            access_token: None,
            expires_at_ms: oauth.expires_at,
            needs_refresh: false,
            subscription_type: oauth.subscription_type,
        };
    };

    let expires_at = oauth.expires_at;
    let is_expired = expires_at.is_some_and(|exp| current_ms >= exp);
    let needs_refresh =
        expires_at.is_some_and(|exp| current_ms + EXPIRY_REFRESH_BUFFER_MS >= exp);

    if is_expired {
        return ClaudeVoiceTokenStatusDto {
            available: false,
            status: "expired".to_owned(),
            access_token: None,
            expires_at_ms: expires_at,
            needs_refresh: true,
            subscription_type: oauth.subscription_type,
        };
    }

    ClaudeVoiceTokenStatusDto {
        available: true,
        status: if needs_refresh {
            "expiring_soon".to_owned()
        } else {
            "valid".to_owned()
        },
        access_token: Some(access_token),
        expires_at_ms: expires_at,
        needs_refresh,
        subscription_type: oauth.subscription_type,
    }
}

async fn get_claude_voice_token(State(state): State<ExtrasState>) -> Response {
    let status = read_claude_voice_token_at(&state.claude_credentials_path(), now_ms());
    (
        StatusCode::OK,
        Json(json!({
            "success": true,
            "token": status,
        })),
    )
        .into_response()
}

#[cfg(test)]
mod tests {
    use super::*;
    use tempfile::tempdir;

    #[test]
    fn parses_credentials_json_and_checks_expiry_and_redacts_debug() {
        let dir = tempdir().unwrap();
        let cred = dir.path().join(".credentials.json");
        fs::write(
            &cred,
            r#"{"claudeAiOauth":{"accessToken":"secret-tok-123","expiresAt":2000000,"subscriptionType":"max"}}"#,
        )
        .unwrap();

        let valid = read_claude_voice_token_at(&cred, 1_000_000);
        assert!(valid.available);
        assert_eq!(valid.status, "valid");
        assert!(!valid.needs_refresh);
        assert_eq!(valid.access_token.as_deref(), Some("secret-tok-123"));
        let dbg = format!("{valid:?}");
        assert!(!dbg.contains("secret-tok-123"));
        assert!(dbg.contains("<redacted>"));

        let expiring = read_claude_voice_token_at(&cred, 1_900_000);
        assert!(expiring.available);
        assert_eq!(expiring.status, "expiring_soon");
        assert!(expiring.needs_refresh);

        let expired = read_claude_voice_token_at(&cred, 2_000_001);
        assert!(!expired.available);
        assert_eq!(expired.status, "expired");
        assert!(expired.access_token.is_none());
    }

    #[test]
    fn normalizes_claude_quota_groups_with_live_precedence_and_dedup() {
        let snap: ClaudeUsageSnapshot = serde_json::from_value(json!({
            "subscription_type": "max",
            "rate_limits_available": true,
            "rate_limits": {
                "five_hour": { "utilization": 80.0, "resets_at": "2026-12-23T00:00:00Z" },
                "seven_day": { "utilization": 40.0, "resets_at": "2026-12-29T00:00:00Z" },
                "seven_day_opus": { "utilization": 90.0 },
                "limits": [
                    {
                        "kind": "weekly_scoped",
                        "percent": 25.0,
                        "resets_at": "2026-12-29T00:00:00Z",
                        "scope": { "model": { "display_name": "Opus" } }
                    }
                ]
            },
            "unifiedWindows": {
                "five_hour": { "utilization": 0.2, "resetsAt": 1798000000 }
            }
        }))
        .unwrap();

        let groups = normalize_claude_quota_groups(&snap);
        assert_eq!(groups.len(), 2);
        assert_eq!(groups[0].id, "all");
        assert!((groups[0].five_hour.as_ref().unwrap().remaining - 0.8).abs() < 0.001);
        assert_eq!(groups[1].id, "model:opus");
        assert_eq!(groups[1].weekly.len(), 2);
        assert!((groups[1].weekly[0].remaining - 0.75).abs() < 0.001);
        assert_eq!(groups[1].weekly[1].label, "7d all");
    }

    #[test]
    fn parses_codex_goal_and_builds_cloud_argv() {
        assert_eq!(
            parse_goal_command("budget 50000", false, None).unwrap(),
            ParsedGoalCommand::Budget(50_000)
        );
        assert!(parse_goal_command("budget -1", false, None).is_err());

        let argv = build_cloud_exec_argv("fix bug", Some("env-1"), Some("gpt-5.4"), Some("th-1"));
        assert_eq!(
            argv,
            vec![
                "codex", "exec", "resume", "th-1", "--cloud", "--env", "env-1", "--model",
                "gpt-5.4", "--json", "--", "fix bug"
            ]
        );
    }
}
