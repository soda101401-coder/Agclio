//! Native Claude configuration projection.

use super::{PERMISSION_MODE_CHOICES, upsert_config_option};
use crate::session_runtime::{store::SessionStore, types::{ConfigOption, SessionKey}};
use serde_json::{Value, json};

pub(super) fn build_config_options(store: &SessionStore, key: &SessionKey, ev: &Value) -> Vec<ConfigOption> {
    let mut options = store
        .snapshot(key)
        .map(|s| s.config_options)
        .unwrap_or_default();
    let mut changed = false;

    if let Some(model) = ev["model"].as_str().filter(|s| !s.is_empty()) {
        let choices = ev["models"].as_array().cloned().unwrap_or_default();
        upsert_config_option(
            &mut options,
            ConfigOption {
                id: "model".to_owned(),
                category: "model".to_owned(),
                label: "Model".to_owned(),
                description: None,
                control_type: None,
                value: json!(model),
                choices,
            },
        );
        changed = true;
    }
    if let Some(mode) = ev["permissionMode"]
        .as_str()
        .or_else(|| ev["current_permission_mode"].as_str())
        .or_else(|| ev["mode"].as_str())
        .filter(|s| !s.is_empty())
    {
        upsert_config_option(
            &mut options,
            ConfigOption {
                id: "permission_mode".to_owned(),
                category: "permission".to_owned(),
                label: "Permission Mode".to_owned(),
                description: None,
                control_type: None,
                value: json!(mode),
                choices: PERMISSION_MODE_CHOICES.iter().map(|m| json!(m)).collect(),
            },
        );
        changed = true;
    }
    if let Some(effort) = ev["effort"]
        .as_str()
        .or_else(|| ev["effortLevel"].as_str())
        .filter(|s| !s.is_empty())
    {
        upsert_config_option(
            &mut options,
            ConfigOption {
                id: "effort".to_owned(),
                category: "thought_level".to_owned(),
                label: "Effort".to_owned(),
                description: None,
                control_type: None,
                value: json!(effort),
                choices: vec![
                    json!("default"),
                    json!("low"),
                    json!("medium"),
                    json!("high"),
                    json!("xhigh"),
                    json!("max"),
                    json!("ultracode"),
                ],
            },
        );
        changed = true;
    }
    if let Some(budget) = ev["max_thinking_tokens"]
        .as_u64()
        .or_else(|| ev["thinkingBudget"].as_u64())
    {
        upsert_config_option(
            &mut options,
            ConfigOption {
                id: "thinking_budget".to_owned(),
                category: "thought_level".to_owned(),
                label: "Thinking Budget".to_owned(),
                description: None,
                control_type: None,
                value: json!(budget),
                choices: Vec::new(),
            },
        );
        changed = true;
    }
    if let Some(style) = ev["output_style"].as_str().filter(|s| !s.is_empty()) {
        let choices = ev["available_output_styles"]
            .as_array()
            .cloned()
            .unwrap_or_default();
        upsert_config_option(
            &mut options,
            ConfigOption {
                id: "output_style".to_owned(),
                category: "style".to_owned(),
                label: "Output Style".to_owned(),
                description: None,
                control_type: None,
                value: json!(style),
                choices,
            },
        );
        changed = true;
    }
    if let Some(fast) = ev["fast_mode_state"].as_str().filter(|s| !s.is_empty()) {
        upsert_config_option(
            &mut options,
            ConfigOption {
                id: "fast_mode".to_owned(),
                category: "speed".to_owned(),
                label: "Fast Mode".to_owned(),
                description: None,
                control_type: Some("boolean".to_owned()),
                value: json!(fast),
                choices: vec![json!("off"), json!("on")],
            },
        );
        changed = true;
    }

    if changed {
        options
    } else {
        Vec::new()
    }
}
