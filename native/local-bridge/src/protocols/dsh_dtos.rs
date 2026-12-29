//! Canonical DSH extension, account, settings, schedule, connector, and runtime
//! DTOs and wire normalizers. Single source of truth migrated from Kotlin
//! `protocol/dsh/DshExtensionsProtocol*.kt`.

mod account_and_automation;
mod account_state;
mod agent_configuration;
mod extensions;
mod model_catalog;

pub use account_and_automation::*;
pub use account_state::*;
pub use agent_configuration::*;
pub use extensions::*;
pub use model_catalog::*;

use super::obj_str;
use serde::{Deserialize, Serialize};
use serde_json::{Map, Value};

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

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DshGoalState {
    pub id: String,
    pub revision: i64,
    pub objective: String,
    pub phase: String,
    pub activation: Option<String>,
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
    fn native_plugin_change_receipts_preserve_application_and_recovery() {
        let applied = normalize_plugin_operation_result(&json!({"changed":false,"application":"applied","stage":"enable","target":"demo"}));
        assert!(applied.applied);
        let failed = normalize_plugin_operation_result(&json!({"changed":true,"application":"failed","stage":"enable","target":"demo","error":{"code":"operation-error","diagnostic":"Host could not load bundle"}}));
        assert!(!failed.applied);
        assert_eq!(failed.error_message.as_deref(),Some("Host could not load bundle"));
        for application in ["cancelled", "overridden", "future-state"] {
            assert!(!normalize_plugin_operation_result(&json!({"changed":true,"application":application,"stage":"install","target":"demo"})).applied);
        }
        let restored = normalize_plugin_operation_result(&json!({"from":"1.0.0","to":"2.0.0","step":"install","result":{"changed":false,"application":"failed","error":{"code":"operation-error","diagnostic":"Target install failed"}},"restore":{"application":"applied"}}));
        assert!(!restored.applied);
        assert_eq!(restored.error_message.as_deref(),Some("Target install failed"));
        let restart = normalize_plugin_operation_result(&json!({"result":{"application":"restart-required","restartReason":"package-moved"}}));
        assert!(restart.applied && restart.restart_required);
        assert_eq!(restart.restart_reason.as_deref(),Some("package-moved"));
        assert!(normalize_plugin_operation_result(&json!({"status":"OK"})).applied);
        assert!(!normalize_plugin_operation_result(&json!({"applied":false})).applied);
        assert!(!normalize_plugin_operation_result(&json!({"error":{"code":"denied","message":"Refused"}})).applied);
        assert!(normalize_plugin_operation_result(&json!({"applied":true,"restart":{"reason":"legacy"}})).restart_required);
        assert!(normalize_plugin_operation_result(&Value::Null).applied);
    }

    #[test]
    fn native_probe_and_namespace_legacy_forms_are_normalized_in_rust() {
        let native = normalize_mcp_probe_result(&json!({"ok":true,"serverInfo":{"name":"test","version":"1"},"toolNames":["lookup","ping"],"closeConfirmed":true}));
        assert_eq!(native.tool_names, vec!["lookup","ping"]);
        assert_eq!(native.server_name.as_deref(),Some("test"));
        assert!(normalize_mcp_probe_result(&json!({"ok":true,"toolNames":[],"tools":["old"]})).tool_names.is_empty());
        assert_eq!(normalize_mcp_probe_result(&json!({"status":"ok","tools":["old",{"name":"legacy"}]})).tool_names,vec!["old","legacy"]);
        let rows=json!([{"ns":"agent-loop","value":{"maxParallelToolCalls":10}},{"ns":"web","value":{},"writable":true},{"ns":"subagent","value":{},"writable":false}]);
        for (catalog,expected) in [(json!({"writable":false,"namespaces":rows}),vec![false,false,false]),(json!({"writable":true,"namespaces":rows}),vec![true,true,false]),(json!({"namespaces":rows}),vec![true,true,false]),(json!({"writable":false,"items":rows}),vec![false,false,false]),(rows,vec![true,true,false])] {
            assert_eq!(normalize_settings_namespaces(&catalog).into_iter().map(|r|r.writable).collect::<Vec<_>>(),expected);
        }
        assert_eq!(normalize_settings_namespace(&json!({"namespace":"llm-pi-ai","revision":8,"value":{}})).unwrap().revision,Some(8));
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
