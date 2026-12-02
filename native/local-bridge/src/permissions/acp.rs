//! ACP permission management: per-provider quick mode catalogs and launch/restore
//! permission overrides (AGY `--dangerously-skip-permissions`, OpenCode `OPENCODE_PERMISSION`,
//! Codex `agent-full-access`).

use serde::Deserialize;
use serde_json::{Map, Value, json};

use super::PermissionOption;

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct AcpLaunchRequest {
    pub(crate) provider_id: String,
    #[serde(default)]
    pub(crate) apply_permission_mode: bool,
    #[serde(default)]
    pub(crate) agy_full_access: bool,
    #[serde(default)]
    pub(crate) opencode_mode: Option<String>,
    #[serde(default)]
    pub(crate) codex_mode: Option<String>,
}

pub(crate) fn shortcut_mapping(source: &str) -> &'static [(&'static str, &'static str)] {
    match source {
        "acp:agy" => &[
            ("agy-auto-approve", "auto"),
            ("agy-ask", "manual"),
            ("default", "manual"),
            ("accept-edits", "edit"),
            ("auto", "smart"),
            ("plan", "plan"),
        ],
        "acp:claude" => &[
            ("default", "manual"),
            ("acceptEdits", "edit"),
            ("auto", "smart"),
            ("plan", "plan"),
        ],
        "acp:codex" => &[("agent-full-access", "full_access")],
        _ => &[],
    }
}

pub(crate) fn resolve_catalog(
    source: &str,
    ids: &[String],
    current_mode: Option<&str>,
) -> (Vec<PermissionOption>, Vec<PermissionOption>) {
    let shortcuts: Vec<PermissionOption> = shortcut_mapping(source)
        .iter()
        .filter(|(id, _)| ids.iter().any(|candidate| candidate.as_str() == *id))
        .map(|(id, kind)| PermissionOption {
            id: (*id).to_owned(),
            kind: (*kind).to_owned(),
            selected: current_mode == Some(*id),
            supported: true,
            approval_policy: None,
            file_access_scope: None,
            unadapted_reason: None,
        })
        .collect();
    let options: Vec<PermissionOption> = ids
        .iter()
        .map(|id| {
            let kind = shortcut_mapping(source)
                .iter()
                .find(|(mapped_id, _)| *mapped_id == id.as_str())
                .map(|(_, kind)| (*kind).to_owned())
                .unwrap_or_else(|| "custom".to_owned());
            PermissionOption {
                id: id.clone(),
                kind,
                selected: current_mode == Some(id.as_str()),
                supported: true,
                approval_policy: None,
                file_access_scope: None,
                unadapted_reason: None,
            }
        })
        .collect();
    (shortcuts, options)
}

/// Compute ACP launch permission flags/env and session restore mode from Rust.
pub(crate) fn build_launch_params(req: &AcpLaunchRequest) -> Value {
    let mut extra_args: Vec<&'static str> = Vec::new();
    let mut extra_env: Map<String, Value> = Map::new();
    let mut restore_mode_id: Option<&'static str> = None;

    if req.apply_permission_mode {
        match req.provider_id.as_str() {
            "agy" if req.agy_full_access => {
                extra_args.push("--dangerously-skip-permissions");
            }
            "opencode" if req.opencode_mode.as_deref() == Some("auto") => {
                extra_env.insert(
                    "OPENCODE_PERMISSION".to_owned(),
                    json!("{\"*\":\"allow\"}"),
                );
            }
            "codex" if req.codex_mode.as_deref() == Some("full") => {
                restore_mode_id = Some("agent-full-access");
            }
            _ => {}
        }
    }

    json!({
        "providerId": req.provider_id,
        "extraArgs": extra_args,
        "extraEnv": extra_env,
        "restoreModeId": restore_mode_id
    })
}
