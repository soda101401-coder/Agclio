//! Codex permission management: native named profiles, legacy approval/sandbox mapping,
//! restriction filtering, and server-confirmed effective permission parsing.
//!
//! Access scope and approval policy are tracked separately: a named full-access profile
//! (`:danger-full-access`) does NOT imply never-ask (`approvalPolicy = "never"`).

use serde::{Deserialize, Serialize};
use serde_json::{Map, Value, json};

use super::PermissionOption;

pub(crate) const NATIVE_PREFIX: &str = "native:";

pub(crate) const LEGACY_MODES: &[&str] = &["read-only", "ask", "auto", "full"];

#[derive(Debug, Clone, Deserialize)]
pub(crate) struct NativeProfileInput {
    pub(crate) id: String,
    #[serde(default)]
    pub(crate) description: Option<String>,
    pub(crate) allowed: bool,
}

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct CodexCatalogContext {
    #[serde(default)]
    pub(crate) profiles: Option<Vec<NativeProfileInput>>,
    #[serde(default)]
    pub(crate) restrictions: Map<String, Value>,
    #[serde(default)]
    pub(crate) diagnostics: Vec<String>,
    #[serde(default)]
    pub(crate) current_mode: Option<String>,
    #[serde(default)]
    pub(crate) needs_review: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct CodexEffectivePermission {
    pub(crate) thread_id: String,
    pub(crate) profile_id: Option<String>,
    pub(crate) approval_policy: Option<String>,
    pub(crate) sandbox_type: Option<String>,
}

pub(crate) fn native_profile_id(mode: &str) -> Option<&str> {
    mode.strip_prefix(NATIVE_PREFIX)
        .filter(|id| !id.trim().is_empty())
}

pub(crate) fn is_valid_mode(mode: &str) -> bool {
    LEGACY_MODES.contains(&mode) || native_profile_id(mode).is_some()
}

pub(crate) fn approval_policy(mode: &str) -> &'static str {
    match mode {
        "ask" => "untrusted",
        "full" => "never",
        _ => "on-request",
    }
}

pub(crate) fn sandbox_mode(mode: &str) -> &'static str {
    match mode {
        "read-only" => "read-only",
        "full" => "danger-full-access",
        _ => "workspace-write",
    }
}

pub(crate) fn sandbox_policy(mode: &str) -> Value {
    match mode {
        "read-only" => json!({ "type": "readOnly", "networkAccess": false }),
        "full" => json!({ "type": "dangerFullAccess" }),
        _ => json!({
            "type": "workspaceWrite",
            "writableRoots": [],
            "networkAccess": false,
            "excludeTmpdirEnvVar": false,
            "excludeSlashTmp": false
        }),
    }
}

/// Build Codex `collaborationMode` payload for `turn/start` (plan or default work mode).
pub(crate) fn build_collaboration_mode(
    model: Option<&str>,
    effort: Option<&str>,
    plan_mode: bool,
) -> Value {
    let Some(model) = model.map(str::trim).filter(|value| !value.is_empty()) else {
        return Value::Null;
    };
    let reasoning_effort = effort
        .map(str::trim)
        .filter(|value| !value.is_empty())
        .map(|value| json!(value))
        .unwrap_or(Value::Null);
    json!({
        "mode": if plan_mode { "plan" } else { "default" },
        "settings": {
            "model": model,
            "reasoning_effort": reasoning_effort,
            "developer_instructions": Value::Null
        }
    })
}

/// Validate optional per-turn service tier override against server-advertised tiers for the model.
pub(crate) fn resolve_service_tier(
    requested: Option<&str>,
    available: &[String],
) -> Option<String> {
    let tier = requested.map(str::trim).filter(|value| !value.is_empty())?;
    if tier == "default" || available.iter().any(|candidate| candidate == tier) {
        Some(tier.to_owned())
    } else {
        None
    }
}

