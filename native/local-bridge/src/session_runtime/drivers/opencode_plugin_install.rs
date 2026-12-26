//! The real OpenCode installer is a native CLI action. Rust owns admission,
//! exact workspace/generation, package identity and native inventory receipt.
use super::{append_directory_query, ensure_ok, OpenCodeDriver};
use crate::session_runtime::{
    driver::{DriverContext, DriverError},
    host_requests::HostRequest,
    types::ProviderId,
};
use reqwest::Method;
use serde_json::{json, Value};
use std::{sync::OnceLock, time::Duration};

fn package_spec(spec: &str) -> bool {
    static PATTERN: OnceLock<regex::Regex> = OnceLock::new();
    spec.len() <= 214
        && PATTERN
            .get_or_init(|| {
                regex::Regex::new(
                    r"^(@[a-z0-9~-][a-z0-9._~-]*/)?[a-z0-9~][a-z0-9._~-]*(@[A-Za-z0-9._^~-]+)?$",
                )
                .unwrap()
            })
            .is_match(spec)
}
fn package_name(spec: &str) -> &str {
    spec.rsplit_once('@')
        .filter(|(name, _)| !name.is_empty())
        .map(|(name, _)| name)
        .unwrap_or(spec)
}
fn exact_version(spec: &str) -> Option<&str> {
    let (name, v) = spec.rsplit_once('@')?;
    if name.is_empty() {
        return None;
    }
    static VERSION: OnceLock<regex::Regex> = OnceLock::new();
    VERSION
        .get_or_init(|| regex::Regex::new(r"^[0-9]+\.[0-9]+\.[0-9]+(?:-[A-Za-z0-9.-]+)?$").unwrap())
        .is_match(v)
        .then_some(v)
}
fn inventory<'a>(body: &'a Value, directory: &str) -> Result<&'a Vec<Value>, DriverError> {
    if body["location"]["directory"].as_str() != Some(directory) {
        return Err(DriverError::conflict(
            "OpenCode plugin inventory workspace changed",
        ));
    }
    body["data"]
        .as_array()
        .filter(|v| v.len() <= 512)
        .ok_or_else(|| DriverError::internal("Invalid native OpenCode plugin inventory"))
}
fn confirmed(entries: &[Value], spec: &str) -> bool {
    entries.iter().any(|entry| {
        let source = &entry["source"];
        source["type"] == "package"
            && source["target"]
                .as_str()
                .is_some_and(|target| package_name(target) == package_name(spec))
            && exact_version(spec).is_none_or(|v| source["version"].as_str() == Some(v))
            && entry["state"]["status"]
                .as_str()
                .is_some_and(|s| !matches!(s, "failed" | "error"))
            && entry["state"]["error"].as_str().is_none_or(str::is_empty)
    })
}

