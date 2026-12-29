//! Native Claude configuration projection.

use super::{ClaudeEventStore, PERMISSION_MODE_CHOICES, upsert_config_option};
use crate::session_runtime::types::{ConfigOption, SessionDelta, SessionKey};
use serde_json::{Value, json};

pub(crate) fn native_claude_model(row: &Value) -> &Value {
    row.get("native").filter(|m| m.is_object() && (m["value"].is_string() || m["id"].is_string())).unwrap_or(row)
}

/// None: not observed; Some(empty): native confirms unsupported.
pub(crate) fn native_claude_efforts(row: &Value) -> Option<Vec<Value>> {
    let model = native_claude_model(row);
    if model["supportsEffort"] == false { return Some(Vec::new()); }
    let levels = model["supportedEffortLevels"].as_array()?;
    let mut choices: Vec<Value> = levels.iter().filter(|v| v.as_str().is_some_and(|s| !s.is_empty())).cloned().collect();
    if !choices.is_empty() {
        choices.insert(0, json!({"id":"default","label":"Default","value":null}));
    }
    Some(choices)
}

pub(super) fn build_config_options(store: &ClaudeEventStore<'_>, key: &SessionKey, ev: &Value) -> Vec<ConfigOption> {
    let mut options = store
        .snapshot(key)
        .map(|s| s.config_options)
        .unwrap_or_default();
    let mut changed = false;
    let prior_model = options.iter().find(|o| o.id=="model").and_then(|o|o.value.as_str()).map(str::to_owned);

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
    let selected_model=options.iter().find(|o| o.id=="model").and_then(|o|o.value.as_str());
    let changed_model=selected_model!=prior_model.as_deref();
    let native_efforts=options.iter().find(|o|o.id=="model").and_then(|o|
        o.choices.iter().find(|row| {
            let model=native_claude_model(row);
            model["value"].as_str().or_else(||model["id"].as_str()).or_else(||row.as_str())==selected_model
        })).and_then(native_claude_efforts);
    if native_efforts.as_ref().is_some_and(Vec::is_empty) {
        let before=options.len();
        options.retain(|o|o.id!="effort");
        changed |= before!=options.len();
    } else if let Some(effort)=ev.get("effort").or_else(||ev.get("effortLevel")).filter(|v|v.is_null()||v.as_str().is_some_and(|s|!s.is_empty())) {
        let choices=native_efforts.clone().unwrap_or_else(|| if changed_model {Vec::new()} else {
            options.iter().find(|o|o.id=="effort").map(|o|o.choices.clone()).unwrap_or_default()
        });
        options.retain(|o|o.id!="effort");
        options.push(ConfigOption{id:"effort".into(),category:"thought_level".into(),label:"Effort".into(),description:None,control_type:None,value:effort.clone(),choices});
        changed=true;
        store.apply_delta(key,SessionDelta::NativeExtPatched{patch:json!({"acceptedConfig":{"apply_flag_settings":{"settings":{"effortLevel":Value::Null}}}})});
    } else if changed_model || native_efforts.is_some() {
        let previous=options.iter().find(|o|o.id=="effort").cloned();
        let choices=native_efforts.unwrap_or_default();
        let differs=previous.as_ref().is_none_or(|o|o.choices!=choices);
        if changed_model || (differs && !choices.is_empty()) {
            options.retain(|o|o.id!="effort");
            if !choices.is_empty() || (!changed_model && previous.is_some()) {
                let value=if changed_model {Value::Null} else {previous.map(|o|o.value).unwrap_or(Value::Null)};
                options.push(ConfigOption{id:"effort".into(),category:"thought_level".into(),label:"Effort".into(),description:None,control_type:None,value,choices});
            }
            changed=true;
        }
    }
    // Native get_settings exposes requested and available independently. Never infer
    // Ultracode from xhigh/max effort, or label the preference as effective.
    let previous_ultra = store.snapshot(key).map(|s| s.native_ext["claudeUltracode"].clone()).unwrap_or(Value::Null);
    let mut ultra = if changed_model { json!({}) } else { previous_ultra.clone() };
    if !ultra.is_object() { ultra = json!({}); }
    let mut ultra_observed = false;
    for (native, projected) in [("ultracodeAvailable","available"), ("ultracodeRequested","requested"), ("ultracode","effective")] {
        if let Some(value) = ev[native].as_bool() {
            ultra[projected] = json!(value);
            ultra_observed = true;
        }
    }
    if ultra_observed && !ev["ultracode"].is_boolean() && (ev["ultracodeRequested"].is_boolean() || ev["ultracodeAvailable"].is_boolean()) {
        // An old in-effect observation does not confirm a new requested/available value.
        ultra["effective"] = Value::Null;
    }
    if changed_model || ultra_observed {
        let before = options.len();
        options.retain(|o| o.id != "ultracode");
        changed |= before != options.len();
        if ultra["available"] == true {
            if let Some(requested) = ultra["requested"].as_bool() {
                options.push(ConfigOption {
                    id:"ultracode".into(), category:"model_config".into(), label:"Ultracode".into(),
                    description:Some("Native session workflow preference".into()),
                    control_type:Some("boolean".into()), value:json!(requested),
                    choices:vec![json!(false),json!(true)],
                });
                changed = true;
            }
        }
        // Replace observations for a changed model; sparse events must not imply a
        // default value or resurrect a previous model's native capability.
        let patch = if changed_model {json!({
            "available":ultra["available"], "requested":ultra["requested"], "effective":ultra["effective"],
        })} else {ultra};
        store.apply_delta(key,SessionDelta::NativeExtPatched{patch:json!({"claudeUltracode":patch})});
        if ev["ultracodeRequested"].is_boolean() {
            store.apply_delta(key,SessionDelta::NativeExtPatched{patch:json!({
                "acceptedConfig":{"apply_flag_settings":{"settings":{"ultracode":Value::Null}}}
            })});
        }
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