/// Build the exact Codex `thread/start` (`for_turn = false`) or `turn/start` (`for_turn = true`)
/// permission parameters (plus `collaborationMode` and validated `serviceTierForTurn` when `for_turn = true`).
/// Named profiles and legacy sandbox overrides are mutually exclusive in the official protocol.
pub(crate) fn build_params(
    mode: &str,
    for_turn: bool,
    model: Option<&str>,
    effort: Option<&str>,
    plan_mode: bool,
    service_tier: Option<&str>,
    available_service_tiers: &[String],
) -> Result<Value, String> {
    if mode != "inherit" && !is_valid_mode(mode) {
        return Err(format!("Unknown Codex permission mode: {mode}"));
    }
    let collaboration_mode = if for_turn {
        build_collaboration_mode(model, effort, plan_mode)
    } else {
        Value::Null
    };
    let resolved_tier = if for_turn {
        resolve_service_tier(service_tier, available_service_tiers)
    } else {
        None
    };
    if mode == "inherit" {
        return Ok(json!({
            "params": {},
            "collaborationMode": collaboration_mode,
            "serviceTierForTurn": resolved_tier
        }));
    }
    if let Some(profile) = native_profile_id(mode) {
        return Ok(json!({
            "params": {
                "permissions": profile,
                // Never inherit a prior full-access never-ask override when selecting a named profile.
                "approvalPolicy": "on-request"
            },
            "collaborationMode": collaboration_mode,
            "serviceTierForTurn": resolved_tier,
            "profileId": profile,
            "approvalPolicy": "on-request",
            "sandboxMode": Value::Null,
            "fileAccessScope": native_profile_file_scope(profile)
        }));
    }
    let approval = approval_policy(mode);
    let sandbox = sandbox_mode(mode);
    let mut params = Map::new();
    params.insert("approvalPolicy".to_owned(), json!(approval));
    if for_turn {
        params.insert("sandboxPolicy".to_owned(), sandbox_policy(mode));
    } else {
        params.insert("sandbox".to_owned(), json!(sandbox));
    }
    Ok(json!({
        "params": params,
        "collaborationMode": collaboration_mode,
        "serviceTierForTurn": resolved_tier,
        "profileId": Value::Null,
        "approvalPolicy": approval,
        "sandboxMode": sandbox,
        "fileAccessScope": legacy_file_scope(mode)
    }))
}

/// Parse server-reported effective permissions from `thread/start`, `thread/read`, or `settings`.
/// Never infers missing fields from client preferences.
pub(crate) fn parse_effective(
    thread_id: &str,
    raw: Option<&Value>,
    from_settings: bool,
) -> Option<CodexEffectivePermission> {
    if thread_id.trim().is_empty() {
        return None;
    }
    let obj = raw?.as_object()?;
    let profile_id = obj
        .get("activePermissionProfile")
        .and_then(Value::as_object)
        .and_then(|profile| profile.get("id"))
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|value| !value.is_empty())
        .map(ToOwned::to_owned);
    let approval_policy = obj
        .get("approvalPolicy")
        .and_then(|value| match value {
            Value::String(s) if !s.trim().is_empty() => Some(s.trim().to_owned()),
            Value::Object(_) => Some("granular".to_owned()),
            _ => None,
        });
    let sandbox_key = if from_settings { "sandboxPolicy" } else { "sandbox" };
    let sandbox_type = obj
        .get(sandbox_key)
        .and_then(Value::as_object)
        .and_then(|sandbox| sandbox.get("type"))
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|value| !value.is_empty())
        .map(ToOwned::to_owned);
    if profile_id.is_none() && approval_policy.is_none() && sandbox_type.is_none() {
        return None;
    }
    Some(CodexEffectivePermission {
        thread_id: thread_id.to_owned(),
        profile_id,
        approval_policy,
        sandbox_type,
    })
}

fn native_profile_kind(id: &str) -> Option<&'static str> {
    match id {
        ":read-only" => Some("read_only"),
        ":workspace" => Some("auto"),
        ":danger-full-access" => Some("full_access"),
        _ => None,
    }
}

fn native_profile_file_scope(id: &str) -> &'static str {
    match id {
        ":read-only" => "read_only",
        ":workspace" => "workspace",
        ":danger-full-access" => "full_disk",
        _ => "custom",
    }
}

fn legacy_kind(mode: &str) -> Option<&'static str> {
    match mode {
        "read-only" => Some("read_only"),
        "ask" => Some("manual"),
        "auto" => Some("auto"),
        "full" => Some("full_authority"),
        _ => None,
    }
}

fn legacy_file_scope(mode: &str) -> &'static str {
    match mode {
        "read-only" => "read_only",
        "full" => "full_disk",
        _ => "workspace",
    }
}

fn supports_legacy_fallback(diagnostics: &[String]) -> bool {
    diagnostics.iter().any(|diag| {
        if !diag.starts_with("permissionProfile/list:") {
            return false;
        }
        let lower = diag.to_ascii_lowercase();
        lower.contains("method not found")
            || lower.contains("unknown method")
            || lower.contains("unsupported")
            || lower.contains("-32601")
    })
}

