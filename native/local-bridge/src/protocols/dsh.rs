//! Pure DSH RPC/mux framing, launch URL/cookie derivation, and domain/extension decoders.
//! Migrated from `core-protocol/src/main/kotlin/ai/antigem/protocol/dsh/`.

use super::{obj_bool, obj_content_str, obj_str};
use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine as _};
use regex::Regex;
use serde::{Deserialize, Serialize};
use serde_json::{json, Map, Value};
use sha2::{Digest, Sha256};
use std::sync::OnceLock;
use url::Url;

pub const REMOTE_MUX_PATH: &str = "/api/remote.mux";
pub const HOST_EVENTS_ENDPOINT: &str = "$events";
pub const HOST_EVENTS_RESULT_ENDPOINT: &str = "$events/result";

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum DshProtocolError {
    InvalidEndpoint(String),
    InvalidFrame(String),
}

impl std::fmt::Display for DshProtocolError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::InvalidEndpoint(value) => write!(f, "invalid DSH endpoint: {value}"),
            Self::InvalidFrame(message) => write!(f, "invalid DSH frame: {message}"),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct DshLaunchUrl {
    pub base_url: String,
    pub authority: String,
    pub token: String,
}

#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase", rename_all_fields = "camelCase")]
pub enum DshRpcOutcome {
    Ok(Value),
    Error {
        code: String,
        message: String,
        details: Option<Value>,
    },
}

#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase", rename_all_fields = "camelCase")]
pub enum DshMuxFrame {
    Item {
        stream_id: String,
        value: Value,
    },
    End {
        stream_id: String,
    },
    Error {
        stream_id: String,
        code: String,
        message: String,
        details: Option<Value>,
    },
}

