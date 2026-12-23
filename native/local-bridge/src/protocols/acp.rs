//! Pure ACP JSON-RPC 2.0 wire framing, capability inspection, and AGY fork metadata helpers.
//! Migrated from `core-protocol/.../protocol/acp/{AcpClient,AcpConnection,AcpInitialConfigValue,AgyAcpForkMetadata}.kt`.

use super::{obj_bool, obj_i64, obj_str};
use regex::Regex;
use serde::{Deserialize, Serialize};
use serde_json::{json, Map, Value};
use std::{collections::HashSet, sync::OnceLock};

pub const ERR_AUTH_REQUIRED: i64 = -32000;
pub const ERR_SESSION_NOT_FOUND: i64 = -32002;
pub const ERR_QUOTA_EXCEEDED: i64 = -32003;
pub const ERR_OVERLOADED: i64 = -32004;
pub const ERR_UNSUPPORTED_PROTOCOL_VERSION: i64 = -32022;
pub const ERR_METHOD_NOT_FOUND: i64 = -32601;
pub const ERR_INVALID_PARAMS: i64 = -32602;
pub const ERR_INTERNAL: i64 = -32603;
pub const ERR_REQUEST_CANCELLED: i64 = -32800;

#[derive(Debug, Clone, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(untagged)]
pub enum RpcId {
    Number(i64),
    String(String),
}

impl RpcId {
    pub fn from_value(v: &Value) -> Option<Self> {
        match v {
            Value::Number(n) => n.as_i64().map(Self::Number),
            Value::String(s) if !s.is_empty() => Some(Self::String(s.clone())),
            _ => None,
        }
    }

