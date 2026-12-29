//! Agent settings, slash commands, and provider/model configuration DTOs.

use super::super::{obj_bool, obj_str};
use super::{non_empty_str, obj_i64, string_vec};
use serde::{Deserialize, Serialize};
use serde_json::{Map, Value};
use std::collections::BTreeMap;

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

pub fn confirmed_settings_namespace(receipt: &Value, ns: &str) -> bool {
    ["ns", "namespace", "id"].iter().find_map(|name| receipt[*name].as_str()) == Some(ns)
        && receipt["revision"].as_i64().is_some_and(|rev| i32::try_from(rev).is_ok())
        && receipt["value"].is_object()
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
