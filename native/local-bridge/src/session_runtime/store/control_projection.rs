//! Pure UI projection for non-blocking interaction requests and pending/rejected
//! control transitions across Claude, Codex, OpenCode, and ACP.
//! Native provider records remain authoritative.
use crate::session_runtime::types::{
    ApprovalItem, CanonicalControlTransition, ConfigOption, ProviderId, SessionSnapshot,
};
use serde_json::Value;
use std::collections::{HashMap, HashSet};

fn json_scalar_string(value: &Value) -> Option<String> {
    match value {
        Value::String(s) => Some(s.clone()),
        Value::Number(n) => Some(n.to_string()),
        Value::Bool(b) => Some(b.to_string()),
        _ => None,
    }
}

fn flatten_choice_rows(option: &ConfigOption) -> Vec<&Value> {
    let mut rows = Vec::new();
    for entry in &option.choices {
        if let Some(opts) = entry.get("options").and_then(Value::as_array) {
            rows.extend(opts.iter());
        } else {
            rows.push(entry);
        }
    }
    rows
}

fn choice_id_and_native_value<'a>(row: &'a Value) -> Option<(String, &'a Value)> {
    match row {
        Value::Object(obj) => {
            let id = obj
                .get("id")
                .and_then(json_scalar_string)
                .or_else(|| obj.get("value").and_then(json_scalar_string))?;
            let native = obj.get("value").or_else(|| obj.get("id"))?;
            Some((id, native))
        }
        Value::String(_) | Value::Number(_) | Value::Bool(_) => {
            let id = json_scalar_string(row)?;
            Some((id, row))
        }
        _ => None,
    }
}

fn match_option_choice_id(option: &ConfigOption, target: &Value, sandbox: bool) -> Option<String> {
    let rows = flatten_choice_rows(option);
    for row in &rows {
        let Some((id, native)) = choice_id_and_native_value(row) else {
            continue;
        };
        if native == target {
            return Some(id);
        }
        if sandbox {
            if let (Some(a), Some(b)) = (codex_sandbox_mode(target), codex_sandbox_mode(native)) {
                if a == b {
                    return Some(id);
                }
            }
        }
    }
    if rows.is_empty() {
        let is_bool = option
            .control_type
            .as_deref()
            .is_some_and(|t| t.eq_ignore_ascii_case("boolean"))
            || (option
                .control_type
                .as_deref()
                .is_none_or(|t| t.trim().is_empty())
                && option.value.is_boolean());
        if is_bool {
            if let Some(b) = target.as_bool() {
                return Some(if b { "true" } else { "false" }.to_owned());
            }
        }
    }
    None
}

fn codex_sandbox_mode(value: &Value) -> Option<String> {
    let raw = value
        .as_object()
        .and_then(|obj| obj.get("type"))
        .unwrap_or(value);
    let s = json_scalar_string(raw)?;
    let normalized = match s.as_str() {
        "readOnly" | "read-only" => "read-only",
        "workspaceWrite" | "workspace-write" => "workspace-write",
        "dangerFullAccess" | "danger-full-access" => "danger-full-access",
        other => other,
    };
    Some(normalized.to_owned())
}

