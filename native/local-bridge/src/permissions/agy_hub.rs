//! AGY Hub permission management: security presets, strict separation of command
//! auto-execution policy vs non-workspace file access scope vs artifact review/sandbox,
//! and global permission grant rule normalization/mutation.

use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

use super::PermissionOption;

pub(crate) const CMD_OFF: &str = "CASCADE_COMMANDS_AUTO_EXECUTION_OFF";
pub(crate) const CMD_AUTO: &str = "CASCADE_COMMANDS_AUTO_EXECUTION_AUTO";
pub(crate) const CMD_EAGER: &str = "CASCADE_COMMANDS_AUTO_EXECUTION_EAGER";
pub(crate) const CMD_PROCEED_IN_SANDBOX: &str = "CASCADE_COMMANDS_AUTO_EXECUTION_PROCEED_IN_SANDBOX";
pub(crate) const FILE_ASK: &str = "AGENT_SETTING_POLICY_ASK";
pub(crate) const FILE_ALLOW: &str = "AGENT_SETTING_POLICY_ALLOW";

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct AgyHubCatalogContext {
    #[serde(default)]
    pub(crate) has_global: bool,
    #[serde(default)]
    pub(crate) has_project: bool,
    #[serde(default)]
    pub(crate) inherited: bool,
    #[serde(default)]
    pub(crate) auto_execution_policy: Option<String>,
    #[serde(default)]
    pub(crate) file_access_policy: Option<String>,
}

#[derive(Debug, Clone, Default, Deserialize, Serialize, PartialEq, Eq)]
pub(crate) struct GlobalPermissionGrants {
    #[serde(default)]
    pub(crate) allow: Vec<String>,
    #[serde(default)]
    pub(crate) deny: Vec<String>,
    #[serde(default)]
    pub(crate) ask: Vec<String>,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct GrantMutationRequest {
    pub(crate) op: String,
    #[serde(default)]
    pub(crate) grants: GlobalPermissionGrants,
    #[serde(default)]
    pub(crate) action: Option<String>,
    #[serde(default)]
    pub(crate) pattern: Option<String>,
    #[serde(default)]
    pub(crate) raw_rule: Option<String>,
    #[serde(default)]
    pub(crate) decision: Option<String>,
}

pub(crate) fn shortcut_mapping() -> &'static [(&'static str, &'static str)] {
    &[
        ("inherit", "inherit"),
        ("manual", "manual"),
        ("smart", "smart"),
        ("wide", "full_access"),
        ("auto", "auto"),
    ]
}

fn preset_policies(preset: &str) -> Option<(Option<&'static str>, Option<&'static str>, bool)> {
    match preset {
        "inherit" => Some((None, None, true)),
        "manual" => Some((Some(CMD_OFF), Some(FILE_ASK), false)),
        // Native AGY smart command execution inside workspace boundary (AUTO + ASK).
        "smart" => Some((Some(CMD_AUTO), Some(FILE_ASK), false)),
        // Wide file access still requires manual command approval (OFF + ALLOW).
        "wide" => Some((Some(CMD_OFF), Some(FILE_ALLOW), false)),
        "auto" => Some((Some(CMD_EAGER), Some(FILE_ALLOW), false)),
        _ => None,
    }
}

pub(crate) fn build_preset_params(preset: &str) -> Result<Value, String> {
    let Some((auto_exec, file_access, inherit_global)) = preset_policies(preset) else {
        return Err(format!("Unknown AGY Hub permission preset: {preset}"));
    };
    Ok(json!({
        "preset": preset,
        "inheritGlobal": inherit_global,
        "autoExecutionPolicy": auto_exec,
        "nonWorkspaceFileAccessPolicy": file_access
    }))
}

pub(crate) fn mutate_grants(req: &GrantMutationRequest) -> Result<GlobalPermissionGrants, String> {
    let mut allow = req.grants.allow.clone();
    let mut deny = req.grants.deny.clone();
    let mut ask = req.grants.ask.clone();

    let remove_rule = |list: &mut Vec<String>, target: &str| {
        list.retain(|item| !item.eq_ignore_ascii_case(target));
    };

    match req.op.as_str() {
        "add" => {
            let clean_action = req.action.as_deref().unwrap_or("").trim().to_ascii_lowercase();
            let clean_pattern = req.pattern.as_deref().unwrap_or("").trim();
            if clean_action.is_empty() || clean_pattern.is_empty() {
                return Err("Permission grant action and pattern must not be blank".to_owned());
            }
            let rule = format!("{clean_action}({clean_pattern})");
            remove_rule(&mut allow, &rule);
            remove_rule(&mut deny, &rule);
            remove_rule(&mut ask, &rule);
            match req
                .decision
                .as_deref()
                .unwrap_or("ALLOW")
                .trim()
                .to_ascii_uppercase()
                .as_str()
            {
                "DENY" => deny.push(rule),
                "ASK" => ask.push(rule),
                _ => allow.push(rule),
            }
        }
        "remove" => {
            let rule = req.raw_rule.as_deref().unwrap_or("").trim();
            if rule.is_empty() {
                return Err("Permission grant rawRule must not be blank".to_owned());
            }
            remove_rule(&mut allow, rule);
            remove_rule(&mut deny, rule);
            remove_rule(&mut ask, rule);
        }
        "change" => {
            let rule = req.raw_rule.as_deref().unwrap_or("").trim();
            if rule.is_empty() {
                return Err("Permission grant rawRule must not be blank".to_owned());
            }
            remove_rule(&mut allow, rule);
            remove_rule(&mut deny, rule);
            remove_rule(&mut ask, rule);
            match req
                .decision
                .as_deref()
                .unwrap_or("")
                .trim()
                .to_ascii_uppercase()
                .as_str()
            {
                "ALLOW" => allow.push(rule.to_owned()),
                "DENY" => deny.push(rule.to_owned()),
                "ASK" => ask.push(rule.to_owned()),
                other => return Err(format!("Unknown AGY Hub grant decision: {other}")),
            }
        }
        other => return Err(format!("Unknown AGY Hub grant operation: {other}")),
    }

    Ok(GlobalPermissionGrants { allow, deny, ask })
}