    pub fn to_value(&self) -> Value {
        match self {
            Self::Number(n) => Value::Number((*n).into()),
            Self::String(s) => Value::String(s.clone()),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum AcpFrameError {
    ExpectedObject,
    InvalidJsonRpcVersion,
    InvalidId,
    InvalidConfig(String),
    InvalidResponse(String),
}

impl std::fmt::Display for AcpFrameError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::ExpectedObject => write!(f, "expected JSON object"),
            Self::InvalidJsonRpcVersion => write!(f, "invalid jsonrpc version"),
            Self::InvalidId => write!(f, "invalid JSON-RPC id"),
            Self::InvalidConfig(msg) => write!(f, "invalid config: {msg}"),
            Self::InvalidResponse(msg) => write!(f, "invalid response: {msg}"),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase", rename_all_fields = "camelCase")]
pub enum AcpInboundFrame {
    Empty,
    Diagnostic(String),
    CancelRequest {
        request_id: RpcId,
    },
    ElicitationComplete {
        raw: Map<String, Value>,
        elicitation_id: Option<String>,
    },
    Notification {
        method: String,
        raw: Map<String, Value>,
    },
    Request {
        id: RpcId,
        method: String,
        raw: Map<String, Value>,
    },
    ResponseOk {
        id: RpcId,
        result: Value,
    },
    ResponseErr {
        id: RpcId,
        error: Value,
    },
    ResponseMissingResult {
        id: RpcId,
    },
}

pub fn decode_line(line: &str) -> Result<AcpInboundFrame, AcpFrameError> {
    let trimmed = line.trim();
    if trimmed.is_empty() {
        return Ok(AcpInboundFrame::Empty);
    }
    if !trimmed.starts_with('{') {
        return Ok(AcpInboundFrame::Diagnostic(line.to_owned()));
    }
    let parsed: Value = match serde_json::from_str(trimmed) {
        Ok(v) => v,
        Err(_) => return Ok(AcpInboundFrame::Diagnostic(line.to_owned())),
    };
    let map = match parsed {
        Value::Object(m) => m,
        _ => return Err(AcpFrameError::ExpectedObject),
    };
    if obj_str(&map, "jsonrpc") != Some("2.0") {
        return Err(AcpFrameError::InvalidJsonRpcVersion);
    }

    let method = obj_str(&map, "method").map(str::to_owned);
    let id_present = map.contains_key("id") && !map["id"].is_null();
    let parsed_id = if id_present {
        Some(RpcId::from_value(&map["id"]).ok_or(AcpFrameError::InvalidId)?)
    } else {
        None
    };

    if let Some(m) = method {
        if let Some(id) = parsed_id {
            return Ok(AcpInboundFrame::Request {
                id,
                method: m,
                raw: map,
            });
        }
        if m == "$/cancel_request" {
            if let Some(req_id) = map
                .get("params")
                .and_then(Value::as_object)
                .and_then(|p| p.get("requestId"))
                .and_then(RpcId::from_value)
            {
                return Ok(AcpInboundFrame::CancelRequest { request_id: req_id });
            }
        }
        if m == "elicitation/complete" {
            let elicitation_id = map
                .get("params")
                .and_then(Value::as_object)
                .and_then(|p| obj_str(p, "elicitationId"))
                .map(str::to_owned);
            return Ok(AcpInboundFrame::ElicitationComplete {
                raw: map,
                elicitation_id,
            });
        }
        return Ok(AcpInboundFrame::Notification {
            method: m,
            raw: map,
        });
    }

    let id = parsed_id.ok_or(AcpFrameError::InvalidId)?;
    if let Some(err) = map.get("error") {
        if !err.is_null() {
            return Ok(AcpInboundFrame::ResponseErr {
                id,
                error: err.clone(),
            });
        }
    }
    if let Some(res) = map.get("result") {
        return Ok(AcpInboundFrame::ResponseOk {
            id,
            result: res.clone(),
        });
    }
    Ok(AcpInboundFrame::ResponseMissingResult { id })
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum AcpConfigValue {
    String(String),
    Boolean(bool),
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AcpInitialConfigValue {
    pub config_id: String,
    pub value: AcpConfigValue,
}

impl AcpInitialConfigValue {
    pub fn to_json(&self) -> Result<Value, AcpFrameError> {
        let id = self.config_id.trim();
        if id.is_empty() {
            return Err(AcpFrameError::InvalidConfig("configId must not be blank".into()));
        }
        Ok(match &self.value {
            AcpConfigValue::String(s) => json!({ "configId": id, "value": s }),
            AcpConfigValue::Boolean(b) => json!({ "configId": id, "type": "boolean", "value": b }),
        })
    }
}

#[derive(Debug, Clone)]
pub struct AcpCapabilities {
    pub initialization: Map<String, Value>,
}

impl AcpCapabilities {
    pub fn protocol_version(&self) -> u64 {
        self.initialization
            .get("protocolVersion")
            .and_then(Value::as_u64)
            .unwrap_or(1)
    }

    fn agent_caps(&self) -> Option<&Map<String, Value>> {
        let (primary, fallback) = if self.protocol_version() == 2 {
            ("capabilities", "agentCapabilities")
        } else {
            ("agentCapabilities", "capabilities")
        };
        self.initialization.get(primary).and_then(Value::as_object)
            .or_else(|| self.initialization.get(fallback).and_then(Value::as_object))
    }

    fn v2_session_caps(&self) -> Option<&Map<String, Value>> {
        if self.protocol_version() != 2 { return None; }
        self.agent_caps()?.get("session")?.as_object()
    }

    fn is_v2_session_baseline(&self) -> bool {
        self.v2_session_caps().is_some()
    }

    fn session_caps(&self) -> Option<&Map<String, Value>> {
        self.v2_session_caps().or_else(|| {
            self.agent_caps()?
                .get("sessionCapabilities")
                .and_then(Value::as_object)
        })
    }

    fn mcp_transport_enabled(obj: &Map<String, Value>, key: &str) -> bool {
        match obj.get(key) {
            Some(Value::Object(_)) => true,
            Some(Value::Bool(b)) => *b,
            _ => false,
        }
    }

    pub fn supports_stdio_mcp(&self) -> bool {
        if self.protocol_version() == 1 { return true; }
        self.v2_session_caps()
            .and_then(|s| s.get("mcp"))
            .and_then(Value::as_object)
            .is_some_and(|m| Self::mcp_transport_enabled(m, "stdio"))
    }

    pub fn supports_http_mcp(&self) -> bool {
        if let Some(mcp) = self
            .v2_session_caps()
            .and_then(|s| s.get("mcp"))
            .and_then(Value::as_object)
        {
            return Self::mcp_transport_enabled(mcp, "http");
        }
        self.agent_caps()
            .and_then(|c| c.get("mcpCapabilities"))
            .and_then(Value::as_object)
            .and_then(|m| obj_bool(m, "http"))
            .unwrap_or(false)
    }

    pub fn supports_sse_mcp(&self) -> bool {
        if self.protocol_version() == 2 { return false; }
        self.agent_caps()
            .and_then(|c| c.get("mcpCapabilities"))
            .and_then(Value::as_object)
            .and_then(|m| obj_bool(m, "sse"))
            .unwrap_or(false)
    }

    pub fn can_close_session(&self) -> bool {
        self.session_caps()
            .and_then(|s| s.get("close"))
            .is_some_and(Value::is_object)
            || self.is_v2_session_baseline()
    }

    pub fn can_fork_session(&self) -> bool {
        self.session_caps()
            .and_then(|s| s.get("fork"))
            .is_some_and(Value::is_object)
    }

    pub fn can_delete_session(&self) -> bool {
        self.session_caps()
            .and_then(|s| s.get("delete"))
            .is_some_and(Value::is_object)
    }

    pub fn can_set_session_title(&self) -> bool {
        self.session_caps()
            .and_then(|s| s.get("title"))
            .is_some_and(Value::is_object)
    }

    pub fn can_archive_session(&self) -> bool {
        self.session_caps()
            .and_then(|s| s.get("archive"))
            .is_some_and(Value::is_object)
    }

    pub fn can_get_session_options(&self) -> bool {
        self.session_caps()
            .and_then(|s| s.get("options"))
            .is_some_and(Value::is_object)
    }

    pub fn can_list_sessions(&self) -> bool {
        self.session_caps()
            .and_then(|s| s.get("list"))
            .is_some_and(Value::is_object)
            || self.is_v2_session_baseline()
    }

    pub fn can_load_session(&self) -> bool {
        self.agent_caps()
            .and_then(|c| obj_bool(c, "loadSession"))
            .unwrap_or(false)
    }

    pub fn can_restore_session(&self) -> bool {
        self.session_caps()
            .and_then(|s| s.get("resume"))
            .is_some_and(Value::is_object)
            || self.can_load_session()
            || self.is_v2_session_baseline()
    }

    pub fn can_logout(&self) -> bool {
        self.agent_caps()
            .and_then(|c| c.get("auth"))
            .and_then(Value::as_object)
            .and_then(|a| a.get("logout"))
            .is_some_and(Value::is_object)
    }

    pub fn can_auth_status(&self) -> bool {
        self.agent_caps()
            .and_then(|c| c.get("auth"))
            .and_then(Value::as_object)
            .and_then(|a| a.get("status"))
            .is_some_and(Value::is_object)
    }

    pub fn can_quota_status(&self) -> bool {
        self.agent_caps()
            .and_then(|c| c.get("quota"))
            .is_some_and(Value::is_object)
    }

    pub fn supports_steering_extension(&self) -> bool {
        self.initialization
            .get("_meta")
            .and_then(Value::as_object)
            .and_then(|m| m.get("steering"))
            .and_then(Value::as_object)
            .and_then(|s| obj_bool(s, "supported"))
            .unwrap_or(false)
    }

    pub fn agent_version(&self) -> Option<&str> {
        self.initialization
            .get("info")
            .and_then(Value::as_object)
            .and_then(|i| obj_str(i, "version"))
            .or_else(|| {
                self.initialization
                    .get("agentInfo")
                    .and_then(Value::as_object)
                    .and_then(|i| obj_str(i, "version"))
            })
    }

    pub fn to_provider_capabilities(&self) -> crate::session_runtime::types::ProviderCapabilities {
        let mut caps = crate::session_runtime::provider_capabilities::acp();
        caps.supports_delete = self.can_delete_session();
        caps.supports_rename = self.can_set_session_title();
        caps.supports_archive = self.can_archive_session();
        caps.supports_fork = self.can_fork_session();
        caps.supports_steer = self.supports_steering_extension();
        caps.supports_mcp =
            self.supports_stdio_mcp() || self.supports_http_mcp() || self.supports_sse_mcp();
        caps.native_actions.retain(|action| match action.as_str() {
            "session_options" => self.can_get_session_options(),
            "close_session" => self.can_close_session(),
            "auth_status" => self.can_auth_status(),
            "quota_status" => self.can_quota_status(),
            "logout" => self.can_logout(),
            _ => true,
        });
        if self.can_quota_status() && !caps.native_actions.iter().any(|a| a == "quota_status") {
            caps.native_actions.push("quota_status".to_owned());
        }
        caps
    }

    pub fn can_authenticate_method(&self, method_id: &str) -> bool {
        let Some(methods) = self.initialization.get("authMethods").and_then(Value::as_array) else {
            return false;
        };
        methods.iter().filter_map(Value::as_object).any(|entry| {
            if obj_str(entry, "id") != Some(method_id) {
                return false;
            }
            match obj_str(entry, "type") {
                Some("terminal") | Some("terminal-auth") => false,
                Some("agent") => true,
                Some(_) => false,
                None => !entry
                    .get("_meta")
                    .and_then(Value::as_object)
                    .and_then(|m| m.get("terminal-auth"))
                    .is_some_and(Value::is_object),
            }
        })
    }
}

fn parse_agy_semver(version: Option<&str>) -> Option<(u64, u64, u64)> {
    static RE: OnceLock<Regex> = OnceLock::new();
    let re = RE.get_or_init(|| Regex::new(r"^(?:v|agy_acp_server_)?(\d+)\.(\d+)\.(\d+)").unwrap());
    let caps = re.captures(version?.trim())?;
    Some((
        caps[1].parse().ok()?,
        caps[2].parse().ok()?,
        caps[3].parse().ok()?,
    ))
}

pub fn supports_native_agy_prompt_steering(version: Option<&str>) -> bool {
    parse_agy_semver(version).is_some_and(|v| v >= (1, 5, 0))
}

pub fn supports_native_agy_embedded_blobs(version: Option<&str>) -> bool {
    parse_agy_semver(version).is_some_and(|v| v >= (1, 5, 27))
}

pub fn supports_native_agy_per_turn_fork(version: Option<&str>) -> bool {
    parse_agy_semver(version).is_some_and(|v| v >= (1, 5, 28))
}

pub fn is_agy_fork_step_id(value: &str) -> bool {
    static RE: OnceLock<Regex> = OnceLock::new();
    let re = RE.get_or_init(|| Regex::new(r"^step-[0-9]{1,20}$").unwrap());
    re.is_match(value.trim())
}

pub fn agy_fork_metadata(message_id: &str) -> Result<Value, AcpFrameError> {
    let trimmed = message_id.trim();
    if !is_agy_fork_step_id(trimmed) {
        return Err(AcpFrameError::InvalidConfig(format!(
            "invalid AGY fork step id: {trimmed}"
        )));
    }
    Ok(json!({
        "jetbrains": {
            "air": {
                "fork": {
                    "version": 1,
                    "messageId": trimmed,
                }
            }
        }
    }))
}

pub fn is_supported_elicitation(
    params: &Map<String, Value>,
    supports_form: bool,
    supports_url: bool,
    live_request_ids: &HashSet<i64>,
) -> bool {
    let mode_ok = match obj_str(params, "mode") {
        Some("form") => supports_form,
        Some("url") => supports_url,
        _ => false,
    };
    if !mode_ok {
        return false;
    }
    if params.contains_key("requestId") {
        if params.contains_key("sessionId") || params.contains_key("toolCallId") {
            return false;
        }
        return params
            .get("requestId")
            .and_then(|v| match v {
                Value::Number(n) => n.as_i64(),
                _ => None,
            })
            .is_some_and(|id| live_request_ids.contains(&id));
    }
    obj_str(params, "sessionId").is_some_and(|s| !s.trim().is_empty())
}

pub fn validate_session_options_response(result: &Value) -> Result<(), AcpFrameError> {
    let arr = result
        .as_object()
        .and_then(|o| o.get("configOptions"))
        .and_then(Value::as_array)
        .ok_or_else(|| AcpFrameError::InvalidResponse("missing configOptions array".into()))?;
    if arr.iter().any(|item| !item.is_object()) {
        return Err(AcpFrameError::InvalidResponse(
            "configOptions contains non-object entry".into(),
        ));
    }
    Ok(())
}

pub fn encode_request(id: i64, method: &str, params: Value) -> Value {
    json!({
        "jsonrpc": "2.0",
        "id": id,
        "method": method,
        "params": params,
    })
}

pub fn encode_notification(method: &str, params: Value) -> Value {
    json!({
        "jsonrpc": "2.0",
        "method": method,
        "params": params,
    })
}

pub fn encode_response_ok(id: &RpcId, result: Value) -> Value {
    json!({
        "jsonrpc": "2.0",
        "id": id.to_value(),
        "result": result,
    })
}

pub fn encode_response_err(id: &RpcId, code: i64, message: &str) -> Value {
    json!({
        "jsonrpc": "2.0",
        "id": id.to_value(),
        "error": {
            "code": code,
            "message": message,
        }
    })
}

pub fn encode_initialize(
    id: i64,
    supports_subagents: bool,
    supports_terminal_auth: bool,
    form_elicitation: bool,
    url_elicitation: bool,
) -> Value {
    let mut client_caps = Map::new();
    client_caps.insert("plan".into(), json!({}));
    client_caps.insert(
        "session".into(),
        json!({ "configOptions": { "boolean": {} } }),
    );
    if supports_terminal_auth {
        client_caps.insert("auth".into(), json!({ "terminal": true }));
    }
    if supports_subagents {
        client_caps.insert("subagents".into(), json!({}));
    }
    if form_elicitation || url_elicitation {
        let mut elicitation = Map::new();
        if form_elicitation {
            elicitation.insert("form".into(), json!({}));
        }
        if url_elicitation {
            elicitation.insert("url".into(), json!({}));
        }
        client_caps.insert("elicitation".into(), Value::Object(elicitation));
    }
    encode_request(
        id,
        "initialize",
        json!({
            "protocolVersion": 1,
            "clientInfo": {
                "name": "agclio",
                "title": "Agclio",
                "version": "1.0.0",
            },
            "clientCapabilities": Value::Object(client_caps),
        }),
    )
}

pub fn encode_set_config_option(
    id: i64,
    session_id: &str,
    config_id: &str,
    value: &AcpConfigValue,
) -> Value {
    let mut params = Map::new();
    params.insert("sessionId".into(), Value::String(session_id.to_owned()));
    params.insert("configId".into(), Value::String(config_id.to_owned()));
    match value {
        AcpConfigValue::String(s) => {
            params.insert("value".into(), Value::String(s.clone()));
        }
        AcpConfigValue::Boolean(b) => {
            params.insert("type".into(), Value::String("boolean".into()));
            params.insert("value".into(), Value::Bool(*b));
        }
    }
    encode_request(id, "session/set_config_option", Value::Object(params))
}

pub fn encode_session_setup(
    id: i64,
    method: &str,
    cwd: &str,
    mcp_servers: Vec<Value>,
    session_id: Option<&str>,
    metadata: Option<Value>,
    initial_config: &[AcpInitialConfigValue],
) -> Result<Value, AcpFrameError> {
    let mut seen = HashSet::new();
    let mut config_values = Vec::with_capacity(initial_config.len());
    for item in initial_config {
        if !seen.insert(item.config_id.trim().to_owned()) {
            return Err(AcpFrameError::InvalidConfig(format!(
                "duplicate configId: {}",
                item.config_id
            )));
        }
        config_values.push(item.to_json()?);
    }

    let mut params = Map::new();
    params.insert("cwd".into(), Value::String(cwd.to_owned()));
    params.insert("mcpServers".into(), Value::Array(mcp_servers));
    if let Some(sid) = session_id {
        params.insert("sessionId".into(), Value::String(sid.to_owned()));
    }
    if let Some(meta) = metadata {
        params.insert("_meta".into(), meta);
    }
    if !config_values.is_empty() {
        params.insert("configOptions".into(), Value::Array(config_values));
    }
    Ok(encode_request(id, method, Value::Object(params)))
}

pub fn rpc_error_code(error: &Value) -> Option<i64> {
    error.as_object().and_then(|o| obj_i64(o, "code"))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn decodes_diagnostic_request_cancel_and_responses() {
        assert_eq!(decode_line("  ").unwrap(), AcpInboundFrame::Empty);
        assert_eq!(
            decode_line("boot log line").unwrap(),
            AcpInboundFrame::Diagnostic("boot log line".into())
        );

        let req = decode_line(
            r#"{"jsonrpc":"2.0","id":"permission-1","method":"session/request_permission","params":{}}"#,
        )
        .unwrap();
        match req {
            AcpInboundFrame::Request { id, method, .. } => {
                assert_eq!(id, RpcId::String("permission-1".into()));
                assert_eq!(method, "session/request_permission");
            }
            other => panic!("unexpected frame: {other:?}"),
        }

        let cancel = decode_line(
            r#"{"jsonrpc":"2.0","method":"$/cancel_request","params":{"requestId":42}}"#,
        )
        .unwrap();
        assert_eq!(
            cancel,
            AcpInboundFrame::CancelRequest {
                request_id: RpcId::Number(42)
            }
        );

        let err = decode_line(
            r#"{"jsonrpc":"2.0","id":7,"error":{"code":-32002,"message":"missing"}}"#,
        )
        .unwrap();
        match err {
            AcpInboundFrame::ResponseErr { id, error } => {
                assert_eq!(id, RpcId::Number(7));
                assert_eq!(rpc_error_code(&error), Some(ERR_SESSION_NOT_FOUND));
            }
            other => panic!("unexpected frame: {other:?}"),
        }
    }

    #[test]
    fn checks_capabilities_terminal_auth_exclusion_and_agy_versions() {
        let init: Map<String, Value> = serde_json::from_value(json!({
            "agentCapabilities": {
                "loadSession": true,
                "sessionCapabilities": { "fork": null, "close": {} }
            },
            "authMethods": [
                { "id": "agent-oauth", "type": "agent" },
                { "id": "cli-term", "type": "terminal" },
                { "id": "legacy-term", "_meta": { "terminal-auth": {} } }
            ]
        }))
        .unwrap();
        let caps = AcpCapabilities {
            initialization: init,
        };
        assert!(!caps.can_fork_session());
        assert!(caps.can_close_session());
        assert!(caps.can_authenticate_method("agent-oauth"));
        assert!(!caps.can_authenticate_method("cli-term"));
        assert!(!caps.can_authenticate_method("legacy-term"));

        assert!(supports_native_agy_prompt_steering(Some("agy_acp_server_1.5.0")));
        assert!(!supports_native_agy_embedded_blobs(Some("1.5.26")));
        assert!(supports_native_agy_embedded_blobs(Some("1.5.27")));
        assert!(supports_native_agy_per_turn_fork(Some("v1.5.28")));
        assert!(is_agy_fork_step_id("step-12345"));
        assert!(!is_agy_fork_step_id("step-abc"));
    }

    #[test]
    fn validates_config_options_and_boolean_encoding() {
        assert!(validate_session_options_response(&json!({"configOptions":[null]})).is_err());
        assert!(validate_session_options_response(&json!({"configOptions":[{}]})).is_ok());

        let b = AcpInitialConfigValue {
            config_id: "thinking".into(),
            value: AcpConfigValue::Boolean(true),
        }
        .to_json()
        .unwrap();
        assert_eq!(b["type"], "boolean");

        let s = AcpInitialConfigValue {
            config_id: "model".into(),
            value: AcpConfigValue::String("gpt-5".into()),
        }
        .to_json()
        .unwrap();
        assert!(s.get("type").is_none());
    }

    #[test]
    fn checks_v1_stdio_and_steering_without_v2_metadata_shadowing() {
        let initialization = |supported| serde_json::from_value(json!({
            "protocolVersion": 1,
            "agentCapabilities": { "mcpCapabilities": { "sse": true } },
            "capabilities": { "session": { "mcp": { "http": {} } } },
            "_meta": { "steering": { "supported": supported } }
        })).unwrap();
        let negotiated = AcpCapabilities { initialization: initialization(true) };
        assert!(negotiated.supports_stdio_mcp());
        assert!(negotiated.supports_sse_mcp());
        assert!(!negotiated.supports_http_mcp());
        assert!(!negotiated.can_close_session());
        assert!(negotiated.to_provider_capabilities().supports_steer);
        assert!(negotiated.to_provider_capabilities().native_actions_complete);
        assert!(!AcpCapabilities { initialization: initialization(false) }.supports_steering_extension());
        assert!(!AcpCapabilities { initialization: Map::new() }.supports_steering_extension());
    }

    #[test]
    fn checks_acp_v2_capabilities_baseline_and_provider_projection() {
        let baseline_init: Map<String, Value> = serde_json::from_value(json!({
            "protocolVersion": 2,
            "info": { "name": "zed-acp", "version": "2.1.0" },
            "capabilities": {
                "session": {}
            }
        }))
        .unwrap();
        let baseline = AcpCapabilities {
            initialization: baseline_init,
        };
        assert_eq!(baseline.protocol_version(), 2);
        assert_eq!(baseline.agent_version(), Some("2.1.0"));
        assert!(baseline.can_list_sessions());
        assert!(baseline.can_restore_session());
        assert!(baseline.can_close_session());
        assert!(!baseline.can_delete_session());
        assert!(!baseline.can_set_session_title());
        assert!(!baseline.can_archive_session());
        assert!(!baseline.can_fork_session());
        assert!(!baseline.supports_http_mcp());
        assert!(!baseline.supports_stdio_mcp());

        let baseline_proj = baseline.to_provider_capabilities();
        assert!(!baseline_proj.supports_delete);
        assert!(!baseline_proj.supports_rename);
        assert!(!baseline_proj.supports_fork);
        assert!(!baseline_proj.supports_steer);
        assert!(baseline_proj.native_actions.contains(&"close_session".to_owned()));
        assert!(!baseline.can_quota_status());
        assert!(!baseline_proj.native_actions.contains(&"session_options".to_owned()));
        assert!(!baseline_proj.native_actions.contains(&"quota_status".to_owned()));

        let full_init: Map<String, Value> = serde_json::from_value(json!({
            "protocolVersion": 2,
            "info": { "name": "kiro-acp", "version": "3.10.3" },
            "capabilities": {
                "session": {
                    "delete": {},
                    "title": {},
                    "options": {},
                    "fork": {},
                    "archive": {},
                    "mcp": { "http": {}, "stdio": {} }
                },
                "auth": { "status": {}, "logout": {} },
                "quota": {}
            },
            "_meta": { "steering": { "supported": true } }
        }))
        .unwrap();
        let full = AcpCapabilities {
            initialization: full_init,
        };
        assert!(full.can_delete_session());
        assert!(full.can_set_session_title());
        assert!(full.can_archive_session());
        assert!(full.can_fork_session());
        assert!(full.can_get_session_options());
        assert!(full.supports_http_mcp());
        assert!(full.supports_stdio_mcp());
        assert!(full.supports_steering_extension());

        let full_proj = full.to_provider_capabilities();
        assert!(full_proj.supports_delete);
        assert!(full_proj.supports_rename);
        assert!(full_proj.supports_archive);
        assert!(full_proj.supports_fork);
        assert!(full_proj.supports_steer);
        assert!(full_proj.supports_mcp);
        assert!(full_proj.native_actions.contains(&"session_options".to_owned()));
        assert!(full.can_quota_status());
        assert!(full_proj.native_actions.contains(&"auth_status".to_owned()));
        assert!(full_proj.native_actions.contains(&"logout".to_owned()));
        assert!(full_proj.native_actions.contains(&"quota_status".to_owned()));
    }
}
