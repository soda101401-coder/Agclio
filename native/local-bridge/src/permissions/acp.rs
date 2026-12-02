//! ACP native launch/restore
//! permission overrides (AGY `--dangerously-skip-permissions`, OpenCode `OPENCODE_PERMISSION`,
//! Codex `agent-full-access`).

use serde::Deserialize;
use serde_json::{Map, Value, json};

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
