//! ACP initial session options, commands, model projection, and offline panel cache.

use super::{AcpDriver, project_acp_update};
use crate::{
    services::storage::write_json_atomic,
    session_runtime::types::{
        ConfigOption, SessionDelta, SessionKey, SessionSnapshot, SlashCommand, now_ms,
    },
};
use serde::{Deserialize, Serialize};
use serde_json::{Map, Value, json};
use std::{fs, path::PathBuf};

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct AcpPanelCache {
    #[serde(default)]
    config_options: Vec<ConfigOption>,
    #[serde(default)]
    slash_commands: Vec<SlashCommand>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    modes: Option<Value>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    models: Option<Value>,
    #[serde(default)]
    updated_at_ms: i64,
}

impl AcpDriver {
    fn panel_cache_path(&self, profile: &str) -> Option<PathBuf> {
        let home = self.home_dir.as_deref()?;
        let safe_profile = profile.trim();
        if safe_profile.is_empty()
            || safe_profile.contains("..")
            || safe_profile.contains('/')
            || safe_profile.contains('\\')
        {
            return None;
        }
        Some(
            home.join("agent-data")
                .join("profiles")
                .join(safe_profile)
                .join("acp_panel_cache.json"),
        )
    }

    fn load_panel_cache(&self, profile: &str) -> Option<AcpPanelCache> {
        let path = self.panel_cache_path(profile)?;
        let raw = fs::read_to_string(path).ok()?;
        serde_json::from_str::<AcpPanelCache>(&raw).ok()
    }

    fn save_panel_cache_from_snapshot(&self, key: &SessionKey) {
        let Some(path) = self.panel_cache_path(&key.profile) else {
            return;
        };
        let Some(snap) = self.store.snapshot(key) else {
            return;
        };
        let mut cache = self.load_panel_cache(&key.profile).unwrap_or_default();
        let mut changed = false;
        if !snap.config_options.is_empty() {
            cache.config_options = snap.config_options;
            changed = true;
        }
        if !snap.slash_commands.is_empty() {
            cache.slash_commands = snap.slash_commands;
            changed = true;
        }
        if let Some(modes) = snap.native_ext.get("modes").filter(|v| !v.is_null()) {
            cache.modes = Some(modes.clone());
            changed = true;
        }
        if let Some(models) = snap.native_ext.get("models").filter(|v| !v.is_null()) {
            cache.models = Some(models.clone());
            changed = true;
        }
        if !changed {
            return;
        }
        cache.updated_at_ms = now_ms();
        if let Some(parent) = path.parent() {
            let _ = fs::create_dir_all(parent);
        }
        let _ = write_json_atomic(&path, &cache);
    }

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
            self.store.apply_delta(
                key,
                SessionDelta::NativeExtPatched {
                    patch: Value::Object(patch),
                },
            );
        }
        if let Some(models) = result.get("models") {
            self.store.apply_delta(
                key,
                SessionDelta::NativeExtPatched {
                    patch: json!({ "models": models }),
                },
            );
        }
        self.save_panel_cache_from_snapshot(key);
    }

    /// Hydrates a cold/offline ACP snapshot with cached panel metadata (config options,
    /// slash commands, modes, and models) and re-overlays any staged `pendingConfig`
    /// so user selections made while sleeping always take precedence.
    pub(super) fn hydrate_panel_from_cache(&self, snapshot: &mut SessionSnapshot) {
        let Some(cache) = self.load_panel_cache(&snapshot.key.profile) else {
            return;
        };
        if snapshot.config_options.is_empty() && !cache.config_options.is_empty() {
            snapshot.config_options = cache.config_options;
        }
        if snapshot.slash_commands.is_empty() && !cache.slash_commands.is_empty() {
            snapshot.slash_commands = cache.slash_commands;
        }
        if cache.modes.is_some() || cache.models.is_some() {
            if !snapshot.native_ext.is_object() {
                snapshot.native_ext = json!({});
            }
            if let Some(ext) = snapshot.native_ext.as_object_mut() {
                if let Some(modes) = cache.modes {
                    if ext.get("modes").is_none_or(Value::is_null) {
                        if ext.get("currentMode").is_none_or(Value::is_null) {
                            if let Some(cur) = modes["currentModeId"].as_str() {
                                ext.insert("currentMode".into(), Value::String(cur.to_owned()));
                            }
                        }
                        ext.insert("modes".into(), modes);
                    }
                }
                if let Some(models) = cache.models {
                    if ext.get("models").is_none_or(Value::is_null) {
                        ext.insert("models".into(), models);
                    }
                }
            }
        }
        // Re-overlay any offline-staged pendingConfig onto hydrated panel options.
        if let Some(pending) = snapshot
            .native_ext
            .get("pendingConfig")
            .and_then(Value::as_object)
            .cloned()
        {
            if let Some(mode_id) = pending.get("modeId").and_then(Value::as_str) {
                if let Some(ext) = snapshot.native_ext.as_object_mut() {
                    ext.insert("currentMode".into(), Value::String(mode_id.to_owned()));
                    if let Some(modes) = ext.get_mut("modes").and_then(Value::as_object_mut) {
                        modes.insert("currentModeId".into(), Value::String(mode_id.to_owned()));
                    }
                }
            }
            if let Some(model_id) = pending.get("modelId").and_then(Value::as_str) {
                if let Some(opt) = snapshot
                    .config_options
                    .iter_mut()
                    .find(|o| o.category == "model" || o.id == "model")
                {
                    opt.value = Value::String(model_id.to_owned());
                }
                if let Some(ext) = snapshot.native_ext.as_object_mut() {
                    if let Some(models) = ext.get_mut("models").and_then(Value::as_object_mut) {
                        models.insert("currentModelId".into(), Value::String(model_id.to_owned()));
                    }
                }
            }
            if let Some(opts_map) = pending.get("configOptions").and_then(Value::as_object) {
                for (cid, val) in opts_map {
                    if let Some(opt) = snapshot.config_options.iter_mut().find(|o| o.id == *cid) {
                        opt.value = val.clone();
                    }
                }
            }
        }
    }
}
