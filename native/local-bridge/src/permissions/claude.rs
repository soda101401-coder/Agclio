//! Claude Code permission management: native permission modes, capability gating
//! (`supportsAutoMode`, custom provider restrictions), and live control/spawn payloads.

use serde::Deserialize;
use serde_json::{Value, json};

use super::PermissionOption;

pub(crate) const ALL_MODES: &[&str] = &[
    "default",
    "acceptEdits",
    "plan",
    "auto",
    "dontAsk",
];

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct ClaudeCatalogContext {
    #[serde(default)]
    pub(crate) current_mode: Option<String>,
    #[serde(default)]
    pub(crate) custom_provider: bool,
    #[serde(default)]
    pub(crate) supports_auto_mode: bool,
}

pub(crate) fn is_valid_mode(mode: &str) -> bool {
    ALL_MODES.contains(&mode) || mode == "bypassPermissions"
}

fn kind_for(mode: &str) -> &'static str {
    match mode {
        "default" => "manual",
        "acceptEdits" => "edit",
        "auto" => "smart",
        "plan" => "plan",
        "dontAsk" => "auto",
        "bypassPermissions" => "full_authority",
        _ => "custom",
    }
}

fn approval_for(mode: &str) -> &'static str {
    match mode {
        "default" => "ask",
        "acceptEdits" => "auto_edits",
        "auto" => "smart",
        "plan" => "read_only_plan",
        "dontAsk" => "deny_unapproved",
        "bypassPermissions" => "never",
        _ => "custom",
    }
}

fn file_scope_for(mode: &str) -> &'static str {
    match mode {
        "plan" => "read_only",
        "bypassPermissions" => "full_disk",
        _ => "workspace",
    }
}

pub(crate) fn shortcut_mapping() -> &'static [(&'static str, &'static str)] {
    &[
        ("default", "manual"),
        ("acceptEdits", "edit"),
        ("auto", "smart"),
        ("plan", "plan"),
    ]
}

pub(crate) fn build_params(
    mode: &str,
    custom_provider: bool,
    supports_auto_mode: bool,
) -> Result<Value, String> {
    if !is_valid_mode(mode) {
        return Err(format!("Unknown Claude permission mode: {mode}"));
    }
    if mode == "auto" && (custom_provider || !supports_auto_mode) {
        return Err("Current Claude model/provider does not support auto permission mode".to_owned());
    }
    Ok(json!({
        "mode": mode,
        "kind": kind_for(mode),
        "approvalPolicy": approval_for(mode),
        "fileAccessScope": file_scope_for(mode),
        "controlRequest": {
            "subtype": "set_permission_mode",
            "mode": mode
        },
        "spawnConfig": {
            "permission_mode": mode
        }
    }))
}

pub(crate) fn resolve_catalog(
    ids: &[String],
    context: Option<&ClaudeCatalogContext>,
) -> (Vec<PermissionOption>, Vec<PermissionOption>) {
    let current_mode = context.and_then(|ctx| ctx.current_mode.as_deref());
    let can_auto = context
        .map(|ctx| !ctx.custom_provider && ctx.supports_auto_mode)
        .unwrap_or_else(|| ids.iter().any(|id| id == "auto"));

    let options: Vec<PermissionOption> = ALL_MODES
        .iter()
        .map(|mode| {
            let supported = if *mode == "auto" {
                can_auto
            } else {
                ids.is_empty() || ids.iter().any(|id| id.as_str() == *mode)
            };
            PermissionOption {
                id: (*mode).to_owned(),
                kind: kind_for(mode).to_owned(),
                selected: current_mode == Some(*mode),
                supported,
                approval_policy: Some(approval_for(mode).to_owned()),
                file_access_scope: Some(file_scope_for(mode).to_owned()),
                unadapted_reason: if supported {
                    None
                } else if *mode == "auto" {
                    Some("requires_native_auto_mode_support".to_owned())
                } else {
                    Some("unavailable".to_owned())
                },
            }
        })
        .collect();

    let shortcuts: Vec<PermissionOption> = shortcut_mapping()
        .iter()
        .filter(|(id, _)| ids.is_empty() || ids.iter().any(|candidate| candidate.as_str() == *id))
        .filter_map(|(id, _)| {
            options
                .iter()
                .find(|opt| opt.supported && opt.id == *id)
                .cloned()
        })
        .collect();

    (shortcuts, options)
}
