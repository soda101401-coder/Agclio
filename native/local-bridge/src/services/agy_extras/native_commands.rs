//! AGY native plugin and MCP CLI management. The platform executes one
//! bounded argv against its installed AGY executable; Rust owns every
//! provider operation, policy check and native inventory confirmation.
use super::{
    is_valid_plugin_identifier, reply_err, reply_msg, resolve_profile, AgyNativePluginDto,
    NativeExtensionsState,
};
use crate::session_runtime::{
    err_response,
    host_requests::{HostRequest, HostRequests},
    types::ProviderId,
};
use axum::{
    http::{HeaderMap, StatusCode},
    response::Response,
};
use serde_json::{json, Value};
use std::{
    collections::{BTreeMap, HashSet},
    sync::OnceLock,
};

const MAX_OUTPUT: usize = 512 * 1024;
fn conflict(message: &str) -> Response {
    reply_msg(StatusCode::CONFLICT, message)
}
fn failed(message: &str) -> Response {
    reply_msg(StatusCode::BAD_GATEWAY, message)
}
fn blocked(p: &AgyNativePluginDto) -> bool {
    p.disabled_by_admin || p.kill_switched
}
fn flag(value: &Value, key: &str) -> Option<bool> {
    value[key].as_bool().or_else(|| match value[key].as_str() {
        Some("true") => Some(true),
        Some("false") => Some(false),
        _ => None,
    })
}
fn qualified(raw: &str) -> Option<(&str, Option<&str>)> {
    let raw = raw.trim();
    let (name, source) = raw
        .split_once('@')
        .map(|(n, m)| (n, Some(m)))
        .unwrap_or((raw, None));
    (is_valid_plugin_identifier(name) && source.is_none_or(is_valid_plugin_identifier))
        .then_some((name, source))
}
fn strip_ansi(raw: &str) -> std::borrow::Cow<'_, str> {
    static ANSI: OnceLock<regex::Regex> = OnceLock::new();
    ANSI.get_or_init(|| regex::Regex::new(r"\x1b\[[0-?]*[ -/]*[@-~]").unwrap())
        .replace_all(raw, "")
}
pub(super) fn parse_plugins(raw: &str) -> Result<Vec<AgyNativePluginDto>, String> {
    if raw.len() > MAX_OUTPUT {
        return Err("AGY plugin inventory exceeds capture limit".into());
    }
    let clean = strip_ansi(raw);
    let clean = clean.trim_start_matches('\u{feff}').trim();
    let parse = |input: &str| serde_json::from_str::<Vec<Value>>(input).ok();
    let items = parse(clean)
        .or_else(|| {
            let end = clean.rfind(']')?;
            clean[..end]
                .match_indices('[')
                .take(256)
                .find_map(|(start, _)| parse(&clean[start..=end]))
        })
        .ok_or("AGY did not report a native plugin JSON array")?;
    let mut result: Vec<AgyNativePluginDto> = Vec::new();
    for item in items {
        if !item.is_object() {
            return Err("Invalid AGY plugin record".into());
        }
        let (name, market) = item["name"]
            .as_str()
            .and_then(qualified)
            .ok_or("Invalid AGY plugin identifier")?;
        let source = item["source"]
            .as_str()
            .or_else(|| item["marketplace"].as_str())
            .or(market)
            .map(str::to_owned);
        let mut components = BTreeMap::new();
        for kind in ["skills", "agents", "rules", "mcpServers", "hooks"] {
            if let Some(raw) = item.get(kind) {
                let names = raw
                    .as_array()
                    .ok_or("Invalid AGY plugin component list")?
                    .iter()
                    .map(|v| {
                        v.as_str()
                            .map(str::to_owned)
                            .ok_or("Invalid AGY plugin component")
                    })
                    .collect::<Result<Vec<_>, _>>()?;
                components.insert(kind.to_owned(), names);
            }
        }
        let status = item["status"].as_str().unwrap_or("").to_ascii_lowercase();
        let admin = [
            "disabledByAdmin",
            "disabled_by_admin",
            "adminBlocked",
            "admin_blocked",
            "forceDisabled",
            "force_disabled",
        ]
        .iter()
        .any(|key| flag(&item, key) == Some(true))
            || matches!(
                status.as_str(),
                "disabled_by_admin" | "admin_blocked" | "blocked_by_admin"
            );
        let killed = ["killSwitched", "kill_switched", "killSwitch", "kill_switch"]
            .iter()
            .any(|key| flag(&item, key) == Some(true))
            || matches!(
                status.as_str(),
                "kill_switched" | "killswitched" | "kill_switch"
            );
        let text = |name: &str| item[name].as_str().map(str::to_owned);
        let candidate = AgyNativePluginDto {
            name: name.to_owned(),
            source,
            version: text("version"),
            path: text("path"),
            components,
            enabled: if admin || killed {
                Some(false)
            } else {
                flag(&item, "enabled")
            },
            disabled_by_admin: admin,
            kill_switched: killed,
            disabled_reason: [
                "disabledReason",
                "disabled_reason",
                "blockReason",
                "block_reason",
            ]
            .into_iter()
            .find_map(text),
        };
        if let Some(previous) = result
            .iter_mut()
            .find(|p| p.name == candidate.name && p.source == candidate.source)
        {
            match (blocked(previous), blocked(&candidate)) {
                (true, false) => *previous = candidate,
                (false, true) => {}
                _ => return Err("Duplicate AGY plugin identity".into()),
            }
        } else {
            result.push(candidate);
        }
    }
    let allowed: HashSet<String> = result
        .iter()
        .filter(|p| !blocked(p))
        .map(|p| p.name.clone())
        .collect();
    result.retain(|p| !blocked(p) || !allowed.contains(&p.name) || p.source.is_some());
    Ok(result)
}

