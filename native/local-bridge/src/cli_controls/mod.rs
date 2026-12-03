//! Claude Code effort and thinking native control/spawn payload resolution.

use axum::{Json, Router, routing::post};
use serde::Deserialize;
use serde_json::{Value, json};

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

pub(crate) fn routes<S>() -> Router<S>
where
    S: Clone + Send + Sync + 'static,
{
    Router::new()
        .route("/api/local/cli/controls/claude", post(handle_claude_control))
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

async fn handle_claude_control(Json(req): Json<ClaudeControlRequest>) -> Json<Value> {
    match resolve_claude_control(&req) {
        Ok(data) => Json(json!({ "success": true, "data": data })),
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
}