fn derive_claude_transitions(snapshot: &SessionSnapshot) -> Vec<CanonicalControlTransition> {
    let Some(ext) = snapshot.native_ext.as_object() else {
        return Vec::new();
    };
    let mut out = Vec::new();
    for option in &snapshot.config_options {
        let subtype = match option.id.as_str() {
            "model" => "set_model",
            "permission_mode" => "set_permission_mode",
            "thinking_budget" => "set_max_thinking_tokens",
            "effort" | "fast_mode" | "ultracode" => "apply_flag_settings",
            _ => continue,
        };
        let extract_target = |request: Option<&Value>| -> Option<String> {
            let req = request?.as_object()?;
            let owned_fast: Value;
            let value: &Value = match option.id.as_str() {
                "model" => req.get("model")?,
                "permission_mode" => req.get("mode")?,
                "thinking_budget" => req.get("max_thinking_tokens")?,
                "effort" => req.get("settings")?.as_object()?.get("effortLevel")?,
                "ultracode" => req.get("settings")?.as_object()?.get("ultracode")?,
                "fast_mode" => {
                    let b = req
                        .get("settings")?
                        .as_object()?
                        .get("fastMode")?
                        .as_bool()?;
                    owned_fast = Value::String(if b { "on" } else { "off" }.to_owned());
                    &owned_fast
                }
                _ => return None,
            };
            match_option_choice_id(option, value, false).or_else(|| json_scalar_string(value))
        };

        let pending = ext.get("pendingConfig").and_then(|v| v.get(subtype));
        if let Some(target) = extract_target(pending) {
            out.push(CanonicalControlTransition {
                control_id: option.id.clone(),
                target_choice_id: target,
                state: "preparedForNextTurn".to_owned(),
                reason: None,
            });
            continue;
        }

        let rejected = ext.get("pendingConfigRejected").and_then(|v| v.get(subtype));
        if let Some(rej_obj) = rejected.and_then(Value::as_object) {
            let rejected_target = extract_target(rej_obj.get("request"));
            let reason = rej_obj.get("error").and_then(json_scalar_string);
            if let (Some(target), Some(reason)) = (rejected_target, reason) {
                out.push(CanonicalControlTransition {
                    control_id: option.id.clone(),
                    target_choice_id: target,
                    state: "rejected".to_owned(),
                    reason: Some(reason),
                });
                continue;
            }
        }

        if matches!(option.id.as_str(), "effort" | "ultracode") {
            let accepted = ext.get("acceptedConfig").and_then(|v| v.get(subtype));
            if let Some(target) = extract_target(accepted) {
                out.push(CanonicalControlTransition {
                    control_id: option.id.clone(),
                    target_choice_id: target,
                    state: "preparedForNextTurn".to_owned(),
                    reason: None,
                });
            }
        }
    }
    out
}

fn derive_codex_transitions(snapshot: &SessionSnapshot) -> Vec<CanonicalControlTransition> {
    let Some(pending) = snapshot
        .native_ext
        .get("pendingConfig")
        .and_then(Value::as_object)
    else {
        return Vec::new();
    };
    let mut out = Vec::new();
    let mut seen_model = false;
    for option in &snapshot.config_options {
        let value = match option.id.as_str() {
            "model" => pending.get("model"),
            "effort" => pending
                .get("effort")
                .or_else(|| pending.get("reasoningEffort")),
            "collaborationMode" => pending
                .get("collaborationMode")
                .and_then(|v| v.get("mode")),
            "permissionProfile" => pending.get("permissions"),
            "sandboxMode" => pending
                .get("sandboxPolicy")
                .or_else(|| pending.get("sandboxMode"))
                .or_else(|| pending.get("sandbox")),
            "approvalPolicy" => pending.get("approvalPolicy"),
            "serviceTier" => pending.get("serviceTier"),
            "approvalsReviewer" => pending.get("approvalsReviewer"),
            _ => None,
        };
        let Some(value) = value else { continue };
        let is_sandbox = option.id == "sandboxMode";
        let target = match_option_choice_id(option, value, is_sandbox).or_else(|| {
            if is_sandbox {
                codex_sandbox_mode(value)
            } else {
                json_scalar_string(value)
            }
        });
        if let Some(target) = target {
            if option.id == "model" {
                seen_model = true;
            }
            out.push(CanonicalControlTransition {
                control_id: option.id.clone(),
                target_choice_id: target,
                state: "preparedForNextTurn".to_owned(),
                reason: None,
            });
        }
    }
    if !seen_model {
        if let Some(model) = pending.get("model").and_then(json_scalar_string) {
            out.push(CanonicalControlTransition {
                control_id: "model".to_owned(),
                target_choice_id: model,
                state: "preparedForNextTurn".to_owned(),
                reason: None,
            });
        }
    }
    out
}

