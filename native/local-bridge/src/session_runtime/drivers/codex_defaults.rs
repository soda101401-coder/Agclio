//! Agclio-owned new-chat choices backed by unified `provider_defaults.rs`
//! (with one-shot read-only migration from legacy `.agclio/codex-chat-defaults/<profile>.json`).
use super::*;
use crate::session_runtime::provider_defaults::{ProviderDefaultsEntry, ProviderDefaultsStore};
use serde::{Deserialize, Serialize};
use std::{
    collections::BTreeMap,
    io,
    path::{Path, PathBuf},
};

#[derive(Debug, Clone, Default, Deserialize, Serialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub(super) struct ChatDefaults {
    pub model: Option<String>,
    pub effort: Option<String>,
    #[serde(default)]
    pub legacy_imported: bool,
}

fn storage_error(error: io::Error) -> DriverError {
    DriverError::unavailable(format!("Codex defaults storage: {error}"))
}

fn legacy_path(root: &Path, profile: &str) -> Result<PathBuf, DriverError> {
    if !crate::session_runtime::types::valid_profile(profile) {
        return Err(DriverError::bad_request("Invalid profile"));
    }
    let mut dir = root.canonicalize().map_err(storage_error)?;
    for part in [".agclio", "codex-chat-defaults"] {
        dir.push(part);
        match std::fs::symlink_metadata(&dir) {
            Ok(m) if m.is_dir() => {}
            Err(e) if e.kind() == io::ErrorKind::NotFound => {}
            Ok(_) => return Err(DriverError::bad_request("Invalid defaults directory")),
            Err(e) => return Err(storage_error(e)),
        }
    }
    let file = dir.join(format!("{profile}.json"));
    match std::fs::symlink_metadata(&file) {
        Ok(m) if m.is_file() && m.len() <= 1024 * 1024 => {}
        Err(e) if e.kind() == io::ErrorKind::NotFound => {}
        Ok(_) => return Err(DriverError::bad_request("Invalid defaults file")),
        Err(e) => return Err(storage_error(e)),
    }
    Ok(file)
}

fn read_legacy_entry(root: &Path, profile: &str, legacy_runtime: &str) -> Result<Option<ChatDefaults>, DriverError> {
    let file = legacy_path(root, profile)?;
    let bytes = match std::fs::read(&file) {
        Ok(bytes) => bytes,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(None),
        Err(e) => return Err(storage_error(e)),
    };
    let mut table: BTreeMap<String, ChatDefaults> = serde_json::from_slice(&bytes)
        .map_err(|_| DriverError::unavailable("Codex defaults file is unreadable"))?;
    Ok(table.remove(legacy_runtime))
}

fn selected(v: &Value) -> Result<Option<String>, DriverError> {
    if v.is_null() {
        return Ok(None);
    }
    let raw = v
        .as_str()
        .ok_or_else(|| DriverError::bad_request("Model or effort must be a string"))?
        .trim();
    if raw.len() > 256 || raw.chars().any(char::is_control) {
        return Err(DriverError::bad_request("Invalid model or effort identifier"));
    }
    Ok((!raw.is_empty()).then(|| raw.to_owned()))
}

fn merge(defaults: &mut ChatDefaults, action: &str, params: &Value) -> Result<(), DriverError> {
    match action {
        "chat/defaults/read" => {}
        "chat/defaults/update" => {
            if let Some(v) = params.get("model") {
                defaults.model = selected(v)?;
            }
            if let Some(v) = params.get("effort") {
                defaults.effort = selected(v)?;
            }
        }
        "chat/defaults/importAndroidLegacy" => {
            if !defaults.legacy_imported {
                if defaults.model.is_none() {
                    defaults.model = selected(&params["model"])?;
                }
                if defaults.effort.is_none() {
                    defaults.effort = selected(&params["effort"])?;
                }
                defaults.legacy_imported = true;
            }
        }
        _ => return Err(DriverError::bad_request("Unknown defaults action")),
    }
    Ok(())
}

fn project_from_entry(entry: &ProviderDefaultsEntry) -> ChatDefaults {
    let effort = ProviderDefaultsStore::effective_model_option(entry, "effort")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned);
    ChatDefaults {
        model: entry.model.clone(),
        effort,
        legacy_imported: entry.legacy_imported,
    }
}