fn exact<'a>(items: &'a [AgyNativePluginDto], target: &str) -> Vec<&'a AgyNativePluginDto> {
    let Some((name, source)) = qualified(target) else {
        return Vec::new();
    };
    items
        .iter()
        .filter(|p| p.name == name && source.is_none_or(|s| p.source.as_deref() == Some(s)))
        .collect()
}
fn confirmed(items: &[AgyNativePluginDto], target: &str, action: &str) -> bool {
    let Some((name, source)) = qualified(target) else {
        return false;
    };
    let matches = exact(items, target);
    match action {
        "install" => matches.len() == 1,
        "enable" => matches.len() == 1 && matches[0].enabled == Some(true) && !blocked(matches[0]),
        "disable" => {
            matches.len() == 1 && matches[0].enabled == Some(false) && !blocked(matches[0])
        }
        // A missing/invalid marketplace cannot establish that a qualified
        // target was removed, even when the CLI reports command success.
        "uninstall" => items.iter().filter(|p| p.name == name).all(|p| {
            source.is_some_and(|s| {
                p.source
                    .as_deref()
                    .is_some_and(|actual| is_valid_plugin_identifier(actual) && actual != s)
            })
        }),
        _ => false,
    }
}

struct Session {
    broker: HostRequests,
    profile: String,
    runtime: String,
    stamp: Option<Value>,
    _lock: tokio::sync::OwnedRwLockWriteGuard<()>,
}
impl Session {
    async fn open(
        state: &NativeExtensionsState,
        headers: &HeaderMap,
        runtime: Option<String>,
    ) -> Result<Self, Response> {
        let profile = resolve_profile(headers).map_err(reply_err)?;
        let runtime = runtime.filter(|id| !id.trim().is_empty()).ok_or_else(|| {
            reply_msg(
                StatusCode::BAD_REQUEST,
                "Explicit AGY extension runtime required",
            )
        })?;
        let broker = state.broker.as_ref().ok_or_else(|| {
            reply_msg(
                StatusCode::SERVICE_UNAVAILABLE,
                "AGY trusted OS host unavailable",
            )
        })?;
        let lock = state.locks.for_profile(&profile).write_owned().await;
        let stamp = if broker.has_android_binding() && runtime.starts_with("app:linux:") {
            Some(
                broker
                    .selected_runtime_stamp(&profile, &runtime)
                    .await
                    .map_err(err_response)?,
            )
        } else {
            None
        };
        Ok(Self {
            broker: broker.clone(),
            profile,
            runtime,
            stamp,
            _lock: lock,
        })
    }
    fn current(&self) -> Result<(), Response> {
        if let Some(stamp) = &self.stamp {
            self.broker
                .with_selected_runtime_stamp(stamp, || Ok(()))
                .map_err(|_| conflict("AGY native owner changed"))?;
        }
        Ok(())
    }
    async fn run(&self, args: &[&str], timeout: u32) -> Result<String, Response> {
        self.invoke(
            "nativeCliExec",
            json!({"argv":args,"timeoutSeconds":timeout}),
        )
        .await
    }
    async fn invoke(&self, kind: &str, mut intent: Value) -> Result<String, Response> {
        self.current()?;
        intent["expectedRuntimeId"] = json!(self.runtime);
        intent["expectedRuntimeStamp"] = json!(self.stamp);
        let reply = self
            .broker
            .request(HostRequest {
                provider: ProviderId::Agy,
                profile: self.profile.clone(),
                runtime_id: self.stamp.is_none().then(|| self.runtime.clone()),
                conversation_id: None,
                kind: kind.into(),
                intent,
            })
            .await
            .map_err(err_response)?;
        self.current()?;
        if reply["runtimeId"].as_str() != Some(self.runtime.as_str()) {
            return Err(conflict("AGY native owner changed"));
        }
        let output = reply["output"]
            .as_str()
            .filter(|out| out.len() <= MAX_OUTPUT)
            .ok_or_else(|| failed("AGY native output unavailable"))?;
        if reply["exitCode"].as_i64() != Some(0) {
            let detail = strip_ansi(output)
                .lines()
                .rev()
                .map(str::trim)
                .find(|s| !s.is_empty())
                .unwrap_or("")
                .chars()
                .take(180)
                .collect::<String>();
            return Err(reply_msg(
                StatusCode::BAD_GATEWAY,
                format!(
                    "AGY native command failed (exit {}): {detail}",
                    reply["exitCode"]
                ),
            ));
        }
        Ok(output.to_owned())
    }
    async fn inventory(&self, timeout: u32) -> Result<Vec<AgyNativePluginDto>, Response> {
        parse_plugins(&self.run(&["plugin", "list", "--json"], timeout).await?)
            .map_err(|e| reply_msg(StatusCode::BAD_GATEWAY, e))
    }
}
pub(super) async fn plugins(
    state: &NativeExtensionsState,
    headers: &HeaderMap,
    runtime: Option<String>,
) -> Result<(String, Vec<AgyNativePluginDto>), Response> {
    let session = Session::open(state, headers, runtime).await?;
    let plugins = session.inventory(30).await?;
    Ok((session.runtime, plugins))
}
pub(super) async fn change_plugin(
    state: &NativeExtensionsState,
    headers: &HeaderMap,
    runtime: Option<String>,
    action: &str,
    target: &str,
) -> Result<(String, Vec<AgyNativePluginDto>), Response> {
    let session = Session::open(state, headers, runtime).await?;
    let (action, target) = (action.to_owned(), target.to_owned());
    tokio::spawn(async move {
        let (action, target) = (action.as_str(), target.as_str());
        let before = session.inventory(20).await?;
        let matches = exact(&before, target);
        if action != "install" && matches.len() != 1 {
            return Err(conflict("AGY native plugin target is absent or ambiguous"));
        }
        if action == "enable" && matches.first().is_some_and(|p| blocked(p)) {
            return Err(conflict("AGY native plugin is disabled by policy"));
        }
        let output = session.run(&["plugin", action, target], 80).await?;
        let after = session.inventory(30).await?;
        if !confirmed(&after, target, action) {
            return Err(conflict(
                "AGY plugin result unconfirmed; refresh the native list before retrying",
            ));
        }
        Ok((output, after))
    })
    .await
    .map_err(|_| failed("AGY native plugin operation interrupted"))?
}
fn valid_import_source(action: &str, source: &str) -> bool {
    match action {
        "importrepository" => source
            .strip_prefix("https://github.com/")
            .is_some_and(|root| {
                let parts = root.split('/').collect::<Vec<_>>();
                parts.len() == 2
                    && parts.iter().all(|p| {
                        !p.is_empty()
                            && p.len() <= 100
                            && *p != "."
                            && *p != ".."
                            && p.bytes().all(|b| {
                                b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-' | b'.')
                            })
                    })
            }),
        "importstaged" | "importfeedback" => {
            source.len() == 32
                && source
                    .bytes()
                    .all(|b| b.is_ascii_digit() || matches!(b, b'a'..=b'f'))
        }
        _ => false,
    }
}
fn feedback_only(plugin: &AgyNativePluginDto) -> bool {
    const NAME: &str = "agclio-native-feedback";
    plugin.name == NAME
        && plugin.version.as_deref() == Some("1.0.0")
        && !blocked(plugin)
        && plugin
            .components
            .get("hooks")
            .is_some_and(|v| v.iter().any(|hook| hook == NAME))
        && plugin
            .components
            .iter()
            .all(|(kind, v)| kind == "hooks" || v.is_empty())
}

