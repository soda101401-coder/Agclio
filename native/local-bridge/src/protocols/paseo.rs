//! Pure Paseo request builders, selection persistence, and binary file frame encoder.
//! Migrated from `core-protocol/src/main/kotlin/ai/antigem/data/agent/paseo/PaseoProtocol.kt`.

use serde::{Deserialize, Serialize};
use serde_json::{json, Map, Value};
use std::collections::BTreeMap;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum PaseoFrameError {
    InvalidOpcode(u8),
    InvalidIdLength(usize),
    PayloadTooLarge(usize),
    UnexpectedPayload(usize),
}

impl std::fmt::Display for PaseoFrameError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::InvalidOpcode(op) => write!(f, "invalid paseo opcode: {op}"),
            Self::InvalidIdLength(len) => write!(f, "invalid paseo id length: {len}"),
            Self::PayloadTooLarge(len) => write!(f, "paseo payload too large: {len}"),
            Self::UnexpectedPayload(len) => write!(f, "unexpected paseo payload: {len}"),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum PaseoStartupPolicy {
    DiscoveryOnly,
    Managed,
}

impl PaseoStartupPolicy {
    pub fn from_stored(raw: Option<&str>) -> Self {
        match raw.map(str::trim) {
            Some(s) if s.eq_ignore_ascii_case("managed") => Self::Managed,
            _ => Self::DiscoveryOnly,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct PaseoRequestSpec {
    #[serde(rename = "type")]
    pub request_type: String,
    #[serde(rename = "expectedResponseType")]
    pub expected_response_type: String,
    pub fields: Map<String, Value>,
}

impl PaseoRequestSpec {
    pub(crate) fn new(request_type: &str, expected_response_type: &str, fields: Map<String, Value>) -> Self {
        Self {
            request_type: request_type.to_owned(),
            expected_response_type: expected_response_type.to_owned(),
            fields,
        }
    }
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PaseoSelectionState {
    pub selected_host: Option<String>,
    pub selected_workspace: Option<String>,
    pub selected_provider: Option<String>,
    pub selected_model: Option<String>,
    pub selected_profile: Option<String>,
    pub selected_mode: Option<String>,
    pub selected_thinking: Option<String>,
    pub selected_features_json: String,
}

impl PaseoSelectionState {
    pub fn encode(&self) -> Value {
        let mut map = Map::new();
        insert_non_blank(&mut map, "selectedHost", self.selected_host.as_deref());
        insert_non_blank(&mut map, "selectedWorkspace", self.selected_workspace.as_deref());
        insert_non_blank(&mut map, "selectedProvider", self.selected_provider.as_deref());
        insert_non_blank(&mut map, "selectedModel", self.selected_model.as_deref());
        insert_non_blank(&mut map, "selectedProfile", self.selected_profile.as_deref());
        insert_non_blank(&mut map, "selectedMode", self.selected_mode.as_deref());
        insert_non_blank(&mut map, "selectedThinking", self.selected_thinking.as_deref());
        let features = if self.selected_features_json.trim().is_empty() {
            "{}"
        } else {
            self.selected_features_json.trim()
        };
        map.insert("selectedFeaturesJson".into(), Value::String(features.to_owned()));
        Value::Object(map)
    }

    pub fn decode(value: &Value) -> Self {
        let Some(map) = value.as_object() else {
            return Self {
                selected_features_json: "{}".into(),
                ..Default::default()
            };
        };
        let get_opt = |k: &str| {
            map.get(k)
                .and_then(Value::as_str)
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_owned)
        };
        Self {
            selected_host: get_opt("selectedHost"),
            selected_workspace: get_opt("selectedWorkspace"),
            selected_provider: get_opt("selectedProvider"),
            selected_model: get_opt("selectedModel"),
            selected_profile: get_opt("selectedProfile"),
            selected_mode: get_opt("selectedMode"),
            selected_thinking: get_opt("selectedThinking"),
            selected_features_json: get_opt("selectedFeaturesJson").unwrap_or_else(|| "{}".into()),
        }
    }
}

fn insert_non_blank(map: &mut Map<String, Value>, key: &str, value: Option<&str>) {
    if let Some(v) = value.map(str::trim).filter(|s| !s.is_empty()) {
        map.insert(key.to_owned(), Value::String(v.to_owned()));
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "lowercase")]
pub enum PaseoWorkspaceSource {
    Directory {
        path: String,
        #[serde(rename = "projectId", skip_serializing_if = "Option::is_none")]
        project_id: Option<String>,
    },
    Worktree {
        #[serde(skip_serializing_if = "Option::is_none")]
        cwd: Option<String>,
        #[serde(rename = "projectId", skip_serializing_if = "Option::is_none")]
        project_id: Option<String>,
        #[serde(skip_serializing_if = "Option::is_none")]
        action: Option<String>,
        #[serde(rename = "refName", skip_serializing_if = "Option::is_none")]
        ref_name: Option<String>,
        #[serde(rename = "baseBranch", skip_serializing_if = "Option::is_none")]
        base_branch: Option<String>,
        #[serde(rename = "branchName", skip_serializing_if = "Option::is_none")]
        branch_name: Option<String>,
        #[serde(rename = "worktreeSlug", skip_serializing_if = "Option::is_none")]
        worktree_slug: Option<String>,
    },
}

#[derive(Debug, Clone, Default, PartialEq)]
pub struct PaseoAgentSettings {
    pub provider: String,
    pub model: Option<String>,
    pub mode_id: Option<String>,
    pub thinking_option_id: Option<String>,
    pub features: Map<String, Value>,
}

pub fn host_list(observe: bool) -> PaseoRequestSpec {
    let mut fields = Map::new();
    fields.insert("observe".into(), Value::Bool(observe));
    PaseoRequestSpec::new("hosts.list.request", "hosts.list.response", fields)
}

pub fn workspace_list(include_background: bool) -> PaseoRequestSpec {
    let mut fields = Map::new();
    fields.insert("includeBackground".into(), Value::Bool(include_background));
    PaseoRequestSpec::new(
        "fetch_workspaces_request",
        "fetch_workspaces_response",
        fields,
    )
}

pub fn workspace_rename(workspace_id: &str, title: Option<&str>) -> PaseoRequestSpec {
    let mut fields = Map::new();
    fields.insert("workspaceId".into(), Value::String(workspace_id.to_owned()));
    // Explicitly inserted even when null, matching PaseoProtocol.workspaceRename.
    fields.insert(
        "title".into(),
        title.map(|t| Value::String(t.to_owned())).unwrap_or(Value::Null),
    );
    PaseoRequestSpec::new(
        "workspace.title.set.request",
        "workspace.title.set.response",
        fields,
    )
}

pub fn agent_create(
    provider: &str,
    cwd: &str,
    title: &str,
    workspace_id: Option<&str>,
    initial_prompt: &str,
    settings: &PaseoAgentSettings,
    labels: BTreeMap<String, String>,
    attachments: Vec<Value>,
    subscribe: bool,
) -> PaseoRequestSpec {
    let mut config = Map::new();
    config.insert("provider".into(), Value::String(provider.to_owned()));
    config.insert("cwd".into(), Value::String(cwd.to_owned()));
    config.insert("title".into(), Value::String(title.to_owned()));
    insert_non_blank(&mut config, "model", settings.model.as_deref());
    insert_non_blank(&mut config, "modeId", settings.mode_id.as_deref());
    insert_non_blank(
        &mut config,
        "thinkingOptionId",
        settings.thinking_option_id.as_deref(),
    );
    if !settings.features.is_empty() {
        config.insert(
            "providerOptions".into(),
            Value::Object(settings.features.clone()),
        );
    }

    let mut fields = Map::new();
    fields.insert("config".into(), Value::Object(config));
    insert_non_blank(&mut fields, "workspaceId", workspace_id);
    fields.insert(
        "initialPrompt".into(),
        Value::String(initial_prompt.to_owned()),
    );
    fields.insert("labels".into(), json!(labels));
    fields.insert("attachments".into(), Value::Array(attachments));
    fields.insert("subscribe".into(), Value::Bool(subscribe));
    PaseoRequestSpec::new("agent.create.request", "agent.create.response", fields)
}

pub fn agent_config_apply(agent_id: &str, settings: &PaseoAgentSettings) -> PaseoRequestSpec {
    let mut config = Map::new();
    insert_non_blank(&mut config, "modelId", settings.model.as_deref());
    insert_non_blank(&mut config, "modeId", settings.mode_id.as_deref());
    insert_non_blank(
        &mut config,
        "thinkingOptionId",
        settings.thinking_option_id.as_deref(),
    );
    if !settings.features.is_empty() {
        config.insert("options".into(), Value::Object(settings.features.clone()));
    }

    let mut fields = Map::new();
    fields.insert("agentId".into(), Value::String(agent_id.to_owned()));
    fields.insert(
        "expectedProvider".into(),
        Value::String(settings.provider.clone()),
    );
    fields.insert("config".into(), Value::Object(config));
    PaseoRequestSpec::new(
        "agent.config.apply.request",
        "agent.config.apply.response",
        fields,
    )
}

pub fn send_prompt(
    agent_id: &str,
    text: &str,
    message_id: Option<&str>,
    active_turn_behavior: Option<&str>,
    attachments: Vec<Value>,
) -> PaseoRequestSpec {
    let mut fields = Map::new();
    fields.insert("agentId".into(), Value::String(agent_id.to_owned()));
    fields.insert("text".into(), Value::String(text.to_owned()));
    insert_non_blank(&mut fields, "messageId", message_id);
    insert_non_blank(&mut fields, "activeTurnBehavior", active_turn_behavior);
    fields.insert("attachments".into(), Value::Array(attachments));
    PaseoRequestSpec::new(
        "send_agent_message_request",
        "send_agent_message_response",
        fields,
    )
}

pub fn promote_queue_item(agent_id: &str, message_id: &str) -> PaseoRequestSpec {
    let mut fields = Map::new();
    fields.insert("agentId".into(), Value::String(agent_id.to_owned()));
    fields.insert("messageId".into(), Value::String(message_id.to_owned()));
    fields.insert("activeTurnBehavior".into(), Value::String("steer".into()));
    PaseoRequestSpec::new(
        "agent.queue.promote.request",
        "agent.queue.promote.response",
        fields,
    )
}

pub fn withdraw_queue_item(agent_id: &str, message_id: &str) -> PaseoRequestSpec {
    let mut fields = Map::new();
    fields.insert("agentId".into(), Value::String(agent_id.to_owned()));
    fields.insert("messageId".into(), Value::String(message_id.to_owned()));
    PaseoRequestSpec::new(
        "agent.queue.withdraw.request",
        "agent.queue.withdraw.response",
        fields,
    )
}

pub fn get_providers_snapshot(cwd: Option<&str>) -> PaseoRequestSpec {
    let mut fields = Map::new();
    insert_non_blank(&mut fields, "cwd", cwd);
    PaseoRequestSpec::new(
        "get_providers_snapshot_request",
        "get_providers_snapshot_response",
        fields,
    )
}

pub fn refresh_providers_snapshot(cwd: Option<&str>) -> PaseoRequestSpec {
    let mut fields = Map::new();
    insert_non_blank(&mut fields, "cwd", cwd);
    PaseoRequestSpec::new(
        "refresh_providers_snapshot_request",
        "refresh_providers_snapshot_response",
        fields,
    )
}

pub fn list_available_providers() -> PaseoRequestSpec {
    PaseoRequestSpec::new(
        "list_available_providers_request",
        "list_available_providers_response",
        Map::new(),
    )
}

pub fn list_provider_models(provider: &str) -> PaseoRequestSpec {
    let mut fields = Map::new();
    fields.insert("provider".into(), Value::String(provider.to_owned()));
    PaseoRequestSpec::new(
        "list_provider_models_request",
        "list_provider_models_response",
        fields,
    )
}

pub fn get_daemon_config() -> PaseoRequestSpec {
    PaseoRequestSpec::new(
        "get_daemon_config_request",
        "get_daemon_config_response",
        Map::new(),
    )
}

pub fn set_daemon_config_inject_into_agents(enabled: bool) -> PaseoRequestSpec {
    let mut fields = Map::new();
    fields.insert(
        "config".into(),
        json!({ "mcp": { "injectIntoAgents": enabled } }),
    );
    PaseoRequestSpec::new(
        "set_daemon_config_request",
        "set_daemon_config_response",
        fields,
    )
}

/// Binary Paseo file frame encoder matching `paseoFileFrame`:
/// - `0x10` (header): `[0x10, id_len, id..., len_hi, len_lo, payload...]` (`payload.len() <= 65535`)
/// - `0x11` (chunk):  `[0x11, id_len, id..., payload...]`
/// - `0x12` (eof):    `[0x12, id_len, id...]` (`payload` must be empty)
pub fn encode_file_frame(opcode: u8, id: &str, payload: &[u8]) -> Result<Vec<u8>, PaseoFrameError> {
    if !(0x10..=0x12).contains(&opcode) {
        return Err(PaseoFrameError::InvalidOpcode(opcode));
    }
    let id_bytes = id.as_bytes();
    if id_bytes.is_empty() || id_bytes.len() > 255 {
        return Err(PaseoFrameError::InvalidIdLength(id_bytes.len()));
    }
    match opcode {
        0x10 => {
            if payload.len() > 65_535 {
                return Err(PaseoFrameError::PayloadTooLarge(payload.len()));
            }
            let len = payload.len() as u16;
            let mut out = Vec::with_capacity(4 + id_bytes.len() + payload.len());
            out.push(opcode);
            out.push(id_bytes.len() as u8);
            out.extend_from_slice(id_bytes);
            out.push((len >> 8) as u8);
            out.push((len & 0xff) as u8);
            out.extend_from_slice(payload);
            Ok(out)
        }
        0x11 => {
            let mut out = Vec::with_capacity(2 + id_bytes.len() + payload.len());
            out.push(opcode);
            out.push(id_bytes.len() as u8);
            out.extend_from_slice(id_bytes);
            out.extend_from_slice(payload);
            Ok(out)
        }
        0x12 => {
            if !payload.is_empty() {
                return Err(PaseoFrameError::UnexpectedPayload(payload.len()));
            }
            let mut out = Vec::with_capacity(2 + id_bytes.len());
            out.push(opcode);
            out.push(id_bytes.len() as u8);
            out.extend_from_slice(id_bytes);
            Ok(out)
        }
        _ => unreachable!(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn encodes_selection_and_asymmetric_agent_config_fields() {
        let state = PaseoSelectionState {
            selected_provider: Some("codex".into()),
            selected_model: Some("   ".into()),
            selected_features_json: "".into(),
            ..Default::default()
        };
        let encoded = state.encode();
        assert_eq!(encoded["selectedProvider"], "codex");
        assert!(encoded.get("selectedModel").is_none());
        assert_eq!(encoded["selectedFeaturesJson"], "{}");

        let mut features = Map::new();
        features.insert("fast".into(), Value::Bool(true));
        let settings = PaseoAgentSettings {
            provider: "codex".into(),
            model: Some("gpt-5".into()),
            mode_id: None,
            thinking_option_id: Some("high".into()),
            features,
        };
        let create = agent_create(
            "codex",
            "/ws",
            "Test",
            Some("ws-1"),
            "hi",
            &settings,
            BTreeMap::new(),
            vec![],
            true,
        );
        assert_eq!(create.fields["workspaceId"], "ws-1");
        let cwd_only = agent_create(
            "codex", "/ws", "Test", None, "hi", &settings, BTreeMap::new(), vec![], false,
        );
        assert!(!cwd_only.fields.contains_key("workspaceId"));
        assert_eq!(cwd_only.fields["config"]["cwd"], "/ws");
        assert_eq!(create.fields["config"]["model"], "gpt-5");
        assert_eq!(create.fields["config"]["providerOptions"]["fast"], true);

        let apply = agent_config_apply("a1", &settings);
        assert_eq!(apply.fields["expectedProvider"], "codex");
        assert_eq!(apply.fields["config"]["modelId"], "gpt-5");
        assert_eq!(apply.fields["config"]["options"]["fast"], true);
    }

    #[test]
    fn encodes_paseo_binary_file_frames() {
        let hdr = encode_file_frame(0x10, "f1", b"abc").unwrap();
        assert_eq!(hdr, vec![0x10, 2, b'f', b'1', 0, 3, b'a', b'b', b'c']);

        let chunk = encode_file_frame(0x11, "f1", b"xy").unwrap();
        assert_eq!(chunk, vec![0x11, 2, b'f', b'1', b'x', b'y']);

        let eof = encode_file_frame(0x12, "f1", b"").unwrap();
        assert_eq!(eof, vec![0x12, 2, b'f', b'1']);
        assert!(encode_file_frame(0x12, "f1", b"x").is_err());
        assert!(encode_file_frame(0x13, "f1", b"").is_err());
    }
}
