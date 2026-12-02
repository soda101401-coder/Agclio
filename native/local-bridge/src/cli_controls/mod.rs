//! Unified Rust CLI business controls beyond permissions:
//! - Claude Code effort & thinking native control/spawn payload resolution
//! - AGY native plugin JSON parsing & official repository URL validation

use axum::{Json, Router, routing::post};
use serde::{Deserialize, Serialize};
use serde_json::{Map, Value, json};
use std::collections::HashSet;

pub(crate) const CLAUDE_EFFORT_LEVELS: &[&str] = &["low", "medium", "high", "xhigh", "max"];
pub(crate) const CLAUDE_OFFICIAL_THINKING_BUDGET: u32 = 31_999;

#[derive(Debug, Deserialize)]
#[serde(tag = "kind", rename_all = "kebab-case")]
pub(crate) enum ClaudeControlRequest {
    Effort {
        #[serde(default)]
        level: Option<String>,
    },
    Thinking {
        enabled: bool,
        #[serde(default, rename = "customProvider")]
        custom_provider: bool,
        #[serde(default, rename = "customThinkingBudget")]
        custom_thinking_budget: u32,
    },
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct AgyPluginParseRequest {
    pub(crate) output: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct AgyNativePlugin {
    pub(crate) name: String,
    pub(crate) version: Option<String>,
    pub(crate) enabled: Option<bool>,
    pub(crate) source: Option<String>,
    pub(crate) components: Map<String, Value>,
}

pub(crate) fn routes<S>() -> Router<S>
where
    S: Clone + Send + Sync + 'static,
{
    Router::new()
        .route("/api/local/cli/controls/claude", post(handle_claude_control))
        .route("/api/local/cli/plugins/agy/parse", post(handle_agy_plugin_parse))
}

pub(crate) fn resolve_claude_control(req: &ClaudeControlRequest) -> Result<Value, String> {
    match req {
        ClaudeControlRequest::Effort { level } => {
            let normalized = level
                .as_deref()
                .map(str::trim)
                .filter(|v| !v.is_empty() && !v.eq_ignore_ascii_case("default") && !v.eq_ignore_ascii_case("auto"))
                .map(str::to_ascii_lowercase);
            if let Some(ref value) = normalized {
                if !CLAUDE_EFFORT_LEVELS.contains(&value.as_str()) {
                    return Err(format!("Unsupported Claude effort level: {value}"));
                }
            }
            let spawn_effort = normalized.as_deref().unwrap_or("default");
            Ok(json!({
                "effort": normalized,
                "spawnEffort": spawn_effort,
                "controlRequest": {
                    "subtype": "apply_flag_settings",
                    "settings": {
                        "effortLevel": normalized
                    }
                }
            }))
        }
        ClaudeControlRequest::Thinking {
            enabled,
            custom_provider,
            custom_thinking_budget,
        } => {
            let budget = if *custom_provider {
                *custom_thinking_budget
            } else {
                CLAUDE_OFFICIAL_THINKING_BUDGET
            };
            let send_live = !(*enabled && budget == 0);
            let max_thinking_tokens = if *enabled { budget } else { 0 };
            let thinking_display = if *enabled { Some("summarized") } else { None };
            Ok(json!({
                "enabled": enabled,
                "budget": budget,
                "sendLive": send_live,
                "maxThinkingTokens": max_thinking_tokens,
                "thinkingDisplay": thinking_display,
                "spawnThinking": if *enabled { "on" } else { "off" }
            }))
        }
    }
}

pub(crate) fn valid_agy_plugin_name(value: &str) -> bool {
    let bytes = value.as_bytes();
    if bytes.is_empty() || bytes.len() > 128 {
        return false;
    }
    if !bytes[0].is_ascii_alphanumeric() {
        return false;
    }
    bytes
        .iter()
        .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'.' | b'-'))
}