fn derive_opencode_transitions(snapshot: &SessionSnapshot) -> Vec<CanonicalControlTransition> {
    let Some(pending) = snapshot
        .native_ext
        .get("pendingConfig")
        .and_then(Value::as_object)
    else {
        return Vec::new();
    };
    let native_model = snapshot
        .config_options
        .iter()
        .find(|o| o.id == "model")
        .and_then(|o| json_scalar_string(&o.value));
    let pending_model = pending.get("model").and_then(json_scalar_string);
    let mut out = Vec::new();
    for option in &snapshot.config_options {
        let field = match option.id.as_str() {
            "model" | "agent" | "variant" => option.id.as_str(),
            "permission" => "permissionMode",
            _ => continue,
        };
        if field == "variant" && pending_model.is_some() && pending_model != native_model {
            continue;
        }
        let Some(raw) = pending.get(field) else {
            continue;
        };
        let normalized = if field == "variant" && raw.as_str() == Some("") {
            Value::Null
        } else {
            raw.clone()
        };
        let choice = match_option_choice_id(option, &normalized, false)
            .or_else(|| json_scalar_string(&normalized))
            .or_else(|| {
                if field == "variant" && normalized.is_null() {
                    Some("default".to_owned())
                } else {
                    None
                }
            });
        if let Some(choice) = choice {
            out.push(CanonicalControlTransition {
                control_id: option.id.clone(),
                target_choice_id: choice,
                state: "preparedForNextTurn".to_owned(),
                reason: None,
            });
        }
    }
    out
}

fn derive_acp_transitions(snapshot: &SessionSnapshot) -> Vec<CanonicalControlTransition> {
    let Some(pending) = snapshot
        .native_ext
        .get("pendingConfig")
        .and_then(Value::as_object)
    else {
        return Vec::new();
    };
    let mut out = Vec::new();
    if let Some(model_id) = pending.get("modelId").and_then(json_scalar_string) {
        out.push(CanonicalControlTransition {
            control_id: "session/set_model".to_owned(),
            target_choice_id: model_id,
            state: "preparedForNextTurn".to_owned(),
            reason: None,
        });
    }
    if let Some(mode_id) = pending.get("modeId").and_then(json_scalar_string) {
        out.push(CanonicalControlTransition {
            control_id: "session/set_mode".to_owned(),
            target_choice_id: mode_id,
            state: "preparedForNextTurn".to_owned(),
            reason: None,
        });
    }
    if let Some(config_opts) = pending.get("configOptions").and_then(Value::as_object) {
        for (control_id, raw) in config_opts {
            if let Some(choice) = json_scalar_string(raw) {
                out.push(CanonicalControlTransition {
                    control_id: control_id.clone(),
                    target_choice_id: choice,
                    state: "preparedForNextTurn".to_owned(),
                    reason: None,
                });
            }
        }
    }
    out
}

pub(super) fn derive_control_transitions(
    snapshot: &SessionSnapshot,
) -> Vec<CanonicalControlTransition> {
    match snapshot.key.provider {
        ProviderId::Claude => derive_claude_transitions(snapshot),
        ProviderId::Codex => derive_codex_transitions(snapshot),
        ProviderId::Opencode => derive_opencode_transitions(snapshot),
        ProviderId::Acp => derive_acp_transitions(snapshot),
        _ => Vec::new(),
    }
}