// The old file was profile/runtime scoped but its effort was global. Fill only
// missing defaults, never overwrite a chosen model or that model's effort.
fn migrate_legacy(entry: &mut ProviderDefaultsEntry, legacy: Option<&ChatDefaults>) {
    if entry.codex_legacy_migrated {
        return;
    }
    if let Some(legacy) = legacy {
        if entry.model_config_id.is_none() && entry.model.is_none() {
            if let Some(model) = legacy.model.clone() {
                entry.model_config_id = Some("model".into());
                entry.model = Some(model);
            }
        }
        if let Some(effort) = legacy.effort.as_deref() {
            if !entry.options.contains_key("effort") {
                if let Some(model) = legacy.model.as_deref() {
                    entry.model_options.entry(model.to_owned()).or_default()
                        .entry("effort".to_owned()).or_insert_with(|| json!(effort));
                } else {
                    entry.options.insert("effort".to_owned(), json!(effort));
                }
            }
        }
        entry.legacy_imported |= legacy.legacy_imported;
    }
    entry.codex_legacy_migrated = true;
}

fn set_effort(entry: &mut ProviderDefaultsEntry, effort: Option<&str>) {
    if let Some(model) = entry.model.clone() {
        let opts = entry.model_options.entry(model).or_default();
        match effort {
            Some(effort) => { opts.insert("effort".into(), json!(effort)); }
            // A model-specific clear must not fall back to a previously saved global value.
            None if entry.options.contains_key("effort") => { opts.insert("effort".into(), Value::Null); }
            None => { opts.remove("effort"); }
        }
    } else if let Some(effort) = effort {
        entry.options.insert("effort".into(), json!(effort));
    } else {
        entry.options.remove("effort");
    }
}

fn apply_action(entry: &mut ProviderDefaultsEntry, action: &str, params: &Value) -> Result<(), DriverError> {
    let before = project_from_entry(entry);
    let mut next = before.clone();
    merge(&mut next, action, params)?;
    let update = action == "chat/defaults/update";
    let import = action == "chat/defaults/importAndroidLegacy" && !before.legacy_imported;
    if (update && params.get("model").is_some()) || (import && before.model.is_none() && next.model.is_some()) {
        entry.model_config_id = Some("model".into());
        entry.model = next.model.clone();
    }
    if (update && params.get("effort").is_some()) || (import && before.effort.is_none() && next.effort.is_some()) {
        set_effort(entry, next.effort.as_deref());
    }
    entry.legacy_imported = next.legacy_imported;
    Ok(())
}

impl CodexDriver {
    fn defaults_scope(&self, ctx: &DriverContext) -> Result<(&ProviderDefaultsStore, PathBuf, Option<String>, String), DriverError> {
        let store = self
            .provider_defaults
            .as_ref()
            .ok_or_else(|| DriverError::unavailable("Codex product defaults require persistent storage"))?;
        let root = self
            .store
            .sync()
            .ok_or_else(|| DriverError::unavailable("Codex product defaults require persistent storage"))?
            .home_dir()
            .clone();
        if !crate::session_runtime::types::valid_profile(&ctx.profile) {
            return Err(DriverError::bad_request("Invalid profile"));
        }
        let runtime_id = match &self.source {
            CodexSource::Hosted(host) => {
                let native = self.resolve_codex(ctx)?;
                Some(
                    host.runtime_for_generation(native.generation())
                        .ok_or_else(|| DriverError::conflict("Codex binding changed"))?,
                )
            }
            _ => None,
        };
        let legacy_key = runtime_id.clone().unwrap_or_else(|| "native".to_owned());
        Ok((store, root, runtime_id, legacy_key))
    }

