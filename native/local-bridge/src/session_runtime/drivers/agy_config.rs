//! AGY configuration staged for subsequent native turns.

use serde_json::{Map, Value, json};

pub(super) const DEFAULT_AUTO_EXECUTION_POLICY: &str = "CASCADE_COMMANDS_AUTO_EXECUTION_EAGER";

#[derive(Debug, Clone, Default)]
pub(crate) struct SessionCascadeConfig {
    pub(crate) model: Option<String>,
    pub(crate) auto_execution_policy: Option<String>,
    pub(crate) planning_mode: Option<bool>,
    pub(crate) agentic_mode: Option<bool>,
    pub(crate) use_slash_plan: Option<bool>,
    pub(crate) thinking_enabled: Option<bool>,
    pub(crate) max_output_tokens: Option<u32>,
    pub(crate) cloud: bool,
    pub(super) cloud_project_id: Option<String>,
    pub(super) cloud_environment_id: Option<String>,
    pub(super) cloud_account: Option<String>,
    pub(crate) is_interactive: Option<bool>,
    // Discovery only; a resumed/created session's durable Hub owner lives in its snapshot.
    pub(crate) discovered_hub: Option<(String, u64)>,
    pub(crate) queued_operations: std::collections::HashSet<String>,
}

impl SessionCascadeConfig {
    pub(crate) fn merge_patch(&mut self, patch: &Value) {
        if let Some(m) = patch["model"]
            .as_str()
            .or_else(|| patch["modelEnum"].as_str())
            .or_else(|| patch["requestedModel"].as_str())
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            self.model = Some(m.to_owned());
        }
        if let Some(p) = patch["autoExecutionPolicy"]
            .as_str()
            .or_else(|| patch["commandPolicy"].as_str())
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            self.auto_execution_policy = Some(p.to_owned());
        }
        if let Some(plan) = patch["planningMode"].as_bool() {
            self.planning_mode = Some(plan);
            if patch.get("useSlashPlan").is_none() {
                self.use_slash_plan = Some(plan);
            }
        }
        if let Some(v) = patch["agenticMode"].as_bool() {
            self.agentic_mode = Some(v);
        }
        if let Some(v) = patch["useSlashPlan"].as_bool() {
            self.use_slash_plan = Some(v);
        }
        if let Some(v) = patch["thinking"]
            .as_bool()
            .or_else(|| patch["thinkingEnabled"].as_bool())
        {
            self.thinking_enabled = Some(v);
        }
        if let Some(v) = patch["maxOutputTokens"].as_u64() {
            if let Ok(n) = u32::try_from(v) {
                self.max_output_tokens = Some(n);
            }
        }
        if let Some(v) = patch["cloud"].as_bool() {
            self.cloud = v;
        }
        if let Some(v) = patch["isInteractive"].as_bool() {
            self.is_interactive = Some(v);
        }
    }

    /// Only call with accepted native creation or authoritative history metadata.
    pub(super) fn observe_cloud(&mut self, metadata: &Value) {
        if metadata["cloud"] != true { return; }
        self.cloud = true;
        let read = |name: &str| metadata[name].as_str().filter(|id| !id.is_empty()).map(str::to_owned);
        if let Some(id) = read("cloudProjectId") { self.cloud_project_id = Some(id); }
        if let Some(id) = read("cloudEnvironmentId") { self.cloud_environment_id = Some(id); }
        if let Some(account) = read("cloudAccount") { self.cloud_account = Some(account); }
        if self.model.is_none() { self.model = read("planModel"); }
    }

    pub(super) fn publish_cloud(&self, ext: &mut Value) {
        if !self.cloud { return; }
        if !ext.is_object() { *ext = json!({}); }
        ext["cloud"] = json!(true);
        ext["cloudProjectId"] = json!(self.cloud_project_id);
        ext["cloudEnvironmentId"] = json!(self.cloud_environment_id);
        ext["cloudAccount"] = json!(self.cloud_account);
        ext["planModel"] = json!(self.model);
        if let Some(obj) = ext.as_object_mut() {
            for field in ["cwd", "directory", "workspaceUris"] { obj.remove(field); }
        }
    }

    pub(crate) fn to_proto_json(&self) -> Value {
        let mut planner = Map::new();
        if let Some(plan) = self.planning_mode {
            let mode = if plan {
                "CONVERSATIONAL_PLANNER_MODE_READ_ONLY"
            } else {
                "CONVERSATIONAL_PLANNER_MODE_DEFAULT"
            };
            planner.insert(
                "conversational".to_owned(),
                json!({
                    "plannerMode": mode,
                    "agenticMode": self.agentic_mode.unwrap_or(true),
                }),
            );
        }
        let mut run_command = Map::new();
        if let Some(policy) = self
            .auto_execution_policy
            .as_deref()
            .filter(|p| !p.is_empty() && *p != "CASCADE_COMMANDS_AUTO_EXECUTION_UNSPECIFIED")
        {
            run_command.insert(
                "autoCommandConfig".to_owned(),
                json!({ "autoExecutionPolicy": policy }),
            );
        }
        planner.insert(
            "toolConfig".to_owned(),
            json!({
                "runCommand": Value::Object(run_command),
                "notifyUser": {}
            }),
        );
        if let Some(model) = self.model.as_deref().filter(|m| !m.is_empty()) {
            planner.insert("requestedModel".to_owned(), json!({ "model": model }));
            if self.cloud {
                planner.insert("planModel".to_owned(), json!(model));
            }
        }
        if self.use_slash_plan.unwrap_or(false) {
            planner.insert(
                "agenticModeConfig".to_owned(),
                json!({ "useSlashPlan": true }),
            );
        }
        if let Some(max_out) = self.max_output_tokens.filter(|&n| n > 0) {
            planner.insert("maxOutputTokens".to_owned(), json!(max_out));
        }
        planner.insert("useAiCredits".to_owned(), json!(false));
        planner.insert("supportsLatexRendering".to_owned(), json!(true));
        json!({
            "plannerConfig": Value::Object(planner),
            "executorConfig": { "useCoreDirect": true },
            "conversationHistoryConfig": {}
        })
    }

    pub(crate) fn to_config_summary(&self) -> Value {
        json!({
            "model": self.model,
            "autoExecutionPolicy": self.auto_execution_policy,
            "planningMode": self.planning_mode,
            "agenticMode": self.agentic_mode,
            "useSlashPlan": self.use_slash_plan,
            "thinking": self.thinking_enabled,
            "maxOutputTokens": self.max_output_tokens,
            "cloud": self.cloud,
        })
    }
}