pub(super) fn derive_non_blocking_interactions(snapshot: &SessionSnapshot) -> Vec<ApprovalItem> {
    let Some(raw) = snapshot
        .native_ext
        .get("interactionRequests")
        .and_then(Value::as_array)
    else {
        return Vec::new();
    };
    let mut decoded = Vec::new();
    let mut counts: HashMap<String, usize> = HashMap::new();
    for elem in raw {
        let Ok(item) = serde_json::from_value::<ApprovalItem>(elem.clone()) else {
            continue;
        };
        if item.request_id.trim().is_empty() || item.kind.trim().is_empty() {
            continue;
        }
        *counts.entry(item.request_id.clone()).or_insert(0) += 1;
        decoded.push(item);
    }
    let blocking_ids: HashSet<&str> = snapshot
        .pending_approvals
        .iter()
        .map(|a| a.request_id.as_str())
        .collect();
    decoded
        .into_iter()
        .filter(|item| {
            !blocking_ids.contains(item.request_id.as_str())
                && counts.get(&item.request_id) == Some(&1)
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::session_runtime::{
        store::SessionStore,
        types::{SessionCanonicalMeta, SessionDelta, SessionKey},
    };
    use serde_json::json;

    fn key(provider: ProviderId, id: &str) -> SessionKey {
        SessionKey::validated("default", provider, id).unwrap()
    }

    #[test]
    fn non_blocking_interactions_exclude_blocking_and_duplicate_ids() {
        let store = SessionStore::new();
        let k = key(ProviderId::Codex, "codex-int");
        store.apply_delta(
            &k,
            SessionDelta::ApprovalAdded {
                approval: ApprovalItem {
                    request_id: "blk-1".to_owned(),
                    kind: "command".to_owned(),
                    title: "Blocking".to_owned(),
                    preview: None,
                    options: Vec::new(),
                    payload: json!({}),
                },
            },
        );
        store.apply_delta(
            &k,
            SessionDelta::NativeExtPatched {
                patch: json!({
                    "interactionRequests": [
                        { "requestId": "blk-1", "kind": "notice", "title": "Shadowed" },
                        { "requestId": "dup-1", "kind": "notice", "title": "Dup A" },
                        { "requestId": "dup-1", "kind": "notice", "title": "Dup B" },
                        { "requestId": "ok-1", "kind": "question", "title": "Non-blocking" },
                        { "requestId": "", "kind": "question", "title": "Blank" }
                    ]
                }),
            },
        );
        let snap = store.snapshot(&k).unwrap();
        let interactions = snap
            .canonical_meta
            .non_blocking_interactions
            .as_ref()
            .unwrap();
        assert_eq!(interactions.len(), 1);
        assert_eq!(interactions[0].request_id, "ok-1");

        // Resolving/clearing interactionRequests leaves Some(empty) to clear stale items.
        store.apply_delta(
            &k,
            SessionDelta::NativeExtPatched {
                patch: json!({ "interactionRequests": null }),
            },
        );
        assert_eq!(
            store
                .snapshot(&k)
                .unwrap()
                .canonical_meta
                .non_blocking_interactions,
            Some(Vec::new())
        );
    }

    #[test]
    fn claude_codex_opencode_and_acp_control_transitions_project_and_resist_forgery() {
        let store = SessionStore::new();

        // Claude: pending, rejected, and acceptedConfig for effort
        let claude = key(ProviderId::Claude, "claude-ctrl");
        store.apply_delta(
            &claude,
            SessionDelta::ConfigUpdated {
                config_options: vec![
                    ConfigOption {
                        id: "model".to_owned(),
                        category: "model".to_owned(),
                        label: "Model".to_owned(),
                        description: None,
                        control_type: None,
                        value: json!("sonnet"),
                        choices: vec![json!({"id": "opus", "value": "claude-opus-4"})],
                    },
                    ConfigOption {
                        id: "fast_mode".to_owned(),
                        category: "mode".to_owned(),
                        label: "Fast".to_owned(),
                        description: None,
                        control_type: None,
                        value: json!("off"),
                        choices: vec![json!("on"), json!("off")],
                    },
                    ConfigOption {
                        id: "effort".to_owned(),
                        category: "effort".to_owned(),
                        label: "Effort".to_owned(),
                        description: None,
                        control_type: None,
                        value: json!("medium"),
                        choices: vec![json!("high"), json!("medium")],
                    },
                ],
            },
        );
        store.apply_delta(
            &claude,
            SessionDelta::NativeExtPatched {
                patch: json!({
                    "pendingConfig": { "set_model": { "model": "claude-opus-4" } },
                    "pendingConfigRejected": {
                        "apply_flag_settings": {
                            "request": { "settings": { "fastMode": true } },
                            "error": "unsupported"
                        }
                    },
                    "acceptedConfig": {
                        "apply_flag_settings": { "settings": { "effortLevel": "high" } }
                    }
                }),
            },
        );
        let c_trans = store
            .snapshot(&claude)
            .unwrap()
            .canonical_meta
            .control_transitions
            .unwrap();
        assert!(c_trans.iter().any(|t| {
            t.control_id == "model"
                && t.target_choice_id == "opus"
                && t.state == "preparedForNextTurn"
        }));
        assert!(c_trans.iter().any(|t| {
            t.control_id == "fast_mode"
                && t.target_choice_id == "on"
                && t.state == "rejected"
                && t.reason.as_deref() == Some("unsupported")
        }));
        assert!(c_trans.iter().any(|t| {
            t.control_id == "effort"
                && t.target_choice_id == "high"
                && t.state == "preparedForNextTurn"
        }));

        // Codex: sandboxMode camelCase -> kebab-case normalization + pending model
        let codex = key(ProviderId::Codex, "codex-ctrl");
        store.apply_delta(
            &codex,
            SessionDelta::ConfigUpdated {
                config_options: vec![ConfigOption {
                    id: "sandboxMode".to_owned(),
                    category: "sandbox".to_owned(),
                    label: "Sandbox".to_owned(),
                    description: None,
                    control_type: None,
                    value: json!("read-only"),
                    choices: vec![json!("read-only"), json!("workspace-write")],
                }],
            },
        );
        store.apply_delta(
            &codex,
            SessionDelta::NativeExtPatched {
                patch: json!({
                    "pendingConfig": {
                        "model": "gpt-5.4",
                        "sandboxPolicy": { "type": "workspaceWrite" }
                    }
                }),
            },
        );
        let x_trans = store
            .snapshot(&codex)
            .unwrap()
            .canonical_meta
            .control_transitions
            .unwrap();
        assert!(x_trans.iter().any(|t| {
            t.control_id == "sandboxMode" && t.target_choice_id == "workspace-write"
        }));
        assert!(x_trans
            .iter()
            .any(|t| t.control_id == "model" && t.target_choice_id == "gpt-5.4"));

        // ACP: session/set_model, session/set_mode, configOptions + anti-forgery
        let acp = key(ProviderId::Acp, "acp-ctrl");
        store.apply_delta(
            &acp,
            SessionDelta::NativeExtPatched {
                patch: json!({
                    "pendingConfig": {
                        "modelId": "gemini-4",
                        "modeId": "plan",
                        "configOptions": { "reasoning": "high" }
                    }
                }),
            },
        );
        let mut forged = SessionCanonicalMeta::default();
        forged.control_transitions = Some(vec![CanonicalControlTransition {
            control_id: "fake".to_owned(),
            target_choice_id: "fake".to_owned(),
            state: "rejected".to_owned(),
            reason: Some("forged".to_owned()),
        }]);
        let ev = store.apply_delta(
            &acp,
            SessionDelta::CanonicalMetaUpdated {
                canonical_meta: forged,
            },
        );
        let SessionDelta::CanonicalMetaUpdated { canonical_meta } = &ev.delta else {
            panic!("unexpected delta");
        };
        let a_trans = canonical_meta.control_transitions.as_ref().unwrap();
        assert_eq!(a_trans.len(), 3);
        assert!(a_trans.iter().all(|t| t.control_id != "fake"));
    }
}