    fn chat_defaults_entry(&self, ctx: &DriverContext) -> Result<Option<ProviderDefaultsEntry>, DriverError> {
        let (store, root, runtime_id, legacy_key) = self.defaults_scope(ctx)?;
        let existing = store.get(&ctx.profile, ProviderId::Codex, runtime_id.as_deref());
        if existing.as_ref().is_some_and(|entry| entry.codex_legacy_migrated) {
            return Ok(existing);
        }
        let legacy = match read_legacy_entry(&root, &ctx.profile, &legacy_key) {
            Ok(legacy) => legacy,
            Err(_) if existing.is_some() => return Ok(existing),
            Err(error) => return Err(error),
        };
        if existing.is_none() && legacy.is_none() {
            return Ok(None);
        }
        let entry = store.update_codex_chat_defaults(&ctx.profile, runtime_id.as_deref(), |entry, _| {
            let before = entry.clone();
            migrate_legacy(entry, legacy.as_ref());
            Ok(before != *entry)
        }).map_err(DriverError::unavailable)?;
        Ok(Some(entry))
    }

    pub(super) fn chat_defaults(&self, ctx: &DriverContext) -> Result<ChatDefaults, DriverError> {
        Ok(self.chat_defaults_entry(ctx)?.as_ref().map(project_from_entry).unwrap_or_default())
    }

    pub(super) fn chat_defaults_action(
        &self,
        ctx: &DriverContext,
        action: &str,
        params: &Value,
    ) -> Result<Value, DriverError> {
        let (store, root, runtime_id, legacy_key) = self.defaults_scope(ctx)?;
        let existing = store.get(&ctx.profile, ProviderId::Codex, runtime_id.as_deref());
        let legacy_seed = if existing.as_ref().is_none_or(|entry| !entry.codex_legacy_migrated) {
            match read_legacy_entry(&root, &ctx.profile, &legacy_key) {
                Ok(legacy) => legacy,
                Err(_) if existing.is_some() => None,
                Err(error) => return Err(error),
            }
        } else {
            None
        };
        let mut merge_err: Option<DriverError> = None;
        let entry = store.update_codex_chat_defaults(&ctx.profile, runtime_id.as_deref(), |entry, existed| {
            let before = entry.clone();
            if existed || legacy_seed.is_some() || action != "chat/defaults/read" {
                migrate_legacy(entry, legacy_seed.as_ref());
            }
            if let Err(err) = apply_action(entry, action, params) {
                merge_err = Some(err);
                return Ok(false);
            }
            Ok(before != *entry)
        }).map_err(DriverError::unavailable)?;
        if let Some(err) = merge_err {
            return Err(err);
        }
        serde_json::to_value(project_from_entry(&entry))
            .map_err(|_| DriverError::internal("Cannot encode chat defaults"))
    }

    pub(super) async fn native_model_catalog(
        &self,
        ctx: &DriverContext,
        provider: Option<&str>,
    ) -> Result<Vec<Value>, DriverError> {
        let mut models = Vec::new();
        let mut cursor = None::<String>;
        let mut seen = HashSet::new();
        loop {
            let mut params = json!({"limit": 100});
            if let Some(token) = cursor.as_ref() {
                params["cursor"] = json!(token);
            }
            if let Some(provider) = provider {
                params["modelProvider"] = json!(provider);
            }
            let reply = self.rpc(ctx, "model/list", params, Duration::from_secs(30)).await?;
            let body = extract_rpc_result(&reply)?;
            let rows = body["data"]
                .as_array()
                .ok_or_else(|| DriverError::internal("Invalid Codex model catalog"))?;
            models.extend(
                rows.iter()
                    .filter(|m| codex_model_slug(m).is_some())
                    .cloned(),
            );
            cursor = body["nextCursor"]
                .as_str()
                .filter(|s| !s.is_empty() && *s != "null")
                .map(str::to_owned);
            if let Some(token) = cursor.as_ref() {
                if !seen.insert(token.clone()) {
                    return Err(DriverError::internal("Repeated Codex model cursor"));
                }
            } else {
                break;
            }
        }
        Ok(models)
    }