fn restriction_allows(restrictions: &Map<String, Value>, key: &str, value: &str) -> bool {
    let Some(entry) = restrictions.get(key) else {
        return true;
    };
    match entry {
        Value::Array(items) => items.iter().any(|item| item.as_str() == Some(value)),
        Value::String(raw) => raw.contains(&format!("\"{value}\"")),
        Value::Null => true,
        _ => true,
    }
}

pub(crate) fn shortcut_mapping(source: &str) -> &'static [(&'static str, &'static str)] {
    match source {
        "codex-native" => &[
            (":read-only", "read_only"),
            (":workspace", "auto"),
            (":danger-full-access", "full_access"),
        ],
        "codex-legacy" => &[
            ("read-only", "read_only"),
            ("ask", "manual"),
            ("auto", "auto"),
            ("full", "full_authority"),
        ],
        _ => &[],
    }
}

/// Resolve full Codex permission catalog (both quick shortcuts and full settings options)
/// from already-negotiated native policy data without probing the CLI.
pub(crate) fn resolve_catalog(
    source: &str,
    ids: &[String],
    context: Option<&CodexCatalogContext>,
) -> (String, Vec<PermissionOption>, Vec<PermissionOption>) {
    if let Some(ctx) = context {
        let current_mode = ctx.current_mode.as_deref().unwrap_or("");
        let selected_native = native_profile_id(current_mode);
        if let Some(profiles) = &ctx.profiles {
            let options: Vec<PermissionOption> = profiles
                .iter()
                .map(|profile| PermissionOption {
                    id: profile.id.clone(),
                    kind: native_profile_kind(&profile.id).unwrap_or("custom").to_owned(),
                    selected: selected_native == Some(profile.id.as_str()) && !ctx.needs_review,
                    supported: profile.allowed,
                    approval_policy: Some("on-request".to_owned()),
                    file_access_scope: Some(native_profile_file_scope(&profile.id).to_owned()),
                    unadapted_reason: if profile.allowed {
                        None
                    } else {
                        Some("restricted_by_policy".to_owned())
                    },
                })
                .collect();
            let shortcuts: Vec<PermissionOption> = shortcut_mapping("codex-native")
                .iter()
                .filter_map(|(id, _)| {
                    options
                        .iter()
                        .find(|opt| opt.supported && opt.id == *id)
                        .cloned()
                })
                .collect();
            return ("codex-native".to_owned(), shortcuts, options);
        }
        if supports_legacy_fallback(&ctx.diagnostics) {
            let mut candidates: Vec<&str> = vec!["read-only", "auto", "full"];
            if current_mode == "ask" {
                candidates.insert(1, "ask");
            }
            let options: Vec<PermissionOption> = LEGACY_MODES
                .iter()
                .map(|mode| {
                    let allowed = restriction_allows(
                        &ctx.restrictions,
                        "allowedApprovalPolicies",
                        approval_policy(mode),
                    ) && restriction_allows(
                        &ctx.restrictions,
                        "allowedSandboxModes",
                        sandbox_mode(mode),
                    );
                    PermissionOption {
                        id: (*mode).to_owned(),
                        kind: legacy_kind(mode).unwrap_or("custom").to_owned(),
                        selected: current_mode == *mode,
                        supported: allowed,
                        approval_policy: Some(approval_policy(mode).to_owned()),
                        file_access_scope: Some(legacy_file_scope(mode).to_owned()),
                        unadapted_reason: if allowed {
                            None
                        } else {
                            Some("restricted_by_policy".to_owned())
                        },
                    }
                })
                .collect();
            let shortcuts: Vec<PermissionOption> = shortcut_mapping("codex-legacy")
                .iter()
                .filter(|(id, _)| candidates.contains(id))
                .filter_map(|(id, _)| {
                    options
                        .iter()
                        .find(|opt| opt.supported && opt.id == *id)
                        .cloned()
                })
                .collect();
            return ("codex-legacy".to_owned(), shortcuts, options);
        }
        return ("codex-legacy".to_owned(), Vec::new(), Vec::new());
    }

    // Fallback when caller only supplied source + selectable IDs.
    let shortcuts: Vec<PermissionOption> = shortcut_mapping(source)
        .iter()
        .filter(|(id, _)| ids.iter().any(|candidate| candidate.as_str() == *id))
        .map(|(id, kind)| {
            let (approval, scope) = if source == "codex-native" {
                ("on-request", native_profile_file_scope(id))
            } else {
                (approval_policy(id), legacy_file_scope(id))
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
    (source.to_owned(), shortcuts.clone(), shortcuts)
}
