//! OpenCode permission management: approval modes, session permission rule generation,
//! and ACP launch environment overrides.

use serde_json::{Value, json};

use super::PermissionOption;

pub(crate) const MODES: &[&str] = &["ask", "default", "auto"];

pub(crate) fn is_valid_mode(mode: &str) -> bool {
    MODES.contains(&mode)
}

fn rule(action: &str, effect: &str, resource: &str) -> Value {
    json!({
        "action": action,
        "resource": resource,
        "effect": effect
    })
}

/// Build OpenCode session `permissions` rule array for `(mode, agent)`.
/// Session rules are evaluated after the agent's own rules, so they take precedence;
/// the `plan` agent always preserves its "no edits" rule.
pub(crate) fn session_rules(mode: &str, agent: &str) -> Option<Vec<Value>> {
    let plan = agent == "plan";
    match mode {
        "auto" => {
            let mut rules = vec![rule("*", "allow", "*")];
            if plan {
                rules.push(rule("edit", "deny", "*"));
            }
            Some(rules)
        }
        "ask" => {
            let mut rules = vec![rule("shell", "ask", "*")];
            if !plan {
                rules.push(rule("edit", "ask", "*"));
            }
            rules.push(rule("webfetch", "ask", "*"));
            rules.push(rule("websearch", "ask", "*"));
            rules.push(rule("external_directory", "ask", "*"));
            // Files copied by the app for chat uploads (OpenCode's `*` matches across folders; last match wins).
            rules.push(rule("external_directory", "allow", "*/.antigem/uploads/*"));
            // Agent memory files and past chats referenced by the app.
            rules.push(rule("external_directory", "allow", "*/.antigem/memory/*"));
            Some(rules)
        }
        _ => None,
    }
}

pub(crate) fn build_params(mode: &str, agent: &str) -> Result<Value, String> {
    if !is_valid_mode(mode) {
        return Err(format!("Unknown OpenCode permission mode: {mode}"));
    }
    let rules = session_rules(mode, agent);
    let acp_env = if mode == "auto" {
        json!({ "OPENCODE_PERMISSION": "{\"*\":\"allow\"}" })
    } else {
        json!({})
    };
    Ok(json!({
        "mode": mode,
        "agent": agent,
        "permissions": rules.unwrap_or_default(),
        "hasExplicitRules": session_rules(mode, agent).is_some(),
        "acpEnv": acp_env
    }))
}

pub(crate) fn shortcut_mapping() -> &'static [(&'static str, &'static str)] {
    &[("ask", "manual"), ("default", "default"), ("auto", "auto")]
}

pub(crate) fn resolve_catalog(
    ids: &[String],
    current_mode: Option<&str>,
) -> (Vec<PermissionOption>, Vec<PermissionOption>) {
    let all: Vec<PermissionOption> = shortcut_mapping()
        .iter()
        .filter(|(id, _)| ids.is_empty() || ids.iter().any(|candidate| candidate.as_str() == *id))
        .map(|(id, kind)| {
            let (approval, scope) = match *id {
                "ask" => ("ask", "workspace"),
                "auto" => ("auto", "full_disk"),
                _ => ("config_default", "workspace"),
            };
            PermissionOption {
                id: (*id).to_owned(),
                kind: (*kind).to_owned(),
                selected: current_mode == Some(*id),
                supported: true,
                approval_policy: Some(approval.to_owned()),
                file_access_scope: Some(scope.to_owned()),
                unadapted_reason: None,
            }
        })
        .collect();
    (all.clone(), all)
}
