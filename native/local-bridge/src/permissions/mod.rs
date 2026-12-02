//! Unified Rust CLI permission management entry point.
//!
//! Each CLI retains its native protocol adapter (`codex`, `opencode`, `claude`, `agy_hub`,
//! `acp`, `paseo`), while all permission presets, native protocol parameter mappings,
//! approval-vs-file-access separation, rule normalization, and quick-panel/settings
//! catalogs are served through this single Rust entry point.

pub(crate) mod acp;
pub(crate) mod agy_hub;
pub(crate) mod claude;
pub(crate) mod codex;
pub(crate) mod opencode;
pub(crate) mod paseo;

use axum::{Json, Router, routing::post};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct PermissionOption {
    pub(crate) id: String,
    pub(crate) kind: String,
    pub(crate) selected: bool,
    pub(crate) supported: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub(crate) approval_policy: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub(crate) file_access_scope: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub(crate) unadapted_reason: Option<String>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct CatalogRequest {
    pub(crate) source: String,
    #[serde(default)]
    pub(crate) ids: Vec<String>,
    #[serde(default)]
    pub(crate) current_mode: Option<String>,
    #[serde(default)]
    pub(crate) codex: Option<codex::CodexCatalogContext>,
    #[serde(default)]
    pub(crate) claude: Option<claude::ClaudeCatalogContext>,
    #[serde(default)]
    pub(crate) agy_hub: Option<agy_hub::AgyHubCatalogContext>,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct CatalogResponse {
    pub(crate) success: bool,
    pub(crate) source: String,
    pub(crate) shortcuts: Vec<PermissionOption>,
    pub(crate) options: Vec<PermissionOption>,
    pub(crate) custom_preset: bool,
    pub(crate) inherited: bool,
}

#[derive(Debug, Deserialize)]
#[serde(tag = "agent", rename_all = "kebab-case")]
pub(crate) enum ParamsRequest {
    Codex {
        mode: String,
        #[serde(default, rename = "forTurn")]
        for_turn: bool,
        #[serde(default)]
        model: Option<String>,
        #[serde(default)]
        effort: Option<String>,
        #[serde(default, rename = "planMode")]
        plan_mode: bool,
        #[serde(default, rename = "serviceTierForTurn")]
        service_tier_for_turn: Option<String>,
        #[serde(default, rename = "availableServiceTiers")]
        available_service_tiers: Vec<String>,
    },
    CodexEffective {
        #[serde(rename = "threadId")]
        thread_id: String,
        #[serde(default)]
        raw: Option<Value>,
        #[serde(default, rename = "fromSettings")]
        from_settings: bool,
    },
    Opencode {
        mode: String,
        #[serde(default = "default_opencode_agent", rename = "agentMode")]
        agent_mode: String,
    },
    OpencodeEffective {
        #[serde(default)]
        rules: Option<Value>,
        #[serde(default = "default_opencode_agent", rename = "agentMode")]
        agent_mode: String,
    },
    Claude {
        mode: String,
        #[serde(default, rename = "customProvider")]
        custom_provider: bool,
        #[serde(default, rename = "supportsAutoMode")]
        supports_auto_mode: bool,
    },
    AgyHubPreset {
        preset: String,
    },
    AgyHubGrants(agy_hub::GrantMutationRequest),
    AcpLaunch(acp::AcpLaunchRequest),
    Paseo {
        #[serde(rename = "providerId")]
        provider_id: String,
        #[serde(default, rename = "modeId")]
        mode_id: Option<String>,
        #[serde(default, rename = "availableModes")]
        available_modes: Vec<String>,
    },
}

fn default_opencode_agent() -> String {
    "build".to_owned()
}

pub(crate) fn routes<S>() -> Router<S>
where
    S: Clone + Send + Sync + 'static,
{
    Router::new()
        .route("/api/local/permissions/catalog", post(handle_catalog))
        .route("/api/local/permissions/shortcuts", post(handle_catalog))
        .route("/api/local/permissions/params", post(handle_params))
}

pub(crate) fn resolve_catalog(request: &CatalogRequest) -> CatalogResponse {
    let source = request.source.as_str();
    match source {
        "codex" | "codex-native" | "codex-legacy" => {
            let (resolved_source, shortcuts, options) =
                codex::resolve_catalog(source, &request.ids, request.codex.as_ref());
            CatalogResponse {
                success: true,
                source: resolved_source,
                shortcuts,
                options,
                custom_preset: false,
                inherited: false,
            }
        }
        "opencode" => {
            let (shortcuts, options) =
                opencode::resolve_catalog(&request.ids, request.current_mode.as_deref());
            CatalogResponse {
                success: true,
                source: "opencode".to_owned(),
                shortcuts,
                options,
                custom_preset: false,
                inherited: false,
            }
        }
        "claude" => {
            let (shortcuts, options) =
                claude::resolve_catalog(&request.ids, request.claude.as_ref());
            CatalogResponse {
                success: true,
                source: "claude".to_owned(),
                shortcuts,
                options,
                custom_preset: false,
                inherited: false,
            }
        }
        "agy-hub" => {
            let (shortcuts, options, custom_preset, inherited) =
                agy_hub::resolve_catalog(&request.ids, request.agy_hub.as_ref());
            CatalogResponse {
                success: true,
                source: "agy-hub".to_owned(),
                shortcuts,
                options,
                custom_preset,
                inherited,
            }
        }
        s if s.starts_with("acp:") => {
            let (shortcuts, options) =
                acp::resolve_catalog(s, &request.ids, request.current_mode.as_deref());
            CatalogResponse {
                success: true,
                source: s.to_owned(),
                shortcuts,
                options,
                custom_preset: false,
                inherited: false,
            }
        }
        s if s.starts_with("paseo:") => {
            let (shortcuts, options) =
                paseo::resolve_catalog(s, &request.ids, request.current_mode.as_deref());
            CatalogResponse {
                success: true,
                source: s.to_owned(),
                shortcuts,
                options,
                custom_preset: false,
                inherited: false,
            }
        }
        _ => CatalogResponse {
            success: true,
            source: request.source.clone(),
            shortcuts: Vec::new(),
            options: Vec::new(),
            custom_preset: false,
            inherited: false,
        },
    }
}

pub(crate) fn resolve_params(request: &ParamsRequest) -> Result<Value, String> {
    match request {
        ParamsRequest::Codex {
            mode,
            for_turn,
            model,
            effort,
            plan_mode,
            service_tier_for_turn,
            available_service_tiers,
        } => codex::build_params(
            mode,
            *for_turn,
            model.as_deref(),
            effort.as_deref(),
            *plan_mode,
            service_tier_for_turn.as_deref(),
            available_service_tiers,
        ),
        ParamsRequest::CodexEffective {
            thread_id,
            raw,
            from_settings,
        } => {
            let effective = codex::parse_effective(thread_id, raw.as_ref(), *from_settings);
            Ok(json!({ "effective": effective }))
        }
        ParamsRequest::Opencode { mode, agent_mode } => opencode::build_params(mode, agent_mode),
        ParamsRequest::OpencodeEffective { rules, agent_mode } => {
            let mode = rules.as_ref().and_then(Value::as_array).map(|rules| {
                if rules.is_empty() { return "default"; }
                ["ask", "auto"].into_iter().find(|mode| {
                    opencode::session_rules(mode, agent_mode).as_ref() == Some(rules)
                }).unwrap_or("custom")
            });
            Ok(json!({ "mode": mode }))
        }
        ParamsRequest::Claude {
            mode,
            custom_provider,
            supports_auto_mode,
        } => claude::build_params(mode, *custom_provider, *supports_auto_mode),
        ParamsRequest::AgyHubPreset { preset } => agy_hub::build_preset_params(preset),
        ParamsRequest::AgyHubGrants(grant_req) => {
            let grants = agy_hub::mutate_grants(grant_req)?;
            Ok(json!({ "grants": grants }))
        }
        ParamsRequest::AcpLaunch(launch_req) => Ok(acp::build_launch_params(launch_req)),
        ParamsRequest::Paseo {
            provider_id,
            mode_id,
            available_modes,
        } => paseo::validate_mode(provider_id, mode_id.as_deref(), available_modes),
    }
}

async fn handle_catalog(Json(request): Json<CatalogRequest>) -> Json<CatalogResponse> {
    Json(resolve_catalog(&request))
}

async fn handle_params(Json(request): Json<ParamsRequest>) -> Json<Value> {
    match resolve_params(&request) {
        Ok(data) => Json(json!({ "success": true, "data": data })),
        Err(error) => Json(json!({ "success": false, "error": error })),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn ids(values: &[&str]) -> Vec<String> {
        values.iter().map(|v| (*v).to_owned()).collect()
    }

    #[test]
    fn codex_builtin_profiles_are_exact_and_distinguish_approval() {
        let result = resolve_catalog(&CatalogRequest {
            source: "codex-native".to_owned(),
            ids: ids(&["custom", "workspace", ":workspace", ":danger-full-access", ":read-only"]),
            current_mode: None,
            codex: None,
            claude: None,
            agy_hub: None,
        });
        assert_eq!(
            result
                .shortcuts
                .iter()
                .map(|v| (v.id.as_str(), v.kind.as_str()))
                .collect::<Vec<_>>(),
            vec![
                (":read-only", "read_only"),
                (":workspace", "auto"),
                (":danger-full-access", "full_access"),
            ]
        );
        // Full-access native profile must still require on-request approval, not never-ask.
        let full_access = &result.shortcuts[2];
        assert_eq!(full_access.approval_policy.as_deref(), Some("on-request"));
        assert_eq!(full_access.file_access_scope.as_deref(), Some("full_disk"));

        let legacy = resolve_catalog(&CatalogRequest {
            source: "codex-legacy".to_owned(),
            ids: ids(&["full"]),
            current_mode: None,
            codex: None,
            claude: None,
            agy_hub: None,
        });
        assert_eq!(legacy.shortcuts[0].kind, "full_authority");
        assert_eq!(legacy.shortcuts[0].approval_policy.as_deref(), Some("never"));
    }

    #[test]
    fn codex_inherit_never_overrides_native_permissions() {
        for for_turn in [false, true] {
            let result = codex::build_params(
                "inherit", for_turn, Some("o3"), Some("high"), true, None, &[],
            ).unwrap();
            assert_eq!(result["params"], json!({}));
            if for_turn {
                assert_eq!(result["collaborationMode"]["mode"], "plan");
                assert_eq!(result["collaborationMode"]["settings"]["reasoning_effort"], "high");
            }
        }
    }

    #[test]
    fn codex_params_and_effective_parsing_match_protocol() {
        let native_turn = codex::build_params(
            "native::workspace",
            true,
            Some("o3"),
            Some("high"),
            true,
            Some("fast"),
            &ids(&["fast", "flex"]),
        )
        .unwrap();
        assert_eq!(native_turn["params"]["permissions"], ":workspace");
        assert_eq!(native_turn["params"]["approvalPolicy"], "on-request");
        assert!(native_turn["params"].get("sandboxPolicy").is_none());
        assert_eq!(native_turn["collaborationMode"]["mode"], "plan");
        assert_eq!(native_turn["collaborationMode"]["settings"]["model"], "o3");
        assert_eq!(native_turn["collaborationMode"]["settings"]["reasoning_effort"], "high");
        assert_eq!(native_turn["serviceTierForTurn"], "fast");

        let legacy_thread = codex::build_params("read-only", false, None, None, false, None, &[]).unwrap();
        assert_eq!(legacy_thread["params"]["approvalPolicy"], "on-request");
        assert_eq!(legacy_thread["params"]["sandbox"], "read-only");
        assert!(legacy_thread["collaborationMode"].is_null());

        let legacy_turn = codex::build_params("full", true, None, None, false, Some("unknown"), &ids(&["fast"])).unwrap();
        assert_eq!(legacy_turn["params"]["approvalPolicy"], "never");
        assert_eq!(legacy_turn["params"]["sandboxPolicy"]["type"], "dangerFullAccess");
        assert!(legacy_turn["serviceTierForTurn"].is_null());

        assert!(codex::build_params("bogus", false, None, None, false, None, &[]).is_err());

        let raw = json!({
            "activePermissionProfile": { "id": ":workspace", "extends": null },
            "approvalPolicy": "on-request",
            "sandbox": { "type": "workspaceWrite" }
        });
        let eff = codex::parse_effective("thread", Some(&raw), false).unwrap();
        assert_eq!(eff.profile_id.as_deref(), Some(":workspace"));
        assert_eq!(eff.approval_policy.as_deref(), Some("on-request"));
        assert_eq!(eff.sandbox_type.as_deref(), Some("workspaceWrite"));

        let granular = json!({
            "activePermissionProfile": null,
            "approvalPolicy": { "granular": {} },
            "sandboxPolicy": { "type": "readOnly" }
        });
        let eff_settings = codex::parse_effective("thread", Some(&granular), true).unwrap();
        assert_eq!(eff_settings.profile_id, None);
        assert_eq!(eff_settings.approval_policy.as_deref(), Some("granular"));
        assert_eq!(eff_settings.sandbox_type.as_deref(), Some("readOnly"));
        assert!(codex::parse_effective("thread", Some(&json!({})), false).is_none());
        assert!(codex::parse_effective("thread", None, true).is_none());
    }

    #[test]
    fn codex_legacy_fallback_respects_diagnostics_and_restrictions() {
        let mut restrictions = serde_json::Map::new();
        restrictions.insert(
            "allowedApprovalPolicies".to_owned(),
            json!("[\"on-request\"]"),
        );
        let ctx = codex::CodexCatalogContext {
            profiles: None,
            restrictions,
            diagnostics: vec!["permissionProfile/list: method not found (-32601)".to_owned()],
            current_mode: Some("auto".to_owned()),
            needs_review: false,
        };
        let (source, shortcuts, options) = codex::resolve_catalog("codex", &[], Some(&ctx));
        assert_eq!(source, "codex-legacy");
        assert_eq!(
            shortcuts.iter().map(|s| s.id.as_str()).collect::<Vec<_>>(),
            vec!["read-only", "auto"]
        );
        // Full mode is marked unsupported because approvalPolicy="never" is disallowed.
        let full_opt = options.iter().find(|o| o.id == "full").unwrap();
        assert!(!full_opt.supported);
    }

    #[test]
    fn opencode_rules_preserve_plan_edit_deny_and_app_dirs() {
        let auto_plan = opencode::session_rules("auto", "plan").unwrap();
        assert_eq!(auto_plan.len(), 2);
        assert_eq!(auto_plan[0]["action"], "*");
        assert_eq!(auto_plan[1]["action"], "edit");
        assert_eq!(auto_plan[1]["effect"], "deny");

        let ask_build = opencode::session_rules("ask", "build").unwrap();
        assert!(ask_build.iter().any(|r| r["action"] == "edit" && r["effect"] == "ask"));
        assert!(ask_build.iter().any(|r| r["resource"] == "*/.antigem/uploads/*"));
        assert!(ask_build.iter().any(|r| r["resource"] == "*/.antigem/memory/*"));

        let ask_plan = opencode::session_rules("ask", "plan").unwrap();
        assert!(!ask_plan.iter().any(|r| r["action"] == "edit"));
        assert!(opencode::session_rules("default", "build").is_none());
    }

    #[test]
    fn opencode_effective_mode_uses_session_rules_not_global_defaults() {
        for mode in ["ask", "auto", "default"] {
            let rules = opencode::session_rules(mode, "plan").unwrap_or_default();
            let actual = resolve_params(&ParamsRequest::OpencodeEffective {
                rules: Some(json!(rules)), agent_mode: "plan".to_owned(),
            }).unwrap();
            assert_eq!(actual["mode"], mode);
        }
        let unknown = resolve_params(&ParamsRequest::OpencodeEffective {
            rules: None, agent_mode: "build".to_owned(),
        }).unwrap();
        assert!(unknown["mode"].is_null());
        let custom = resolve_params(&ParamsRequest::OpencodeEffective {
            rules: Some(json!([{"action":"edit","resource":"*","effect":"deny"}])), agent_mode: "build".to_owned(),
        }).unwrap();
        assert_eq!(custom["mode"], "custom");
    }

    #[test]
    fn agy_hub_presets_separate_approval_from_file_access_and_mutate_grants() {
        let wide = agy_hub::build_preset_params("wide").unwrap();
        assert_eq!(wide["autoExecutionPolicy"], agy_hub::CMD_OFF);
        assert_eq!(wide["nonWorkspaceFileAccessPolicy"], agy_hub::FILE_ALLOW);
        assert_eq!(wide["inheritGlobal"], false);

        let ctx = agy_hub::AgyHubCatalogContext {
            has_global: true,
            has_project: true,
            inherited: false,
            auto_execution_policy: Some(agy_hub::CMD_EAGER.to_owned()),
            file_access_policy: Some(agy_hub::FILE_ASK.to_owned()),
        };
        let (shortcuts, _, custom_preset, inherited) = agy_hub::resolve_catalog(&[], Some(&ctx));
        assert_eq!(shortcuts.len(), 4);
        assert!(custom_preset);
        assert!(!inherited);

        let mutated = agy_hub::mutate_grants(&agy_hub::GrantMutationRequest {
            op: "add".to_owned(),
            grants: agy_hub::GlobalPermissionGrants {
                allow: vec!["shell(git status)".to_owned()],
                deny: vec![],
                ask: vec![],
            },
            action: Some("SHELL".to_owned()),
            pattern: Some("git status".to_owned()),
            raw_rule: None,
            decision: Some("DENY".to_owned()),
        })
        .unwrap();
        assert!(mutated.allow.is_empty());
        assert_eq!(mutated.deny, vec!["shell(git status)"]);
    }

    #[test]
    fn filters_unavailable_or_unadapted_modes_and_caps_catalog() {
        let claude_full = resolve_catalog(&CatalogRequest {
            source: "claude".to_owned(),
            ids: ids(&["default", "acceptEdits", "auto", "plan", "dontAsk", "bypassPermissions"]),
            current_mode: None,
            codex: None,
            claude: None,
            agy_hub: None,
        });
        assert_eq!(claude_full.shortcuts.len(), 4);

        let claude_no_auto = resolve_catalog(&CatalogRequest {
            source: "claude".to_owned(),
            ids: ids(&["default", "acceptEdits", "plan"]),
            current_mode: None,
            codex: None,
            claude: None,
            agy_hub: None,
        });
        assert_eq!(claude_no_auto.shortcuts.len(), 3);

        let acp_unknown = resolve_catalog(&CatalogRequest {
            source: "acp:agy".to_owned(),
            ids: ids(&["unexpected", "bypassPermissions"]),
            current_mode: None,
            codex: None,
            claude: None,
            agy_hub: None,
        });
        assert!(acp_unknown.shortcuts.is_empty());

        let paseo_custom = resolve_catalog(&CatalogRequest {
            source: "paseo:custom".to_owned(),
            ids: ids(&["full-access"]),
            current_mode: None,
            codex: None,
            claude: None,
            agy_hub: None,
        });
        assert!(paseo_custom.shortcuts.is_empty());
    }

    #[test]
    fn acp_launch_params_map_per_provider_flags() {
        let agy = acp::build_launch_params(&acp::AcpLaunchRequest {
            provider_id: "agy".to_owned(),
            apply_permission_mode: true,
            agy_full_access: true,
            opencode_mode: None,
            codex_mode: None,
        });
        assert_eq!(agy["extraArgs"], json!(["--dangerously-skip-permissions"]));

        let oc = acp::build_launch_params(&acp::AcpLaunchRequest {
            provider_id: "opencode".to_owned(),
            apply_permission_mode: true,
            agy_full_access: false,
            opencode_mode: Some("auto".to_owned()),
            codex_mode: None,
        });
        assert_eq!(oc["extraEnv"]["OPENCODE_PERMISSION"], "{\"*\":\"allow\"}");

        let codex = acp::build_launch_params(&acp::AcpLaunchRequest {
            provider_id: "codex".to_owned(),
            apply_permission_mode: true,
            agy_full_access: false,
            opencode_mode: None,
            codex_mode: Some("full".to_owned()),
        });
        assert_eq!(codex["restoreModeId"], "agent-full-access");
    }
}
