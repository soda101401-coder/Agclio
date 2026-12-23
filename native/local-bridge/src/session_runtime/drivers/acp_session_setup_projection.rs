//! ACP initial session options, commands and model projection.

use super::{AcpDriver, project_acp_update};
use crate::session_runtime::types::{SessionDelta, SessionKey};
use serde_json::{Map, Value, json};

impl AcpDriver {
    pub(super) fn apply_session_setup_response(&self, key: &SessionKey, result: &Value) {
        if let Some(options) = result.get("configOptions").filter(|v| v.is_array()) {
            project_acp_update(
                &self.store,
                key,
                &json!({ "sessionUpdate": "config_option_update", "configOptions": options }),
            );
        }
        if let Some(commands) = result.get("availableCommands").filter(|v| v.is_array()) {
            project_acp_update(
                &self.store,
                key,
                &json!({ "sessionUpdate": "available_commands_update", "availableCommands": commands }),
            );
        }
        if let Some(modes) = result.get("modes") {
            let mut patch = Map::new();
            patch.insert("modes".into(), modes.clone());
            if let Some(cur) = modes["currentModeId"].as_str() {
                patch.insert("currentMode".into(), Value::String(cur.to_owned()));
            }
            self.store.apply_delta(key, SessionDelta::NativeExtPatched { patch: Value::Object(patch) });
        }
        if let Some(models) = result.get("models") {
            self.store.apply_delta(
                key,
                SessionDelta::NativeExtPatched { patch: json!({ "models": models }) },
            );
        }
    }
}
