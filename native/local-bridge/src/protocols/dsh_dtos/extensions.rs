//! Plugin registries, marketplace entries, and MCP server/probe DTOs.

use super::super::dsh::localized_text;
use super::super::{obj_bool, obj_str};
use super::{non_empty_str, obj_i64};
use serde::{Deserialize, Serialize};
use serde_json::Value;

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