pub(super) async fn import_plugin(
    state: &NativeExtensionsState,
    headers: &HeaderMap,
    runtime: Option<String>,
    action: &str,
    source: &str,
) -> Result<(String, Vec<AgyNativePluginDto>), Response> {
    if !valid_import_source(action, source) {
        return Err(reply_msg(
            StatusCode::BAD_REQUEST,
            "Invalid native plugin import source",
        ));
    }
    let session = Session::open(state, headers, runtime).await?;
    let feedback = action == "importfeedback";
    if feedback && session.runtime != "app:termux" {
        return Err(conflict("Native Android feedback requires Termux"));
    }
    let source_kind = if feedback {
        "feedback"
    } else if action == "importstaged" {
        "stage"
    } else {
        "repository"
    };
    let source = source.to_owned();
    // Keep the profile's native operation serialized with all standard imports.
    // Opaque on-device stages are separately held by the platform until actual
    // process exit, even if this HTTP client disconnects.
    tokio::spawn(async move {
        if feedback {
            let before=session.inventory(20).await?;
            if before.iter().any(|p|p.name=="agclio-native-feedback") {
                return Err(conflict("Same-name feedback plugin already installed; refusing overwrite"));
            }
            session.invoke("nativePluginImport",json!({"sourceKind":source_kind,"source":source,"phase":"validate","timeoutSeconds":120})).await?;
        }
        let output=session.invoke("nativePluginImport",json!({"sourceKind":source_kind,"source":source,"phase":"install",
            "timeoutSeconds":if feedback {120}else{180}})).await?;
        if feedback {
            let after=session.inventory(30).await?;
            if after.iter().filter(|p|p.name=="agclio-native-feedback").count()!=1 ||
                !after.iter().any(feedback_only) {
                return Err(conflict("Native feedback import not confirmed; refresh before retrying"));
            }
            Ok((output,after))
        } else {
            // A repository can install any native name or update an existing
            // version. Preserve the native exit receipt; no invented identity.
            Ok((output,Vec::new()))
        }
    }).await.map_err(|_|failed("Native plugin import interrupted; refresh before retrying"))?
}

