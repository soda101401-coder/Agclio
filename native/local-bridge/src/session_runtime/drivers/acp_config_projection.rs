//! Native ACP config option wire projection.

use crate::session_runtime::types::ConfigOption;
use serde_json::Value;
use std::collections::HashSet;

fn normalize_acp_category(raw_category: Option<&str>, id: &str) -> &'static str {
    let key = id.trim().to_ascii_lowercase();
    let compact = key.replace(['_', '-'], "");
    match raw_category
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_ascii_lowercase)
        .as_deref()
    {
        Some("agent_preset" | "agentpreset" | "preset") => return "agent_preset",
        Some("model") => return "model",
        Some("permission" | "approval" | "sandbox") => return "permission",
        _ if matches!(compact.as_str(), "agentpreset" | "preset") => return "agent_preset",
        _ if matches!(compact.as_str(), "thinkingenabled" | "enablethinking" | "thinking" | "reasoningeffort" | "thinkinglevel") => return "thought_level",
        Some("model_config") => return "model_config",
        Some("mode" | "collaboration_mode") => return "mode",
        Some("thought_level" | "reasoning" | "thinking") => return "thought_level",
        Some("speed" | "service_tier") => return "speed",
        Some("review") => return "review",
        _ => {}
    }

    if key == "model" {
        return "model";
    }
    if key.contains("permission")
        || key.contains("approval")
        || key.contains("sandbox")
        || key.contains("auto_execution")
        || key.contains("execution_policy")
    {
        return "permission";
    }
    if matches!(
        key.as_str(),
        "effort" | "reasoning" | "thinking" | "thought_level" | "reasoning_effort"
    ) || key.contains("reasoning_effort")
        || key.contains("thinking_level")
        || key.contains("thought_level")
    {
        return "thought_level";
    }
    if matches!(key.as_str(), "mode" | "collaboration_mode" | "planning_mode") {
        return "mode";
    }
    if matches!(key.as_str(), "speed" | "service_tier" | "fast_mode") {
        return "speed";
    }
    "other"
}

pub(super) fn parse_config_options(options: &[Value]) -> Vec<ConfigOption> {
    let mut seen = HashSet::new();
    options
        .iter()
        .filter_map(|opt| {
            let id = opt["configId"]
                .as_str()
                .or_else(|| opt["id"].as_str())
                .map(str::trim)
                .filter(|s| !s.is_empty())?
                .to_owned();
            if !seen.insert(id.clone()) {
                return None;
            }
            let description = opt["description"]
                .as_str()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_owned);
            let control_type = opt["type"]
                .as_str()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_owned)
                .or_else(|| opt["currentValue"].is_boolean().then(|| "boolean".to_owned()));
            let category = normalize_acp_category(opt["category"].as_str(), &id).to_owned();
            Some(ConfigOption {
                id,
                category,
                label: opt["name"].as_str().unwrap_or("").to_owned(),
                description,
                control_type,
                value: opt["currentValue"].clone(),
                choices: opt["options"].as_array().cloned().unwrap_or_default(),
            })
        })
        .collect()
}

/// Recursively consume the agent's advertised select groups and real boolean type.
pub(super) fn acp_choice_allows(option:&ConfigOption,value:&Value)->bool{
    fn matches(rows:&[Value],value:&Value)->bool{
        rows.iter().any(|row|row==value || row.get("value")==Some(value) || row.get("id")==Some(value)
            || row["options"].as_array().is_some_and(|children|matches(children,value)))
    }
    (option.control_type.as_deref()==Some("boolean")&&value.is_boolean()) || matches(&option.choices,value)
}

#[cfg(test)]
mod tests {
    use super::parse_config_options;
    use serde_json::json;

    #[test]
    fn grouped_native_choices_are_valid_initial_values() {
        let choices=super::parse_config_options(&[json!({"id":"effort","type":"select","currentValue":"low","options":[{"group":"tiers","name":"Tiers","options":[{"value":"low","name":"Low"},{"value":"high","name":"High"}]}]})]);
        assert!(super::acp_choice_allows(&choices[0],&json!("high")));
        assert!(!super::acp_choice_allows(&choices[0],&json!("unadvertised")));
    }

    #[test]
    fn normalizes_acp_aliases_and_permission_ids_while_preserving_unknown_other() {
        let raw = vec![
            json!({"id": "thinking", "category": "thinking", "name": "Thinking", "type": "select", "currentValue": "high", "options": [{"value": "low", "name": "Low"}, {"value": "high", "name": "High"}]}),
            json!({"id": "sandbox_mode", "category": "other", "name": "Sandbox", "type": "select", "currentValue": "read-only", "options": [{"value": "read-only", "name": "Read-only"}]}),
            json!({"id": "approval_policy", "name": "Approval", "type": "select", "currentValue": "ask", "options": [{"value": "ask", "name": "Ask"}]}),
            json!({"id": "service_tier", "category": "other", "name": "Speed", "type": "select", "currentValue": "fast", "options": [{"value": "fast", "name": "Fast"}]}),
            json!({"id": "web_search", "category": "other", "name": "Web Search", "currentValue": true}),
            json!({"id": "web_search", "category": "other", "name": "Duplicate", "currentValue": false}),
            json!({"id":"agentPreset", "category":"mode"}),
            json!({"id":"thinkingEnabled", "category":"other", "currentValue":true}),
            json!({"id":"permissionPreset", "category":"permission"}),
        ];
        let parsed = parse_config_options(&raw);
        let pairs: Vec<(&str, &str)> = parsed
            .iter()
            .map(|o| (o.id.as_str(), o.category.as_str()))
            .collect();
        assert_eq!(
            pairs,
            vec![
                ("thinking", "thought_level"),
                ("sandbox_mode", "permission"),
                ("approval_policy", "permission"),
                ("service_tier", "speed"),
                ("web_search", "other"),
                ("agentPreset", "agent_preset"),
                ("thinkingEnabled", "thought_level"),
                ("permissionPreset", "permission"),
            ]
        );
        assert_eq!(parsed[4].control_type.as_deref(), Some("boolean"));
    }
}
