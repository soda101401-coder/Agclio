//! Paseo permission management: per-provider quick mode catalogs and mode validation.

use serde_json::{Value, json};

use super::PermissionOption;

pub(crate) fn shortcut_mapping(source: &str) -> &'static [(&'static str, &'static str)] {
    match source {
        "paseo:codex" => &[
            ("read-only", "read_only"),
            ("auto", "auto"),
            ("auto-review", "smart"),
            ("full-access", "full_access"),
        ],
        "paseo:claude" => &[
            ("default", "manual"),
            ("acceptEdits", "edit"),
            ("auto", "smart"),
            ("bypassPermissions", "full_authority"),
        ],
        "paseo:opencode" => &[
            ("build", "build"),
            ("plan", "plan"),
            ("full-access", "auto"),
        ],
        "paseo:agy" => &[("full-access", "full_access")],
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

pub(crate) fn validate_mode(
    provider_id: &str,
    mode_id: Option<&str>,
    available_modes: &[String],
) -> Result<Value, String> {
    let normalized = mode_id.map(str::trim).filter(|value| !value.is_empty());
    if let Some(mode) = normalized {
        if !available_modes.is_empty() && !available_modes.iter().any(|m| m == mode) {
            return Err(format!(
                "Paseo provider '{provider_id}' does not advertise mode '{mode}'"
            ));
        }
    }
    Ok(json!({
        "providerId": provider_id,
        "modeId": normalized
    }))
}