pub(super) async fn mcp(
    state: &NativeExtensionsState,
    headers: &HeaderMap,
    runtime: Option<String>,
    mutation: Option<(&str, bool)>,
) -> Result<(String, String), Response> {
    let session = Session::open(state, headers, runtime).await?;
    let mutation = mutation.map(|(name, enabled)| (name.to_owned(), enabled));
    tokio::spawn(async move {
        if let Some((name, enabled)) = mutation {
            session
                .run(
                    &["mcp", if enabled { "enable" } else { "disable" }, &name],
                    90,
                )
                .await?;
        }
        let output = session.run(&["mcp", "list"], 30).await?;
        Ok((session.runtime, output))
    })
    .await
    .map_err(|_| failed("AGY native MCP operation interrupted"))?
}

#[cfg(test)]
mod tests {
    #[test]
    fn plugin_import_accepts_only_native_repo_or_opaque_stage() {
        assert!(super::valid_import_source(
            "importrepository",
            "https://github.com/owner/repo"
        ));
        for bad in [
            "https://other.test/owner/repo",
            "https://github.com/a/b/tree/main",
            "https://github.com/../repo",
            "/tmp/plugin",
            "https://github.com/a/b?x=y",
        ] {
            assert!(!super::valid_import_source("importrepository", bad));
            assert!(!super::valid_import_source("importstaged", bad));
        }
        assert!(super::valid_import_source("importstaged", &"a".repeat(32)));
        assert!(super::valid_import_source(
            "importfeedback",
            &"1".repeat(32)
        ));
        assert!(!super::valid_import_source("importstaged", &"g".repeat(32)));
    }