pub(crate) fn parse_agy_native_plugins(output: &str) -> Result<Vec<AgyNativePlugin>, String> {
    let parsed: Value = serde_json::from_str(output.trim())
        .map_err(|err| format!("AGY 未返回官方插件 JSON 列表：{err}"))?;
    let array = parsed
        .as_array()
        .ok_or_else(|| "AGY 未返回官方插件 JSON 列表。".to_owned())?;

    let mut plugins = Vec::with_capacity(array.len());
    let mut seen_names = HashSet::with_capacity(array.len());

    for raw in array {
        let item = raw
            .as_object()
            .ok_or_else(|| "无效的 AGY 插件记录。".to_owned())?;
        let name = item
            .get("name")
            .and_then(Value::as_str)
            .filter(|v| valid_agy_plugin_name(v))
            .ok_or_else(|| "AGY 插件缺少有效名称。".to_owned())?
            .to_owned();
        if !seen_names.insert(name.clone()) {
            return Err("AGY 返回重复插件名称。".to_owned());
        }
        let mut components = Map::new();
        for kind in ["skills", "agents", "rules", "mcpServers", "hooks"] {
            if let Some(values) = item.get(kind) {
                let arr = values
                    .as_array()
                    .ok_or_else(|| "无效的插件组件列表。".to_owned())?;
                let mut names = Vec::with_capacity(arr.len());
                for entry in arr {
                    let s = entry
                        .as_str()
                        .ok_or_else(|| "无效的插件组件名称。".to_owned())?;
                    names.push(Value::String(s.to_owned()));
                }
                components.insert(kind.to_owned(), Value::Array(names));
            }
        }
        plugins.push(AgyNativePlugin {
            name,
            version: item.get("version").and_then(Value::as_str).map(ToOwned::to_owned),
            enabled: item.get("enabled").and_then(Value::as_bool),
            source: item.get("source").and_then(Value::as_str).map(ToOwned::to_owned),
            components,
        });
    }
    Ok(plugins)
}

async fn handle_claude_control(Json(req): Json<ClaudeControlRequest>) -> Json<Value> {
    match resolve_claude_control(&req) {
        Ok(data) => Json(json!({ "success": true, "data": data })),
        Err(error) => Json(json!({ "success": false, "error": error })),
    }
}

async fn handle_agy_plugin_parse(Json(req): Json<AgyPluginParseRequest>) -> Json<Value> {
    match parse_agy_native_plugins(&req.output) {
        Ok(plugins) => Json(json!({ "success": true, "plugins": plugins })),
        Err(error) => Json(json!({ "success": false, "error": error })),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn claude_effort_and_thinking_controls_validate_and_map() {
        let high = resolve_claude_control(&ClaudeControlRequest::Effort {
            level: Some("HIGH".to_owned()),
        })
        .unwrap();
        assert_eq!(high["effort"], "high");
        assert_eq!(high["spawnEffort"], "high");
        assert_eq!(high["controlRequest"]["settings"]["effortLevel"], "high");

        let default = resolve_claude_control(&ClaudeControlRequest::Effort { level: None }).unwrap();
        assert!(default["effort"].is_null());
        assert_eq!(default["spawnEffort"], "default");

        assert!(resolve_claude_control(&ClaudeControlRequest::Effort {
            level: Some("ultra-invalid".to_owned()),
        })
        .is_err());

        let official_on = resolve_claude_control(&ClaudeControlRequest::Thinking {
            enabled: true,
            custom_provider: false,
            custom_thinking_budget: 0,
        })
        .unwrap();
        assert_eq!(official_on["sendLive"], true);
        assert_eq!(official_on["maxThinkingTokens"], CLAUDE_OFFICIAL_THINKING_BUDGET);
        assert_eq!(official_on["thinkingDisplay"], "summarized");

        let custom_zero = resolve_claude_control(&ClaudeControlRequest::Thinking {
            enabled: true,
            custom_provider: true,
            custom_thinking_budget: 0,
        })
        .unwrap();
        assert_eq!(custom_zero["sendLive"], false);
        assert_eq!(custom_zero["spawnThinking"], "on");
    }

    #[test]
    fn agy_plugin_parser_validates_schema_and_rejects_duplicates() {
        let valid = r#"[{"name":"agclio-feedback","version":"1.0.0","enabled":true,"hooks":["agclio-feedback"]}]"#;
        let parsed = parse_agy_native_plugins(valid).unwrap();
        assert_eq!(parsed.len(), 1);
        assert_eq!(parsed[0].name, "agclio-feedback");
        assert_eq!(parsed[0].enabled, Some(true));

        let dup = r#"[{"name":"a"},{"name":"a"}]"#;
        assert!(parse_agy_native_plugins(dup).is_err());

        let bad_name = r#"[{"name":"../evil"}]"#;
        assert!(parse_agy_native_plugins(bad_name).is_err());
    }
}