#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase", rename_all_fields = "camelCase")]
pub enum DshHostEvent {
    Ready {
        client_id: Option<String>,
        host_home: Option<String>,
    },
    Emit {
        name: String,
        payload: Value,
    },
    Waterfall {
        event_id: String,
        name: String,
        agent_id: Option<String>,
        payload: Value,
    },
    Cancel {
        event_id: String,
    },
    Unknown {
        event_type: String,
        raw: Value,
    },
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DshModelInfo {
    pub id: String,
    pub display_name: String,
    pub available: bool,
    pub efforts: Vec<String>,
    pub supports_images: Option<bool>,
}

pub fn validate_endpoint(endpoint: &str) -> Result<(), DshProtocolError> {
    static SEG_RE: OnceLock<Regex> = OnceLock::new();
    let seg_re = SEG_RE.get_or_init(|| Regex::new(r"^[A-Za-z0-9_$.-]+$").unwrap());

    if endpoint.is_empty() {
        return Err(DshProtocolError::InvalidEndpoint("endpoint is empty".into()));
    }
    for seg in endpoint.split('/') {
        if seg.is_empty() || seg == "." || seg == ".." || !seg_re.is_match(seg) {
            return Err(DshProtocolError::InvalidEndpoint(endpoint.to_owned()));
        }
    }
    Ok(())
}

pub fn parse_launch_url(text: &str) -> Option<DshLaunchUrl> {
    static URL_RE: OnceLock<Regex> = OnceLock::new();
    let re = URL_RE.get_or_init(|| Regex::new(r"https?://\S+").unwrap());
    let raw = re.find(text)?.as_str().trim_end_matches(['.', ',', ';', ')', ']']);
    let parsed = Url::parse(raw).ok()?;
    let scheme = parsed.scheme();
    if scheme != "http" && scheme != "https" {
        return None;
    }
    let host = parsed.host_str()?.trim();
    if host.is_empty() {
        return None;
    }
    let token = parsed
        .query_pairs()
        .find(|(k, _)| k == "token")
        .map(|(_, v)| v.into_owned())
        .filter(|t| !t.trim().is_empty())?;
    let authority = match parsed.port() {
        Some(port) => format!("{host}:{port}"),
        None => host.to_owned(),
    };
    let clean_path = parsed.path().trim_end_matches('/');
    let base_url = format!("{scheme}://{authority}{clean_path}");
    Some(DshLaunchUrl {
        base_url,
        authority,
        token,
    })
}

pub fn loopback_callback_origin(base_url: Option<&str>) -> Option<String> {
    let raw = base_url?.trim();
    let bracket_fixed;
    let raw = match raw.strip_prefix("http://::1") {
        Some(rest) if rest.is_empty() || rest.starts_with(':') || rest.starts_with('/') => {
            bracket_fixed = format!("http://[::1]{rest}");
            bracket_fixed.as_str()
        }
        _ => raw,
    };
    let parsed = Url::parse(raw).ok()?;
    if parsed.scheme() != "http" {
        return None;
    }
    let port = parsed.port()?;
    if port == 0 {
        return None;
    }
    let host = parsed.host_str()?;
    let normalized_host = match host {
        "127.0.0.1" | "localhost" => host,
        "::1" | "[::1]" => "[::1]",
        _ => return None,
    };
    Some(format!("http://{normalized_host}:{port}"))
}

pub fn expected_cookie_name(authority: &str) -> String {
    let digest = Sha256::digest(authority.as_bytes());
    format!("dsh-auth-{}", URL_SAFE_NO_PAD.encode(digest))
}

pub fn encode_rpc_request(
    endpoint: &str,
    args: Value,
    rpc_id: &str,
) -> Result<String, DshProtocolError> {
    validate_endpoint(endpoint)?;
    let frame = json!({
        "type": "client-request",
        "rpcId": rpc_id,
        "method": endpoint,
        "payload": { "args": args },
    });
    serde_json::to_string(&frame).map_err(|e| DshProtocolError::InvalidFrame(e.to_string()))
}

pub fn decode_rpc_response(raw_json: &str) -> Result<DshRpcOutcome, DshProtocolError> {
    let val: Value =
        serde_json::from_str(raw_json).map_err(|e| DshProtocolError::InvalidFrame(e.to_string()))?;
    let obj = val
        .as_object()
        .ok_or_else(|| DshProtocolError::InvalidFrame("expected JSON object".into()))?;
    if let Some(ty) = obj_str(obj, "type") {
        if ty != "server-response" {
            return Err(DshProtocolError::InvalidFrame(format!(
                "unexpected response type: {ty}"
            )));
        }
    }
    let result = obj
        .get("result")
        .and_then(Value::as_object)
        .ok_or_else(|| DshProtocolError::InvalidFrame("missing result object".into()))?;
    if obj_bool(result, "ok") == Some(true) {
        return Ok(DshRpcOutcome::Ok(
            result.get("value").cloned().unwrap_or(Value::Null),
        ));
    }
    let err_obj = result.get("error").and_then(Value::as_object);
    let code = err_obj
        .and_then(|e| obj_str(e, "code"))
        .unwrap_or("remote/error")
        .to_owned();
    let message = err_obj
        .and_then(|e| obj_str(e, "message"))
        .unwrap_or("Unknown DSH error")
        .to_owned();
    let details = err_obj.and_then(|e| e.get("details")).cloned();
    Ok(DshRpcOutcome::Error {
        code,
        message,
        details,
    })
}

pub fn encode_mux_open(
    stream_id: &str,
    endpoint: &str,
    args: Value,
) -> Result<String, DshProtocolError> {
    validate_endpoint(endpoint)?;
    let frame = json!({
        "type": "open",
        "streamId": stream_id,
        "endpoint": endpoint,
        "payload": { "args": args },
    });
    serde_json::to_string(&frame).map_err(|e| DshProtocolError::InvalidFrame(e.to_string()))
}

pub fn encode_mux_cancel(stream_id: &str) -> String {
    json!({
        "type": "cancel",
        "streamId": stream_id,
    })
    .to_string()
}

pub fn decode_mux_frame(raw_json: &str) -> Result<DshMuxFrame, DshProtocolError> {
    let val: Value =
        serde_json::from_str(raw_json).map_err(|e| DshProtocolError::InvalidFrame(e.to_string()))?;
    let obj = val
        .as_object()
        .ok_or_else(|| DshProtocolError::InvalidFrame("expected JSON object".into()))?;
    let ty = obj_str(obj, "type")
        .ok_or_else(|| DshProtocolError::InvalidFrame("missing mux type".into()))?;
    let stream_id = obj_str(obj, "streamId")
        .ok_or_else(|| DshProtocolError::InvalidFrame("missing streamId".into()))?
        .to_owned();

    match ty {
        "item" => Ok(DshMuxFrame::Item {
            stream_id,
            value: obj.get("value").cloned().unwrap_or(Value::Null),
        }),
        "end" => Ok(DshMuxFrame::End { stream_id }),
        "error" => {
            let err_obj = obj.get("error").and_then(Value::as_object);
            let code = err_obj
                .and_then(|e| obj_str(e, "code"))
                .unwrap_or("mux/error")
                .to_owned();
            let message = err_obj
                .and_then(|e| obj_str(e, "message"))
                .unwrap_or("Mux stream error")
                .to_owned();
            let details = err_obj.and_then(|e| e.get("details")).cloned();
            Ok(DshMuxFrame::Error {
                stream_id,
                code,
                message,
                details,
            })
        }
        other => Err(DshProtocolError::InvalidFrame(format!(
            "unknown mux frame type: {other}"
        ))),
    }
}

pub fn decode_host_event(value: &Value) -> Result<DshHostEvent, DshProtocolError> {
    let obj = value
        .as_object()
        .ok_or_else(|| DshProtocolError::InvalidFrame("expected host event object".into()))?;
    let ty = obj_str(obj, "type")
        .ok_or_else(|| DshProtocolError::InvalidFrame("missing host event type".into()))?;
    match ty {
        "ready" => Ok(DshHostEvent::Ready {
            client_id: obj_str(obj, "clientId").map(str::to_owned),
            host_home: obj
                .get("host")
                .and_then(Value::as_object)
                .and_then(|h| obj_str(h, "home"))
                .map(str::to_owned),
        }),
        "emit" => {
            let name = obj_str(obj, "event")
                .or_else(|| obj_str(obj, "name"))
                .unwrap_or("")
                .to_owned();
            let payload = obj
                .get("args")
                .or_else(|| obj.get("payload"))
                .cloned()
                .unwrap_or(Value::Null);
            Ok(DshHostEvent::Emit { name, payload })
        }
        "waterfall" => {
            let event_id = obj_str(obj, "eventId").unwrap_or("").to_owned();
            let name = obj_str(obj, "event")
                .or_else(|| obj_str(obj, "name"))
                .unwrap_or("")
                .to_owned();
            let agent_id = obj_str(obj, "agentId").map(str::to_owned);
            let payload = obj
                .get("request")
                .or_else(|| obj.get("payload"))
                .cloned()
                .unwrap_or(Value::Null);
            Ok(DshHostEvent::Waterfall {
                event_id,
                name,
                agent_id,
                payload,
            })
        }
        "cancel" => Ok(DshHostEvent::Cancel {
            event_id: obj_str(obj, "eventId").unwrap_or("").to_owned(),
        }),
        other => Ok(DshHostEvent::Unknown {
            event_type: other.to_owned(),
            raw: value.clone(),
        }),
    }
}

pub fn localized_text(el: &Value) -> Option<String> {
    match el {
        Value::String(s) => {
            let t = s.trim();
            if t.is_empty() { None } else { Some(t.to_owned()) }
        }
        Value::Object(map) => {
            for key in ["zh", "zh-CN", "en"] {
                if let Some(s) = obj_content_str(map, key) {
                    let t = s.trim();
                    if !t.is_empty() {
                        return Some(t.to_owned());
                    }
                }
            }
            for v in map.values() {
                if let Some(s) = match v {
                    Value::String(s) => Some(s.as_str()),
                    _ => None,
                } {
                    let t = s.trim();
                    if !t.is_empty() {
                        return Some(t.to_owned());
                    }
                }
            }
            None
        }
        _ => None,
    }
}

pub fn extract_model_efforts(obj: &Map<String, Value>) -> Vec<String> {
    let candidate = obj
        .get("reasoning")
        .and_then(Value::as_object)
        .and_then(|r| r.get("efforts").or_else(|| r.get("levels")))
        .or_else(|| obj.get("reasoningEfforts"))
        .or_else(|| obj.get("reasoning_efforts"))
        .or_else(|| obj.get("thinkingLevels"))
        .or_else(|| obj.get("effortLevels"))
        .and_then(Value::as_array);
    let Some(arr) = candidate else {
        return Vec::new();
    };
    arr.iter()
        .filter_map(|item| match item {
            Value::String(s) if !s.trim().is_empty() => Some(s.trim().to_owned()),
            Value::Object(m) => obj_str(m, "id")
                .or_else(|| obj_str(m, "value"))
                .or_else(|| obj_str(m, "level"))
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_owned),
            _ => None,
        })
        .collect()
}