    use super::*;
    #[test]
    fn native_inventory_keeps_components_aliases_and_unknown_state() {
        let plugins=parse_plugins("\x1b[33mwarning\x1b[0m\n[{\"name\":\"firebase@market\",\"skills\":[\"s\"],\"hooks\":[\"h\"],\"enabled\":true},{\"name\":\"unknown\"},{\"name\":\"killed\",\"enabled\":true,\"kill_switch\":true}]").unwrap();
        assert_eq!(plugins[0].name, "firebase");
        assert_eq!(plugins[0].source.as_deref(), Some("market"));
        assert_eq!(plugins[0].components["hooks"], ["h"]);
        assert_eq!(plugins[1].enabled, None);
        assert_eq!(plugins[2].enabled, Some(false));
        assert!(parse_plugins("CLI failed").is_err());
        assert!(parse_plugins(r#"[{"name":"sample"},{"name":"sample"}]"#).is_err());
        assert!(parse_plugins(r#"[{"name":"sample","skills":["valid",1]}]"#).is_err());
        assert!(parse_plugins("[]").unwrap().is_empty());
        let rows=parse_plugins(r#"[{"name":"same@source","disabledByAdmin":true},{"name":"same@source","enabled":true},{"name":"same","killSwitched":true}]"#).unwrap();
        assert_eq!(rows.len(), 1);
        assert_eq!(rows[0].enabled, Some(true));
    }
    #[test]
    fn mutations_require_exact_native_state_and_never_adopt_unknown_source() {
        let rows=parse_plugins(r#"[{"name":"sample@official","enabled":true},{"name":"sample@partners","enabled":false}]"#).unwrap();
        assert!(confirmed(&rows, "sample@official", "enable"));
        assert!(confirmed(&rows, "sample@partners", "disable"));
        assert!(!confirmed(&rows, "sample", "enable"));
        assert!(!confirmed(&rows, "sample@official", "uninstall"));
        let blocked =
            parse_plugins(r#"[{"name":"sample@official","enabled":true,"adminBlocked":true}]"#)
                .unwrap();
        assert!(!confirmed(&blocked, "sample@official", "enable"));
        assert!(!confirmed(&blocked, "sample@official", "disable"));
        assert!(!confirmed(
            &parse_plugins(r#"[{"name":"sample"}]"#).unwrap(),
            "sample@official",
            "uninstall"
        ));
        assert!(confirmed(
            &parse_plugins(r#"[{"name":"sample@partners"}]"#).unwrap(),
            "sample@official",
            "uninstall"
        ));
        assert!(confirmed(&[], "sample", "uninstall"));
        assert!(!confirmed(
            &parse_plugins(r#"[{"name":"sample"}]"#).unwrap(),
            "sample",
            "disable"
        ));
    }

    #[tokio::test]
    async fn plugin_routes_use_only_native_argv_and_confirm_observed_state() {
        let secret = "b".repeat(64);
        let runtime = "fixture";
        let broker = HostRequests::new(secret.clone()).unwrap();
        let app: axum::Router = super::super::native_extension_routes(Some(broker.clone()), None)
            .merge(broker.routes());
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        let server = tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
        let http = reqwest::Client::builder()
            .no_proxy()
            .timeout(std::time::Duration::from_secs(5))
            .build()
            .unwrap();
        let cases = [
            (
                "enable",
                false,
                vec![
                    (
                        vec!["plugin", "list", "--json"],
                        0,
                        r#"[{"name":"example@market","enabled":false}]"#,
                    ),
                    (
                        vec!["plugin", "enable", "example@market"],
                        0,
                        "native success",
                    ),
                    (
                        vec!["plugin", "list", "--json"],
                        0,
                        r#"[{"name":"example@market","enabled":true}]"#,
                    ),
                ],
                200,
            ),
            (
                "enable",
                true,
                vec![(
                    vec!["plugin", "list", "--json"],
                    0,
                    r#"[{"name":"example@market","enabled":false,"killSwitched":true}]"#,
                )],
                409,
            ),
            (
                "disable",
                false,
                vec![
                    (
                        vec!["plugin", "list", "--json"],
                        0,
                        r#"[{"name":"example@market","enabled":true}]"#,
                    ),
                    (
                        vec!["plugin", "disable", "example@market"],
                        7,
                        "native command rejected",
                    ),
                ],
                502,
            ),
        ];
        for (action, _blocked, steps, status) in cases {
            let req = http
                .post(format!("{base}/api/v2/agy/plugins"))
                .header("x-agclio-persistence-environment", "work")
                .json(&json!({"runtimeId":runtime,"action":action,"target":"example@market"}));
            let send = tokio::spawn(async move { req.send().await.unwrap() });
            for (args, code, output) in steps {
                let next = http
                    .post(format!("{base}/api/local/session-host/next"))
                    .header("x-agclio-host-control", &secret)
                    .send()
                    .await
                    .unwrap()
                    .json::<Value>()
                    .await
                    .unwrap();
                let item = &next["item"];
                assert_eq!(item["request"]["kind"], "nativeCliExec");
                assert_eq!(item["request"]["profile"], "work");
                assert_eq!(item["request"]["runtimeId"], runtime);
                assert_eq!(item["request"]["intent"]["argv"], json!(args));
                assert_eq!(item["request"]["intent"]["expectedRuntimeId"], runtime);
                let reply = json!({"requestId":item["requestId"],"success":true,"result":{"runtimeId":runtime,"exitCode":code,"output":output}});
                let ack = http
                    .post(format!("{base}/api/local/session-host/receipt"))
                    .header("x-agclio-host-control", &secret)
                    .json(&reply)
                    .send()
                    .await
                    .unwrap()
                    .json::<Value>()
                    .await
                    .unwrap();
                assert_eq!(ack["accepted"], true);
            }
            let response = send.await.unwrap();
            assert_eq!(response.status().as_u16(), status);
            if status == 200 {
                assert_eq!(
                    response.json::<Value>().await.unwrap()["plugins"][0]["enabled"],
                    true
                );
            }
        }
        server.abort();
    }
}