impl OpenCodeDriver {
    pub(super) async fn install_plugin(
        &self,
        ctx: &DriverContext,
        directory: &str,
        spec: &str,
    ) -> Result<Value, DriverError> {
        if !package_spec(spec)
            || !directory.starts_with('/')
            || directory == "/"
            || directory.len() > 4096
            || directory.chars().any(char::is_control)
            || directory.split('/').any(|p| p == "." || p == "..")
        {
            return Err(DriverError::bad_request(
                "Invalid OpenCode plugin package or workspace",
            ));
        }
        let runtime = ctx
            .runtime_selection()
            .ok_or_else(|| DriverError::bad_request("OpenCode plugin runtime required"))?
            .to_owned();
        if !self.proxy.manages_instances() {
            return Err(DriverError::not_implemented(
                "Local native OpenCode installer requires a managed runtime",
            ));
        }
        let _gate = self.plugin_install_gate.lock().await;
        let pinned = self.resolved_context_with_host(ctx, None).await?;
        let generation = pinned
            .opencode_generation
            .as_deref()
            .ok_or_else(|| DriverError::unavailable("OpenCode plugin generation unavailable"))?
            .to_owned();
        if self.proxy.profile_for_generation(&generation).as_deref() != Some(ctx.profile.as_str()) {
            return Err(DriverError::conflict(
                "Native OpenCode server belongs to another or unconfirmed profile",
            ));
        }
        let (base, auth, http) = self.upstream(&pinned, None)?;
        let url = append_directory_query(&format!("{base}/plugin"), Some(directory));
        let (code, before) = Self::request_json(
            &http,
            Method::GET,
            url.clone(),
            &auth,
            None,
            Duration::from_secs(15),
        )
        .await?;
        ensure_ok(code, &before, "native plugin inventory")?;
        inventory(&before, directory)?;
        let receipt = ctx
            .request_host(HostRequest {
                provider: ProviderId::Opencode,
                profile: ctx.profile.clone(),
                runtime_id: Some(runtime.clone()),
                conversation_id: None,
                kind: "nativeOpenCodePluginInstall".into(),
                intent: json!({"directory":directory,"package":spec,"generation":generation}),
            })
            .await?;
        if receipt["runtimeId"].as_str() != Some(runtime.as_str())
            || receipt["generation"].as_str() != Some(generation.as_str())
            || receipt["profile"].as_str() != Some(ctx.profile.as_str())
            || receipt["directory"].as_str() != Some(directory)
        {
            return Err(DriverError::conflict(
                "Native OpenCode plugin installation owner changed",
            ));
        }
        if receipt["exitCode"].as_i64() != Some(0) {
            return Err(DriverError::internal(
                "Native OpenCode plugin installer failed",
            ));
        }
        // Only the existing native server can attest the plugin. CLI exit
        // zero is not an invented installed row and never triggers a restart.
        for delay in [0, 250, 750, 1500] {
            if delay != 0 {
                tokio::time::sleep(Duration::from_millis(delay)).await;
            }
            self.resolved_context(ctx, None)?;
            if self.proxy.profile_for_generation(&generation).as_deref()
                != Some(ctx.profile.as_str())
            {
                return Err(DriverError::conflict(
                    "Native OpenCode plugin profile changed",
                ));
            }
            match Self::request_json(
                &http,
                Method::GET,
                url.clone(),
                &auth,
                None,
                Duration::from_secs(15),
            )
            .await
            {
                Ok((code, body)) if code.is_success() => {
                    if confirmed(inventory(&body, directory)?, spec) {
                        return Ok(
                            json!({"inventory":body,"runtimeId":runtime,"generation":generation,"profile":ctx.profile}),
                        );
                    }
                }
                _ => {}
            }
        }
        Err(DriverError::conflict("Native installer exited successfully, but the OpenCode plugin inventory is unconfirmed; refresh before retrying"))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn verifies_native_package_and_explicit_version_without_inventing_inventory() {
        assert!(package_spec("@tavily/opencode-plugin@1.2.3"));
        assert!(!package_spec("pkg --global"));
        assert!(!package_spec("--global"));
        assert!(!package_spec("https://example.org/plugin"));
        let body = json!({"location":{"directory":"/work"},"data":[{"source":{"type":"package","target":"@tavily/opencode-plugin","version":"1.2.3"},"state":{"status":"loaded"}}]});
        let entries = inventory(&body, "/work").unwrap();
        assert!(confirmed(entries, "@tavily/opencode-plugin@1.2.3"));
        assert!(confirmed(entries, "@tavily/opencode-plugin@^1.2"));
        assert!(!confirmed(entries, "@tavily/opencode-plugin@2.0.0"));
        assert!(!confirmed(entries, "another-plugin"));
        assert!(inventory(&body, "/different").is_err());
        let failed =
            json!([{"source":{"type":"package","target":"pkg"},"state":{"status":"failed"}}]);
        assert!(!confirmed(failed.as_array().unwrap(), "pkg"));
    }
}