pub(crate) fn resolve_catalog(
    ids: &[String],
    context: Option<&AgyHubCatalogContext>,
) -> (Vec<PermissionOption>, Vec<PermissionOption>, bool, bool) {
    if let Some(ctx) = context {
        if !ctx.has_global {
            return (Vec::new(), Vec::new(), false, false);
        }
        let command = ctx.auto_execution_policy.as_deref();
        let file_access = ctx.file_access_policy.as_deref();
        // Sandbox auto-execution is a native AGY Hub policy rather than a custom preset:
        // align it with smart (workspace file ask) or auto (full disk file allow).
        let normalized_command = match command {
            Some(CMD_PROCEED_IN_SANDBOX) => match file_access {
                Some(FILE_ALLOW) => Some(CMD_EAGER),
                _ => Some(CMD_AUTO),
            },
            other => other,
        };
        let inherited = ctx.has_project && ctx.inherited;

        let mut options = Vec::new();
        if ctx.has_project {
            options.push(PermissionOption {
                id: "inherit".to_owned(),
                kind: "inherit".to_owned(),
                selected: inherited,
                supported: true,
                approval_policy: Some("inherit".to_owned()),
                file_access_scope: Some("inherit".to_owned()),
                unadapted_reason: None,
            });
        }

        let presets = [
            ("manual", "manual", CMD_OFF, FILE_ASK, "ask", "workspace"),
            ("smart", "smart", CMD_AUTO, FILE_ASK, "smart", "workspace"),
            ("wide", "full_access", CMD_OFF, FILE_ALLOW, "ask", "full_disk"),
            ("auto", "auto", CMD_EAGER, FILE_ALLOW, "auto", "full_disk"),
        ];
        let mut matched_preset = false;
        for (id, kind, auto_pol, file_pol, approval_label, scope_label) in presets {
            let is_selected = !inherited && normalized_command == Some(auto_pol) && file_access == Some(file_pol);
            if is_selected {
                matched_preset = true;
            }
            options.push(PermissionOption {
                id: id.to_owned(),
                kind: kind.to_owned(),
                selected: is_selected,
                supported: true,
                approval_policy: Some(approval_label.to_owned()),
                file_access_scope: Some(scope_label.to_owned()),
                unadapted_reason: None,
            });
        }
        let custom_preset = !inherited && !matched_preset;
        return (options.clone(), options, custom_preset, inherited);
    }

    let shortcuts: Vec<PermissionOption> = shortcut_mapping()
        .iter()
        .filter(|(id, _)| ids.iter().any(|candidate| candidate.as_str() == *id))
        .map(|(id, kind)| {
            let (approval, scope) = match *id {
                "inherit" => ("inherit", "inherit"),
                "manual" => ("ask", "workspace"),
                "smart" => ("smart", "workspace"),
                "wide" => ("ask", "full_disk"),
                "auto" => ("auto", "full_disk"),
                _ => ("custom", "custom"),
            };
            PermissionOption {
                id: (*id).to_owned(),
                kind: (*kind).to_owned(),
                selected: false,
                supported: true,
                approval_policy: Some(approval.to_owned()),
                file_access_scope: Some(scope.to_owned()),
                unadapted_reason: None,
            }
        })
        .collect();
    (shortcuts.clone(), shortcuts, false, false)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn proceed_in_sandbox_maps_without_custom_preset() {
        let smart_ctx = AgyHubCatalogContext {
            has_global: true,
            has_project: false,
            inherited: false,
            auto_execution_policy: Some(CMD_PROCEED_IN_SANDBOX.to_owned()),
            file_access_policy: Some(FILE_ASK.to_owned()),
        };
        let (shortcuts, _, custom_preset, inherited) = resolve_catalog(&[], Some(&smart_ctx));
        assert!(!custom_preset);
        assert!(!inherited);
        assert!(shortcuts.iter().any(|o| o.id == "smart" && o.selected));

        let auto_ctx = AgyHubCatalogContext {
            has_global: true,
            has_project: false,
            inherited: false,
            auto_execution_policy: Some(CMD_PROCEED_IN_SANDBOX.to_owned()),
            file_access_policy: Some(FILE_ALLOW.to_owned()),
        };
        let (auto_shortcuts, _, auto_custom, _) = resolve_catalog(&[], Some(&auto_ctx));
        assert!(!auto_custom);
        assert!(auto_shortcuts.iter().any(|o| o.id == "auto" && o.selected));
    }
}
