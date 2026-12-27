//! Canonical DSH extension, account, settings, schedule, connector, and runtime
//! DTOs and wire normalizers. Single source of truth migrated from Kotlin
//! `protocol/dsh/DshExtensionsProtocol*.kt`.

use super::dsh::localized_text;
use super::{obj_bool, obj_str};
use serde::{Deserialize, Serialize};
use serde_json::{Map, Value};
use std::collections::BTreeMap;

fn obj_i64(map: &Map<String, Value>, key: &str) -> Option<i64> {
    match map.get(key)? {
        Value::Number(n) => n.as_i64(),
        Value::String(s) => s.trim().parse::<i64>().ok(),
        _ => None,
    }
}

fn non_empty_str(map: &Map<String, Value>, key: &str) -> Option<String> {
    obj_str(map, key)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned)
}

fn string_vec(val: Option<&Value>) -> Vec<String> {
    val.and_then(Value::as_array)
        .into_iter()
        .flatten()
        .filter_map(Value::as_str)
        .map(str::to_owned)
        .collect()
}

// ── Plugin Manager & Market DTOs ────────────────────────────────────────────

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DshPluginBundle {
    pub name: String,
    pub version: Option<String>,
    pub title: Option<String>,
    pub description: Option<String>,
    pub official: bool,
    pub optional: bool,
    pub installed: bool,
    pub enabled: bool,
    pub removable: bool,
    pub source: Option<String>,
    pub update_mode: Option<String>,
    pub read_only_reason: Option<String>,
    pub error_message: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DshPluginEntry {
    pub entry_id: String,
    pub row_id: Option<String>,
    pub module_name: Option<String>,
    pub enabled: bool,
    pub phase: Option<String>,
    pub diagnostic: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DshPluginOperationResult {
    pub applied: bool,
    pub restart_required: bool,
    pub restart_reason: Option<String>,
    pub error_code: Option<String>,
    pub error_message: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DshPluginRegistries {
    pub configured: Option<String>,
    pub official: String,
    pub mirror: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DshMarketIndexSummary {
    pub url: String,
    pub title: Option<String>,
    pub description: Option<String>,
    pub error: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DshMarketPlugin {
    pub name: String,
    pub title: Option<String>,
    pub description: Option<String>,
    pub latest_version: Option<String>,
    pub install_spec: String,
    pub install_registry: Option<String>,
    pub installation_status: String,
    pub installed_version: Option<String>,
    pub compatible: bool,
}

// ── MCP & Settings DTOs ─────────────────────────────────────────────────────

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DshMcpServerView {
    pub name: String,
    pub configured: bool,
    pub state: String,
    pub last_error: Option<String>,
    pub tool_count: Option<i64>,
    pub authorization_url: Option<String>,
    pub authorization_state: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DshMcpProbeResult {
    pub ok: bool,
    pub stage: Option<String>,
    pub server_name: Option<String>,
    pub server_version: Option<String>,
    pub tool_names: Vec<String>,
    pub error_message: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DshSettingsNamespace {
    pub ns: String,
    pub revision: Option<i64>,
    pub value: Map<String, Value>,
    pub base: Option<Map<String, Value>>,
    pub user: Option<Map<String, Value>>,
    pub writable: bool,
}

// ── Commands, Providers & Credentials DTOs ──────────────────────────────────

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DshSlashCommand {
    pub name: String,
    pub description: String,
    pub definition_id: Option<String>,
    pub input_hint: Option<String>,
    pub accepts_attachments: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DshProviderInfo {
    pub id: String,
    pub name: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DshNativeAuth {
    pub env: Vec<String>,
    pub oauth: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DshConfigurableProvider {
    pub provider: String,
    pub display_name: String,
    pub settings_ns: String,
    pub settings_path: Vec<String>,
    pub declared: bool,
    #[serde(rename = "defaultBaseURL")]
    pub default_base_url: Option<String>,
    #[serde(rename = "baseURLEnv")]
    pub base_url_env: Vec<String>,
    pub native_auth: Option<DshNativeAuth>,
    pub error: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DshDiscoveredModel {
    pub id: String,
    pub name: Option<String>,
    pub context_window: Option<i64>,
    pub max_tokens: Option<i64>,
    pub input_modalities: Vec<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DshCredentialInfo {
    pub configured: bool,
    pub source: Option<String>,
    pub writable: bool,
    pub masked: Option<String>,
}

// ── Goal, Connectors, Session Refs, Schedules & Account DTOs ────────────────

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DshGoalState {
    pub id: String,
    pub revision: i64,
    pub objective: String,
    pub phase: String,
    pub activation: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DshConnectorButton {
    pub label: String,
    pub command_kind: String,
    pub operation: Option<String>,
    pub primary: bool,
    pub confirm_title: Option<String>,
    pub confirm_body: Option<String>,
    pub confirm_label: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DshConnectorOperation {
    pub id: String,
    pub kind: Option<String>,
    pub phase: Option<String>,
    pub authorization_url: Option<String>,
    pub cancellable: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DshConnectorAccount {
    pub key: String,
    pub package_name: String,
    pub phase: String,
    pub status_text: String,
    pub badge: Option<String>,
    pub detail: Option<String>,
    pub buttons: Vec<DshConnectorButton>,
    pub operation: Option<DshConnectorOperation>,
    pub failure_text: Option<String>,
    pub notice_text: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DshSessionRefCandidate {
    pub session_id: String,
    pub title: String,
    pub mention: String,
    pub cwd: Option<String>,
    pub same_workspace: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DshScheduleEntry {
    pub id: String,
    pub kind: String,
    pub title: String,
    pub prompt: String,
    pub status: String,
    pub summary: String,
    pub scheduled_at: Option<String>,
    pub target_kind: String,
    pub target_session_id: Option<String>,
    pub execution_active: bool,
    pub last_delivered_at: Option<String>,
    pub updated_at: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DshScheduleDelivery {
    pub scheduled_at: String,
    pub delivered_at: String,
    pub message_id: String,
    pub target_session_id: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DshAccountNotificationAction {
    pub label: String,
    pub is_primary: bool,
    pub target_type: String,
    pub target_url: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DshAccountNotification {
    pub id: String,
    pub title: String,
    pub body: String,
    pub created_at: String,
    pub display_until: Option<String>,
    pub actions: Vec<DshAccountNotificationAction>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DshAccountProfile {
    pub id: Option<String>,
    pub name: Option<String>,
    pub contact: Option<String>,
    pub avatar_url: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DshAccountWallet {
    pub currency: String,
    pub balance: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DshAccountBalance {
    pub recharge: Vec<DshAccountWallet>,
    pub bonus: Vec<DshAccountWallet>,
}

// ── Normalizers ─────────────────────────────────────────────────────────────

pub fn normalize_plugin_bundles(element: &Value) -> Vec<DshPluginBundle> {
    let Some(arr) = element.as_array() else {
        return Vec::new();
    };
    arr.iter()
        .filter_map(|item| {
            let obj = item.as_object()?;
            let name = non_empty_str(obj, "name")?;
            let meta = obj.get("meta").and_then(Value::as_object);
            let title = meta
                .and_then(|m| m.get("title"))
                .and_then(localized_text)
                .or_else(|| obj.get("title").and_then(localized_text));
            let description = meta
                .and_then(|m| m.get("description"))
                .and_then(localized_text)
                .or_else(|| obj_str(obj, "description").map(str::to_owned));
            let err_obj = obj.get("error").and_then(Value::as_object);
            let error_message = err_obj
                .and_then(|e| obj_str(e, "message").or_else(|| obj_str(e, "code")))
                .or_else(|| obj_str(obj, "errorMessage"))
                .or_else(|| obj_str(obj, "error"))
                .map(str::to_owned);
            Some(DshPluginBundle {
                name,
                version: obj_str(obj, "version").map(str::to_owned),
                title,
                description,
                official: obj_bool(obj, "official") == Some(true),
                optional: obj_bool(obj, "optional") == Some(true),
                installed: obj_bool(obj, "installed") == Some(true),
                enabled: obj_bool(obj, "enabled") == Some(true),
                removable: obj_bool(obj, "removable") == Some(true),
                source: obj_str(obj, "source").map(str::to_owned),
                update_mode: obj_str(obj, "updateMode")
                    .or_else(|| obj_str(obj, "update"))
                    .map(str::to_owned),
                read_only_reason: obj_str(obj, "readOnlyReason").map(str::to_owned),
                error_message,
            })
        })
        .collect()
}

pub fn normalize_plugin_entries(element: &Value) -> Vec<DshPluginEntry> {
    let Some(arr) = element.as_array() else {
        return Vec::new();
    };
    arr.iter()
        .filter_map(|item| {
            let obj = item.as_object()?;
            let entry_id = obj_str(obj, "id")
                .or_else(|| obj_str(obj, "entryId"))?
                .to_owned();
            Some(DshPluginEntry {
                entry_id,
                row_id: obj_str(obj, "rowId").map(str::to_owned),
                module_name: obj_str(obj, "name")
                    .or_else(|| obj_str(obj, "moduleName"))
                    .map(str::to_owned),
                enabled: obj_bool(obj, "enabled") == Some(true),
                phase: obj_str(obj, "fiberPhase")
                    .or_else(|| obj_str(obj, "phase"))
                    .map(str::to_owned),
                diagnostic: obj_str(obj, "diagnostic").map(str::to_owned),
            })
        })
        .collect()
}

pub fn normalize_plugin_operation_result(element: &Value) -> DshPluginOperationResult {
    let Some(receipt) = element.as_object() else {
        return DshPluginOperationResult {
            applied: true,
            restart_required: false,
            restart_reason: None,
            error_code: None,
            error_message: None,
        };
    };
    let obj = receipt
        .get("result")
        .and_then(Value::as_object)
        .filter(|r| r.contains_key("application"))
        .unwrap_or(receipt);
    let application = obj_str(obj, "application");
    let status = obj_str(obj, "status");
    let error_obj = obj.get("error").and_then(Value::as_object);
    let applied = if let Some(app) = application {
        app == "applied" || app == "restart-required"
    } else if let Some(st) = status {
        st.eq_ignore_ascii_case("applied") || st.eq_ignore_ascii_case("ok")
    } else if let Some(b) = obj_bool(obj, "applied") {
        b
    } else {
        error_obj.is_none()
    };
    let restart_obj = obj.get("restart").and_then(Value::as_object);
    let restart_required = if let Some(app) = application {
        app == "restart-required"
    } else {
        obj_bool(obj, "restartRequired") == Some(true)
            || restart_obj.is_some()
            || status == Some("restart-required")
    };
    DshPluginOperationResult {
        applied,
        restart_required,
        restart_reason: obj_str(obj, "restartReason")
            .or_else(|| restart_obj.and_then(|r| obj_str(r, "reason")))
            .map(str::to_owned),
        error_code: error_obj
            .and_then(|e| obj_str(e, "code"))
            .or_else(|| obj_str(obj, "errorCode"))
            .or_else(|| obj_str(obj, "code"))
            .map(str::to_owned),
        error_message: error_obj
            .and_then(|e| obj_str(e, "diagnostic").or_else(|| obj_str(e, "message")))
            .or_else(|| obj_str(obj, "errorMessage"))
            .or_else(|| obj_str(obj, "message"))
            .or_else(|| obj_str(obj, "diagnostic"))
            .map(str::to_owned),
    }
}

pub fn normalize_plugin_registries(element: &Value) -> DshPluginRegistries {
    let Some(obj) = element.as_object() else {
        return DshPluginRegistries {
            configured: None,
            official: "https://registry.npmjs.org/".to_owned(),
            mirror: "https://registry.npmmirror.com/".to_owned(),
        };
    };
    DshPluginRegistries {
        configured: obj_str(obj, "configured")
            .or_else(|| obj_str(obj, "resolved"))
            .map(str::to_owned),
        official: obj_str(obj, "official")
            .unwrap_or("https://registry.npmjs.org/")
            .to_owned(),
        mirror: obj_str(obj, "npmmirror")
            .or_else(|| obj_str(obj, "mirror"))
            .unwrap_or("https://registry.npmmirror.com/")
            .to_owned(),
    }
}

pub fn normalize_market_indexes(element: &Value) -> Vec<DshMarketIndexSummary> {
    let Some(arr) = element.as_array() else {
        return Vec::new();
    };
    arr.iter()
        .filter_map(|item| {
            let obj = item.as_object()?;
            let url = non_empty_str(obj, "url")?;
            Some(DshMarketIndexSummary {
                url,
                title: obj.get("title").and_then(localized_text),
                description: obj.get("description").and_then(localized_text),
                error: obj_str(obj, "error").map(str::to_owned),
            })
        })
        .collect()
}

pub fn normalize_market_search_results(element: &Value) -> Vec<DshMarketPlugin> {
    let entries = match element {
        Value::Array(arr) => arr,
        Value::Object(root) => match root
            .get("entries")
            .or_else(|| root.get("plugins"))
            .or_else(|| root.get("items"))
            .and_then(Value::as_array)
        {
            Some(arr) => arr,
            None => return Vec::new(),
        },
        _ => return Vec::new(),
    };
    entries
        .iter()
        .filter_map(|item| {
            let obj = item.as_object()?;
            let name = non_empty_str(obj, "name")?;
            let latest = obj
                .get("versions")
                .and_then(Value::as_array)
                .and_then(|v| v.first())
                .and_then(Value::as_object);
            let latest_version = latest
                .and_then(|l| obj_str(l, "version"))
                .or_else(|| obj_str(obj, "latestVersion"))
                .or_else(|| obj_str(obj, "version"))
                .map(str::to_owned);
            let install_obj = latest.and_then(|l| l.get("install")).and_then(Value::as_object);
            let install_spec = install_obj
                .and_then(|i| obj_str(i, "spec"))
                .or_else(|| obj_str(obj, "installSpec"))
                .map(str::to_owned)
                .or_else(|| latest_version.as_ref().map(|v| format!("{name}@{v}")))
                .unwrap_or_else(|| name.clone());
            let install_registry = install_obj
                .and_then(|i| obj_str(i, "registry"))
                .or_else(|| obj_str(obj, "installRegistry"))
                .map(str::to_owned);
            let installation = obj.get("installation").and_then(Value::as_object);
            let compat = latest
                .and_then(|l| l.get("compatibility"))
                .and_then(Value::as_object);
            Some(DshMarketPlugin {
                name,
                title: obj.get("title").and_then(localized_text),
                description: obj.get("description").and_then(localized_text),
                latest_version,
                install_spec,
                install_registry,
                installation_status: installation
                    .and_then(|i| obj_str(i, "status"))
                    .or_else(|| obj_str(obj, "installationStatus"))
                    .unwrap_or("not-installed")
                    .to_owned(),
                installed_version: installation
                    .and_then(|i| obj_str(i, "installedVersion"))
                    .or_else(|| obj_str(obj, "installedVersion"))
                    .map(str::to_owned),
                compatible: compat
                    .and_then(|c| obj_bool(c, "compatible"))
                    .or_else(|| obj_bool(obj, "compatible"))
                    != Some(false),
            })
        })
        .collect()
}

pub fn normalize_mcp_server_views(element: &Value) -> Vec<DshMcpServerView> {
    let Some(arr) = element.as_array() else {
        return Vec::new();
    };
    arr.iter()
        .filter_map(|item| {
            let obj = item.as_object()?;
            let name = non_empty_str(obj, "name")?;
            let status_obj = obj.get("status").and_then(Value::as_object);
            let state = status_obj
                .and_then(|s| obj_str(s, "state"))
                .or_else(|| obj_str(obj, "state"))
                .unwrap_or("unknown")
                .to_owned();
            let last_error = status_obj
                .and_then(|s| {
                    obj_str(s, "lastError")
                        .or_else(|| {
                            s.get("result")
                                .and_then(Value::as_object)
                                .and_then(|r| obj_str(r, "cleanupError"))
                        })
                        .or_else(|| obj_str(s, "reason").filter(|_| state == "failed"))
                })
                .or_else(|| obj_str(obj, "lastError"))
                .map(str::to_owned);
            let tool_count = status_obj
                .and_then(|s| {
                    obj_i64(s, "toolCount").or_else(|| {
                        s.get("tools")
                            .and_then(Value::as_array)
                            .map(|a| a.len() as i64)
                    })
                })
                .or_else(|| obj_i64(obj, "toolCount"));
            let auth_obj = obj.get("authorization").and_then(Value::as_object);
            Some(DshMcpServerView {
                name,
                configured: obj_bool(obj, "configured") != Some(false),
                state,
                last_error,
                tool_count,
                authorization_url: auth_obj
                    .and_then(|a| obj_str(a, "authorizeUrl").or_else(|| obj_str(a, "url")))
                    .or_else(|| obj_str(obj, "authorizationUrl"))
                    .map(str::to_owned),
                authorization_state: auth_obj
                    .and_then(|a| obj_str(a, "state"))
                    .or_else(|| obj_str(obj, "authorizationState"))
                    .map(str::to_owned),
            })
        })
        .collect()
}

pub fn normalize_mcp_probe_result(element: &Value) -> DshMcpProbeResult {
    let Some(obj) = element.as_object() else {
        return DshMcpProbeResult {
            ok: false,
            stage: None,
            server_name: None,
            server_version: None,
            tool_names: Vec::new(),
            error_message: Some("无效响应".to_owned()),
        };
    };
    let ok = obj_bool(obj, "ok") == Some(true) || obj_str(obj, "status") == Some("ok");
    let server_info = obj.get("serverInfo").and_then(Value::as_object);
    let tool_names = obj
        .get("toolNames")
        .or_else(|| obj.get("tools"))
        .and_then(Value::as_array)
        .into_iter()
        .flatten()
        .filter_map(|el| match el {
            Value::String(s) => Some(s.clone()),
            Value::Object(m) => obj_str(m, "name").map(str::to_owned),
            _ => None,
        })
        .collect();
    let error_message = obj_str(obj, "errorMessage")
        .or_else(|| obj_str(obj, "error"))
        .or_else(|| {
            obj.get("error")
                .and_then(Value::as_object)
                .and_then(|e| obj_str(e, "message"))
        })
        .or_else(|| obj_str(obj, "message"))
        .or_else(|| obj_str(obj, "cleanupError"))
        .map(str::to_owned);
    DshMcpProbeResult {
        ok,
        stage: obj_str(obj, "stage").map(str::to_owned),
        server_name: server_info
            .and_then(|s| obj_str(s, "name"))
            .or_else(|| obj_str(obj, "serverName"))
            .map(str::to_owned),
        server_version: server_info
            .and_then(|s| obj_str(s, "version"))
            .or_else(|| obj_str(obj, "serverVersion"))
            .map(str::to_owned),
        tool_names,
        error_message,
    }
}

pub fn normalize_settings_namespace(element: &Value) -> Option<DshSettingsNamespace> {
    let obj = element.as_object()?;
    let ns = obj_str(obj, "ns")
        .or_else(|| obj_str(obj, "namespace"))
        .or_else(|| obj_str(obj, "id"))?
        .to_owned();
    Some(DshSettingsNamespace {
        ns,
        revision: obj_i64(obj, "revision"),
        value: obj
            .get("value")
            .and_then(Value::as_object)
            .cloned()
            .unwrap_or_default(),
        base: obj.get("base").and_then(Value::as_object).cloned(),
        user: obj.get("user").and_then(Value::as_object).cloned(),
        writable: obj_bool(obj, "writable") != Some(false),
    })
}

pub fn normalize_settings_namespaces(element: &Value) -> Vec<DshSettingsNamespace> {
    let (arr, root_writable) = match element {
        Value::Array(arr) => (arr, true),
        Value::Object(obj) => {
            let Some(arr) = obj
                .get("namespaces")
                .or_else(|| obj.get("items"))
                .and_then(Value::as_array)
            else {
                return Vec::new();
            };
            (arr, obj_bool(obj, "writable") != Some(false))
        }
        _ => return Vec::new(),
    };
    arr.iter()
        .filter_map(|entry| {
            let mut ns = normalize_settings_namespace(entry)?;
            if !root_writable {
                ns.writable = false;
            }
            Some(ns)
        })
        .collect()
}

pub fn normalize_commands(element: &Value) -> Vec<DshSlashCommand> {
    let arr = match element {
        Value::Array(arr) => arr,
        Value::Object(obj) => match obj
            .get("commands")
            .or_else(|| obj.get("items"))
            .and_then(Value::as_array)
        {
            Some(arr) => arr,
            None => return Vec::new(),
        },
        _ => return Vec::new(),
    };
    arr.iter()
        .filter_map(|item| {
            let obj = item.as_object()?;
            let name = non_empty_str(obj, "name")?;
            let input = obj.get("input").and_then(Value::as_object);
            Some(DshSlashCommand {
                name,
                description: obj_str(obj, "description").unwrap_or("").to_owned(),
                definition_id: obj_str(obj, "definitionId").map(str::to_owned),
                input_hint: input
                    .and_then(|i| obj_str(i, "hint"))
                    .or_else(|| obj_str(obj, "inputHint"))
                    .map(str::to_owned),
                accepts_attachments: input
                    .and_then(|i| obj_bool(i, "attachments"))
                    .or_else(|| obj_bool(obj, "acceptsAttachments"))
                    == Some(true),
            })
        })
        .collect()
}

pub fn normalize_provider_list(element: &Value) -> Vec<DshProviderInfo> {
    let Some(arr) = element.as_array() else {
        return Vec::new();
    };
    arr.iter()
        .filter_map(|item| {
            let obj = item.as_object()?;
            let id = non_empty_str(obj, "id")?;
            let name = non_empty_str(obj, "name").unwrap_or_else(|| id.clone());
            Some(DshProviderInfo { id, name })
        })
        .collect()
}

pub fn normalize_configurable_providers(element: &Value) -> Vec<DshConfigurableProvider> {
    let Some(arr) = element.as_array() else {
        return Vec::new();
    };
    arr.iter()
        .filter_map(|item| {
            let obj = item.as_object()?;
            let provider = non_empty_str(obj, "provider")?;
            let native_auth = obj
                .get("nativeAuth")
                .and_then(Value::as_object)
                .map(|na| DshNativeAuth {
                    env: string_vec(na.get("env")),
                    oauth: obj_bool(na, "oauth") == Some(true),
                });
            Some(DshConfigurableProvider {
                display_name: non_empty_str(obj, "displayName").unwrap_or_else(|| provider.clone()),
                provider,
                settings_ns: obj_str(obj, "settingsNs").unwrap_or("").to_owned(),
                settings_path: string_vec(obj.get("settingsPath")),
                declared: obj_bool(obj, "declared") == Some(true),
                default_base_url: non_empty_str(obj, "defaultBaseURL"),
                base_url_env: string_vec(obj.get("baseURLEnv")),
                native_auth,
                error: non_empty_str(obj, "error"),
            })
        })
        .collect()
}

pub fn normalize_discovered_models(element: &Value) -> Vec<DshDiscoveredModel> {
    let Some(arr) = element.as_array() else {
        return Vec::new();
    };
    arr.iter()
        .filter_map(|item| {
            let obj = item.as_object()?;
            let id = non_empty_str(obj, "id")?;
            Some(DshDiscoveredModel {
                id,
                name: non_empty_str(obj, "name"),
                context_window: obj_i64(obj, "contextWindow"),
                max_tokens: obj_i64(obj, "maxTokens"),
                input_modalities: string_vec(obj.get("inputModalities")),
            })
        })
        .collect()
}

pub fn normalize_credential_map(element: &Value) -> BTreeMap<String, DshCredentialInfo> {
    let Some(obj) = element.as_object() else {
        return BTreeMap::new();
    };
    let mut out = BTreeMap::new();
    for (k, v) in obj {
        let Some(info) = v.as_object() else {
            continue;
        };
        out.insert(
            k.clone(),
            DshCredentialInfo {
                configured: obj_bool(info, "configured") == Some(true),
                source: non_empty_str(info, "source"),
                writable: obj_bool(info, "writable") != Some(false),
                masked: non_empty_str(info, "masked"),
            },
        );
    }
    out
}

pub fn normalize_connector_accounts(element: &Value) -> Vec<DshConnectorAccount> {
    let arr = match element {
        Value::Array(arr) => arr,
        Value::Object(obj) => match obj.get("accounts").and_then(Value::as_array) {
            Some(arr) => arr,
            None => return Vec::new(),
        },
        _ => return Vec::new(),
    };
    arr.iter()
        .filter_map(|item| {
            let acc = item.as_object()?;
            let key = non_empty_str(acc, "key")?;
            let package_name = non_empty_str(acc, "packageName").unwrap_or_else(|| key.clone());
            let display = acc.get("display").and_then(Value::as_object).unwrap_or(acc);
            let buttons = display
                .get("buttons")
                .and_then(Value::as_array)
                .into_iter()
                .flatten()
                .filter_map(|b_el| {
                    let b = b_el.as_object()?;
                    if let Some(cmd) = b.get("command").and_then(Value::as_object) {
                        let kind = obj_str(cmd, "kind")?.to_owned();
                        let confirm = b.get("confirm").and_then(Value::as_object);
                        Some(DshConnectorButton {
                            label: b.get("label").and_then(localized_text).unwrap_or_else(|| kind.clone()),
                            command_kind: kind,
                            operation: obj_str(cmd, "operation").map(str::to_owned),
                            primary: obj_str(b, "variant") == Some("primary"),
                            confirm_title: confirm.and_then(|c| c.get("title")).and_then(localized_text),
                            confirm_body: confirm.and_then(|c| c.get("body")).and_then(localized_text),
                            confirm_label: confirm.and_then(|c| c.get("label")).and_then(localized_text),
                        })
                    } else {
                        let kind = obj_str(b, "commandKind")?.to_owned();
                        Some(DshConnectorButton {
                            label: b.get("label").and_then(localized_text).unwrap_or_else(|| kind.clone()),
                            command_kind: kind,
                            operation: obj_str(b, "operation").map(str::to_owned),
                            primary: obj_bool(b, "primary") == Some(true),
                            confirm_title: obj_str(b, "confirmTitle").map(str::to_owned),
                            confirm_body: obj_str(b, "confirmBody").map(str::to_owned),
                            confirm_label: obj_str(b, "confirmLabel").map(str::to_owned),
                        })
                    }
                })
                .collect();
            let operation = acc.get("operation").and_then(Value::as_object).and_then(|op| {
                let id = obj_str(op, "id")?.to_owned();
                Some(DshConnectorOperation {
                    id,
                    kind: obj_str(op, "kind").map(str::to_owned),
                    phase: obj_str(op, "phase").map(str::to_owned),
                    authorization_url: non_empty_str(op, "authorizationUrl"),
                    cancellable: obj_bool(op, "cancellable") == Some(true),
                })
            });
            let fail_obj = display
                .get("failure")
                .and_then(Value::as_object)
                .or_else(|| acc.get("failure").and_then(Value::as_object));
            let failure_text = fail_obj
                .and_then(|f| f.get("text"))
                .and_then(localized_text)
                .or_else(|| {
                    acc.get("result")
                        .and_then(Value::as_object)
                        .filter(|r| obj_str(r, "outcome") == Some("failed"))
                        .and_then(|r| obj_str(r, "message"))
                        .map(str::to_owned)
                })
                .or_else(|| obj_str(acc, "failureText").map(str::to_owned));
            Some(DshConnectorAccount {
                key,
                package_name,
                phase: obj_str(display, "phase").unwrap_or("disconnected").to_owned(),
                status_text: display
                    .get("status")
                    .and_then(localized_text)
                    .or_else(|| obj_str(acc, "statusText").map(str::to_owned))
                    .unwrap_or_default(),
                badge: display.get("badge").and_then(localized_text),
                detail: display.get("detail").and_then(localized_text),
                buttons,
                operation,
                failure_text,
                notice_text: acc
                    .get("notice")
                    .and_then(localized_text)
                    .or_else(|| obj_str(acc, "noticeText").map(str::to_owned)),
            })
        })
        .collect()
}

pub fn normalize_session_ref_candidates(element: &Value) -> Vec<DshSessionRefCandidate> {
    let Some(arr) = element.as_array() else {
        return Vec::new();
    };
    arr.iter()
        .filter_map(|el| {
            let obj = el.as_object()?;
            let session_id = non_empty_str(obj, "sessionId")?;
            let mention =
                non_empty_str(obj, "mention").unwrap_or_else(|| format!("@session:{session_id}"));
            let title = non_empty_str(obj, "title")
                .unwrap_or_else(|| session_id.chars().take(8).collect());
            Some(DshSessionRefCandidate {
                session_id,
                title,
                mention,
                cwd: non_empty_str(obj, "cwd"),
                same_workspace: obj_bool(obj, "sameWorkspace") == Some(true),
            })
        })
        .collect()
}

pub fn normalize_schedule_entry(element: &Value) -> Option<DshScheduleEntry> {
    let obj = element.as_object()?;
    let id = obj_str(obj, "id")?.to_owned();
    let kind = obj_str(obj, "kind").unwrap_or("every").to_owned();
    let target_obj = obj.get("target").and_then(Value::as_object);
    let last_delivery = obj.get("lastDelivery").and_then(Value::as_object);
    let summary = non_empty_str(obj, "summary").unwrap_or_else(|| match kind.as_str() {
        "daily" => format!("每天 {}", obj_str(obj, "time").unwrap_or(""))
            .trim()
            .to_owned(),
        "every" => {
            let sec = obj_i64(obj, "everySeconds")
                .or_else(|| obj_i64(obj, "every_seconds"))
                .unwrap_or(0);
            if sec >= 3600 && sec % 3600 == 0 {
                format!("每 {} 小时", sec / 3600)
            } else if sec >= 60 && sec % 60 == 0 {
                format!("每 {} 分钟", sec / 60)
            } else if sec > 0 {
                format!("每 {sec} 秒")
            } else {
                "周期任务".to_owned()
            }
        }
        "after" => {
            let sec = obj_i64(obj, "afterSeconds")
                .or_else(|| obj_i64(obj, "after_seconds"))
                .unwrap_or(0);
            if sec >= 60 {
                format!("{} 分钟后（单次）", sec / 60)
            } else {
                format!("{sec} 秒后（单次）")
            }
        }
        "at" => format!(
            "定时：{}",
            obj_str(obj, "scheduledAt")
                .or_else(|| obj_str(obj, "at"))
                .unwrap_or("")
        ),
        "cron" => format!("Cron: {}", obj_str(obj, "expression").unwrap_or("")),
        "rrule" => format!("RRule: {}", obj_str(obj, "rrule").unwrap_or("")),
        _ => kind.clone(),
    });
    Some(DshScheduleEntry {
        id,
        kind,
        title: non_empty_str(obj, "title").unwrap_or_else(|| "未命名定时任务".to_owned()),
        prompt: obj_str(obj, "prompt").unwrap_or("").to_owned(),
        status: obj_str(obj, "status").unwrap_or("active").to_owned(),
        summary,
        scheduled_at: obj_str(obj, "scheduledAt").map(str::to_owned),
        target_kind: target_obj
            .and_then(|t| obj_str(t, "kind"))
            .or_else(|| obj_str(obj, "targetKind"))
            .unwrap_or("new")
            .to_owned(),
        target_session_id: target_obj
            .and_then(|t| obj_str(t, "sessionId"))
            .or_else(|| obj_str(obj, "targetSessionId"))
            .map(str::to_owned),
        execution_active: obj_bool(obj, "executionActive") == Some(true),
        last_delivered_at: last_delivery
            .and_then(|d| obj_str(d, "deliveredAt"))
            .or_else(|| obj_str(obj, "lastDeliveredAt"))
            .map(str::to_owned),
        updated_at: obj_str(obj, "updatedAt").map(str::to_owned),
    })
}

pub fn normalize_schedule_catalog(element: &Value) -> Vec<DshScheduleEntry> {
    let arr = match element {
        Value::Array(arr) => arr,
        Value::Object(obj) => match obj
            .get("items")
            .or_else(|| obj.get("tasks"))
            .and_then(Value::as_array)
        {
            Some(arr) => arr,
            None => return Vec::new(),
        },
        _ => return Vec::new(),
    };
    arr.iter().filter_map(normalize_schedule_entry).collect()
}

pub fn normalize_schedule_cleanup_count(element: &Value) -> Option<i64> {
    let obj = element.as_object()?;
    ["deleted", "deletedCount", "count"]
        .into_iter()
        .find_map(|field| obj_i64(obj, field).filter(|&n| n >= 0))
}

pub fn normalize_schedule_history(element: &Value) -> Vec<DshScheduleDelivery> {
    let arr = match element {
        Value::Array(arr) => arr,
        Value::Object(obj) => match obj
            .get("items")
            .or_else(|| obj.get("deliveries"))
            .and_then(Value::as_array)
        {
            Some(arr) => arr,
            None => return Vec::new(),
        },
        _ => return Vec::new(),
    };
    arr.iter()
        .filter_map(|el| {
            let row = el.as_object()?;
            Some(DshScheduleDelivery {
                scheduled_at: obj_str(row, "scheduledAt").unwrap_or("").to_owned(),
                delivered_at: obj_str(row, "deliveredAt").unwrap_or("").to_owned(),
                message_id: obj_str(row, "messageId").unwrap_or("").to_owned(),
                target_session_id: obj_str(row, "targetSessionId").unwrap_or("").to_owned(),
            })
        })
        .collect()
}

pub fn normalize_account_notifications(element: &Value) -> Vec<DshAccountNotification> {
    let arr = match element {
        Value::Array(arr) => arr,
        Value::Object(obj) => match obj.get("notifications").and_then(Value::as_array) {
            Some(arr) => arr,
            None => return Vec::new(),
        },
        _ => return Vec::new(),
    };
    arr.iter()
        .filter_map(|el| {
            let n = el.as_object()?;
            let id = obj_str(n, "id")?.to_owned();
            let actions = n
                .get("actions")
                .and_then(Value::as_array)
                .into_iter()
                .flatten()
                .filter_map(|a_el| {
                    let a = a_el.as_object()?;
                    let label = obj_str(a, "label")?.to_owned();
                    let target = a.get("target").and_then(Value::as_object);
                    Some(DshAccountNotificationAction {
                        label,
                        is_primary: obj_str(a, "style") == Some("primary")
                            || obj_bool(a, "isPrimary") == Some(true),
                        target_type: target
                            .and_then(|t| obj_str(t, "type"))
                            .or_else(|| obj_str(a, "targetType"))
                            .unwrap_or("dismiss")
                            .to_owned(),
                        target_url: target
                            .and_then(|t| obj_str(t, "url"))
                            .or_else(|| obj_str(a, "targetUrl"))
                            .map(str::to_owned),
                    })
                })
                .collect();
            Some(DshAccountNotification {
                id,
                title: obj_str(n, "title").unwrap_or("").to_owned(),
                body: obj_str(n, "body").unwrap_or("").to_owned(),
                created_at: obj_str(n, "createdAt").unwrap_or("").to_owned(),
                display_until: obj_str(n, "displayUntil").map(str::to_owned),
                actions,
            })
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn normalizes_plugin_operation_mcp_probe_and_settings() {
        let receipt = json!({
            "result": {
                "application": "restart-required",
                "restart": { "reason": "native-module" }
            }
        });
        let op = normalize_plugin_operation_result(&receipt);
        assert!(op.applied);
        assert!(op.restart_required);
        assert_eq!(op.restart_reason.as_deref(), Some("native-module"));

        let probe = normalize_mcp_probe_result(&json!({
            "ok": true,
            "serverInfo": { "name": "demo", "version": "1.2" },
            "tools": [{ "name": "ping" }]
        }));
        assert!(probe.ok);
        assert_eq!(probe.server_name.as_deref(), Some("demo"));
        assert_eq!(probe.tool_names, vec!["ping"]);

        let namespaces = normalize_settings_namespaces(&json!({
            "writable": false,
            "namespaces": [{ "ns": "mcp-manager", "revision": 3, "value": { "servers": {} } }]
        }));
        assert_eq!(namespaces.len(), 1);
        assert!(!namespaces[0].writable);
        assert_eq!(namespaces[0].revision, Some(3));
    }

    #[test]
    fn normalizes_schedules_connectors_and_notifications() {
        let entry = normalize_schedule_entry(&json!({
            "id": "s1",
            "kind": "every",
            "everySeconds": 3600,
            "title": "Hourly",
            "prompt": "check",
            "target": { "kind": "session", "sessionId": "abc" }
        }))
        .unwrap();
        assert_eq!(entry.summary, "每 1 小时");
        assert_eq!(entry.target_session_id.as_deref(), Some("abc"));
        assert_eq!(normalize_schedule_cleanup_count(&json!({ "deletedCount": 4 })), Some(4));
        assert_eq!(normalize_schedule_cleanup_count(&json!({ "deleted": -1 })), None);

        let wrapped = normalize_connector_accounts(&json!({ "accounts": [{ "key": "demo" }] }));
        let bare = normalize_connector_accounts(&json!([{ "key": "demo" }]));
        assert_eq!(wrapped, bare);
        assert_eq!(wrapped[0].package_name, "demo");

        let notes = normalize_account_notifications(&json!({
            "notifications": [{
                "id": "n1",
                "title": "Notice",
                "body": "Body",
                "actions": [{ "label": "Open", "style": "primary", "target": { "type": "url", "url": "https://example.com" } }]
            }]
        }));
        assert_eq!(notes.len(), 1);
        assert!(notes[0].actions[0].is_primary);
        assert_eq!(notes[0].actions[0].target_url.as_deref(), Some("https://example.com"));
    }
}