pub fn extract_supports_images(obj: &Map<String, Value>) -> Option<bool> {
    for key in ["supportsImages", "supports_images", "imageInput", "image_input"] {
        if let Some(b) = obj_bool(obj, key) {
            return Some(b);
        }
    }
    if let Some(caps) = obj.get("capabilities").and_then(Value::as_object) {
        for key in ["image", "vision", "supportsImages"] {
            if let Some(b) = obj_bool(caps, key) {
                return Some(b);
            }
        }
    }
    let modalities = obj
        .get("inputModalities")
        .or_else(|| obj.get("input_modalities"))
        .or_else(|| obj.get("input"))
        .or_else(|| {
            obj.get("capabilities")
                .and_then(Value::as_object)
                .and_then(|c| c.get("inputModalities"))
        })
        .or_else(|| {
            obj.get("modalities")
                .and_then(Value::as_object)
                .and_then(|m| m.get("input"))
        })
        .and_then(Value::as_array);
    if let Some(arr) = modalities {
        if !arr.is_empty() {
            return Some(
                arr.iter()
                    .filter_map(Value::as_str)
                    .any(|s| s.eq_ignore_ascii_case("image")),
            );
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn validates_endpoints_launch_url_and_loopback_origin() {
        assert!(validate_endpoint("session/send").is_ok());
        assert!(validate_endpoint("$events/result").is_ok());
        assert!(validate_endpoint("../evil").is_err());
        assert!(validate_endpoint("a//b").is_err());

        let parsed =
            parse_launch_url("Ready at http://127.0.0.1:4321/app/?token=abc%2B123.").unwrap();
        assert_eq!(parsed.base_url, "http://127.0.0.1:4321/app");
        assert_eq!(parsed.authority, "127.0.0.1:4321");
        assert_eq!(parsed.token, "abc+123");

        assert_eq!(
            loopback_callback_origin(Some("http://::1:8080/foo")).as_deref(),
            Some("http://[::1]:8080")
        );
        assert!(loopback_callback_origin(Some("https://127.0.0.1:8080")).is_none());
        assert!(expected_cookie_name("127.0.0.1:4321").starts_with("dsh-auth-"));
    }

    #[test]
    fn round_trips_rpc_mux_and_host_events() {
        let req = encode_rpc_request("session/list", json!({}), "rpc-1").unwrap();
        let req_v: Value = serde_json::from_str(&req).unwrap();
        assert_eq!(req_v["type"], "client-request");
        assert_eq!(req_v["rpcId"], "rpc-1");

        let ok = decode_rpc_response(r#"{"type":"server-response","result":{"ok":true,"value":42}}"#)
            .unwrap();
        assert_eq!(ok, DshRpcOutcome::Ok(json!(42)));

        let mux = decode_mux_frame(r#"{"type":"item","streamId":"s1","value":{"k":1}}"#).unwrap();
        assert_eq!(
            mux,
            DshMuxFrame::Item {
                stream_id: "s1".into(),
                value: json!({"k": 1}),
            }
        );

        let ev = decode_host_event(&json!({
            "type": "ready",
            "clientId": "c1",
            "host": { "home": "/home/u" }
        }))
        .unwrap();
        assert_eq!(
            ev,
            DshHostEvent::Ready {
                client_id: Some("c1".into()),
                host_home: Some("/home/u".into()),
            }
        );
    }

    #[test]
    fn extracts_localized_text_efforts_and_image_modalities() {
        assert_eq!(
            localized_text(&json!({"en": "Hi", "zh-CN": "你好"})).as_deref(),
            Some("你好")
        );
        let model: Map<String, Value> = serde_json::from_value(json!({
            "reasoning": { "levels": [{"id": "low"}, {"level": "high"}] },
            "modalities": { "input": ["text", "image"] }
        }))
        .unwrap();
        assert_eq!(extract_model_efforts(&model), vec!["low", "high"]);
        assert_eq!(extract_supports_images(&model), Some(true));
    }
}