    pub(super) async fn apply_chat_defaults(
        &self,
        ctx: &DriverContext,
        params: &mut Value,
    ) -> Result<(), DriverError> {
        let explicit_model = params["model"]
            .as_str()
            .or_else(|| params["config"]["model"].as_str())
            .filter(|s| !s.is_empty())
            .map(str::to_owned);
        let explicit_effort = params.get("effort").is_some()
            || params.get("reasoningEffort").is_some()
            || params["config"].get("model_reasoning_effort").is_some();
        if explicit_model.is_some() && explicit_effort {
            return Ok(());
        }
        let Ok(Some(entry)) = self.chat_defaults_entry(ctx) else {
            return Ok(());
        };
        let selected_model = explicit_model.as_deref().or(entry.model.as_deref());
        let Some(model) = selected_model else { return Ok(()); };
        let saved_effort = entry.model_options.get(model)
            .and_then(|options| options.get("effort"))
            .or_else(|| entry.options.get("effort"))
            .and_then(Value::as_str);
        if explicit_model.is_some() && saved_effort.is_none() {
            return Ok(());
        }
        let models = self
            .native_model_catalog(ctx, params["modelProvider"].as_str())
            .await?;
        let selected = models.iter().find(|m| codex_model_slug(m)==Some(model) && m["hidden"] != true)
            .or_else(|| models.iter().find(|m| m["id"] == model && m["hidden"] != true));
        let Some(selected) = selected else {
            return Ok(());
        };
        if explicit_model.is_none() {
            params["model"] = json!(codex_model_slug(selected));
        }
        if !explicit_effort {
            if let Some(effort) = saved_effort.filter(|e| {
                selected["supportedReasoningEfforts"]
                    .as_array()
                    .is_some_and(|rows| {
                        rows.iter()
                            .any(|r| r["reasoningEffort"].as_str() == Some(*e))
                    })
            }) {
                if params["config"].is_null() {
                    params["config"] = json!({});
                }
                if params["config"].is_object() {
                    params["config"]["model_reasoning_effort"] = json!(effort);
                }
            }
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn legacy_import_is_once_and_never_imports_permissions() {
        let mut d = ChatDefaults::default();
        merge(&mut d, "chat/defaults/update", &json!({"model": "current"})).unwrap();
        merge(
            &mut d,
            "chat/defaults/importAndroidLegacy",
            &json!({"model": "old", "effort": "high", "permissionMode": "full"}),
        )
        .unwrap();
        assert_eq!(d.model.as_deref(), Some("current"));
        assert_eq!(d.effort.as_deref(), Some("high"));
        merge(
            &mut d,
            "chat/defaults/importAndroidLegacy",
            &json!({"effort": "low"}),
        )
        .unwrap();
        assert_eq!(d.effort.as_deref(), Some("high"));
        assert!(serde_json::to_value(d).unwrap().get("permissionMode").is_none());
    }

    #[test]
    fn converges_with_provider_defaults_and_migrates_legacy_file_once() {
        let dir = tempfile::tempdir().unwrap();
        let legacy_dir = dir.path().join(".agclio").join("codex-chat-defaults");
        std::fs::create_dir_all(&legacy_dir).unwrap();
        std::fs::write(
            legacy_dir.join("default.json"),
            serde_json::to_vec(&json!({
                "native": { "model": "gpt-5.4", "effort": "medium", "legacyImported": true }
            }))
            .unwrap(),
        )
        .unwrap();

        let shared_defaults = ProviderDefaultsStore::with_home_dir(dir.path().to_owned());
        let handler: MockRpcFn = Arc::new(|_, _| json!({"success": true, "result": {}}));
        let driver = CodexDriver::new(
            CodexSource::Mock(handler, None),
            SessionStore::with_home_dir(dir.path().to_owned()),
        )
        .with_provider_defaults(shared_defaults.clone());
        let ctx = DriverContext {
            profile: "default".into(),
            ..Default::default()
        };

        // First read migrates legacy file into shared ProviderDefaultsStore
        let migrated = driver.chat_defaults(&ctx).unwrap();
        assert_eq!(migrated.model.as_deref(), Some("gpt-5.4"));
        assert_eq!(migrated.effort.as_deref(), Some("medium"));
        assert!(migrated.legacy_imported);

        let unified = shared_defaults.get("default", ProviderId::Codex, None).unwrap();
        assert_eq!(unified.model.as_deref(), Some("gpt-5.4"));
        assert!(unified.legacy_imported);

        // Clearing effort via chat/defaults/update reflects immediately in shared store
        let updated = driver
            .chat_defaults_action(&ctx, "chat/defaults/update", &json!({"effort": null}))
            .unwrap();
        assert!(updated["effort"].is_null());
        let after = shared_defaults.get("default", ProviderId::Codex, None).unwrap();
        assert!(ProviderDefaultsStore::effective_model_option(&after, "effort").is_none());
    }
    #[tokio::test]
    async fn shared_model_switch_preserves_per_model_effort_and_explicit_send_never_probes() {
        let dir = tempfile::tempdir().unwrap();
        let shared = ProviderDefaultsStore::with_home_dir(dir.path().to_owned());
        shared.upsert_option("default", ProviderId::Codex, None, "model", json!("A"), None, None).unwrap();
        shared.upsert_option("default", ProviderId::Codex, None, "effort", json!("high"), Some("A"), None).unwrap();
        shared.upsert_option("default", ProviderId::Codex, None, "effort", json!("low"), Some("B"), None).unwrap();
        let handler: MockRpcFn = Arc::new(|_, _| panic!("explicit model and effort must not probe"));
        let driver = CodexDriver::new(CodexSource::Mock(handler, None), SessionStore::with_home_dir(dir.path().to_owned()))
            .with_provider_defaults(shared.clone());
        let ctx = DriverContext { profile: "default".into(), ..Default::default() };
        let switched = driver.chat_defaults_action(&ctx, "chat/defaults/update", &json!({"model":"B"})).unwrap();
        assert_eq!(switched["effort"], "low");
        let saved = shared.get("default", ProviderId::Codex, None).unwrap();
        assert_eq!(saved.model_options["A"]["effort"], "high");
        assert_eq!(saved.model_options["B"]["effort"], "low");
        let mut explicit = json!({"model":"B", "effort":"low"});
        driver.apply_chat_defaults(&ctx, &mut explicit).await.unwrap();
        assert_eq!(explicit["effort"], "low");
        let loaded = ProviderDefaultsStore::with_home_dir(dir.path().to_owned())
            .get("default", ProviderId::Codex, None).unwrap();
        assert_eq!(loaded.model_options, saved.model_options);
    }

    #[test]
    fn shared_permission_row_migrates_missing_legacy_model_and_effort_once() {
        let dir = tempfile::tempdir().unwrap();
        let legacy_dir = dir.path().join(".agclio").join("codex-chat-defaults");
        std::fs::create_dir_all(&legacy_dir).unwrap();
        std::fs::write(legacy_dir.join("default.json"),
            serde_json::to_vec(&json!({"native":{"model":"A","effort":"medium","legacyImported":true}})).unwrap()).unwrap();
        let shared = ProviderDefaultsStore::with_home_dir(dir.path().to_owned());
        shared.upsert_option("default", ProviderId::Codex, None, "approvalPolicy", json!("on-request"), None, None).unwrap();
        let handler: MockRpcFn = Arc::new(|_, _| panic!("migration must not probe"));
        let driver = CodexDriver::new(CodexSource::Mock(handler, None), SessionStore::with_home_dir(dir.path().to_owned()))
            .with_provider_defaults(shared.clone());
        let ctx = DriverContext { profile: "default".into(), ..Default::default() };
        let migrated = driver.chat_defaults(&ctx).unwrap();
        assert_eq!(migrated.model.as_deref(), Some("A"));
        assert_eq!(migrated.effort.as_deref(), Some("medium"));
        let stored = shared.get("default", ProviderId::Codex, None).unwrap();
        assert_eq!(stored.options["approvalPolicy"], "on-request");
        assert!(stored.codex_legacy_migrated);
        driver.chat_defaults_action(&ctx, "chat/defaults/update", &json!({"effort":null})).unwrap();
        assert!(driver.chat_defaults(&ctx).unwrap().effort.is_none());
        let loaded = ProviderDefaultsStore::with_home_dir(dir.path().to_owned())
            .get("default", ProviderId::Codex, None).unwrap();
        assert!(loaded.codex_legacy_migrated);
        assert!(ProviderDefaultsStore::effective_model_option(&loaded, "effort").is_none());
    }

}
