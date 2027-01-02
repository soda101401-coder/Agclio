//! Profile- and runtime-isolated persistent user default controls per provider.
//!
//! Stores non-secret user defaults (selected model, provider-wide options such as permission/mode,
//! and model-scoped options such as reasoning effort/variant/speed) atomically on disk under:
//! `<home>/agent-data/profiles/<profile>/provider_defaults/<scope_key>.json`
//!
//! Works with zero CLI processes running so draft panels, new sessions, and settings share a
//! single Rust-owned source of truth.

use super::at_rest_catalog::{model_control_known, scope_filename, selected_catalog_model};
use super::draft_controls;
use super::types::{now_ms, valid_profile, ConfigOption, ProviderControlCatalog, ProviderId};
use crate::services::storage::write_json_atomic;
use serde::{Deserialize, Serialize};
use serde_json::{json, Map, Value};
use std::{
    collections::{BTreeMap, HashMap},
    fs,
    path::PathBuf,
    sync::{Arc, RwLock},
};

const SCHEMA_VERSION: u32 = 1;

type DefaultsKey = (String, ProviderId, Option<String>, Option<String>);

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ProviderDefaultsEntry {
    pub schema_version: u32,
    pub profile: String,
    pub provider: ProviderId,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub runtime_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub scope: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub model_config_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub model: Option<String>,
    #[serde(default)]
    pub options: BTreeMap<String, Value>,
    #[serde(default)]
    pub model_options: BTreeMap<String, BTreeMap<String, Value>>,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub legacy_imported: bool,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub codex_legacy_migrated: bool,
    pub updated_at_ms: i64,
}

#[derive(Clone, Default)]
pub struct ProviderDefaultsStore {
    entries: Arc<RwLock<HashMap<DefaultsKey, ProviderDefaultsEntry>>>,
    home_dir: Option<PathBuf>,
}

fn normalize_runtime_id(runtime_id: Option<&str>) -> Option<String> {
    runtime_id
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned)
}

pub(crate) fn is_model_scoped_option(config_id: &str) -> bool {
    matches!(
        config_id,
        "effort"
            | "reasoningEffort"
            | "variant"
            | "thinking"
            | "thinking_budget"
            | "thinkingOptionId"
            | "serviceTier"
            | "fast_mode"
    )
}

fn choice_matches_value(choice: &Value, candidate: &Value) -> bool {
    if choice == candidate {
        return true;
    }
    let Some(obj) = choice.as_object() else {
        return false;
    };
    obj.get("value").is_some_and(|v| v == candidate)
        || obj.get("id").is_some_and(|v| v == candidate)
        || obj.get("native").is_some_and(|v| v == candidate)
        || obj.get("options").and_then(Value::as_array).is_some_and(|rows|rows.iter().any(|row|choice_matches_value(row,candidate)))
}

fn option_allows_value(option: &ConfigOption, candidate: &Value) -> bool {
    if option.choices.is_empty() {
        return candidate.is_boolean()
            || candidate.is_string()
            || candidate.is_number()
            || candidate.is_null();
    }
    option
        .choices
        .iter()
        .any(|choice| choice_matches_value(choice, candidate))
}

fn is_valid_control_value(value: &Value) -> bool {
    value.is_string() || value.is_boolean() || value.is_number() || value.is_null()
}

fn is_supported_draft_control(provider: ProviderId, id: &str) -> bool {
    match provider {
        ProviderId::Codex => matches!(
            id,
            "model"
                | "approvalPolicy"
                | "effort"
                | "permissionProfile"
                | "sandboxMode"
                | "collaborationMode"
                | "serviceTier"
        ),
        ProviderId::Agy => matches!(
            id,
            "model" | "autoExecutionPolicy" | "thinking" | "planningMode"
        ),
        ProviderId::Opencode => matches!(id, "model" | "agent" | "permission" | "variant"),
        ProviderId::Dsh => matches!(
            id,
            "model" | "reasoningEffort" | "permissionPreset" | "agentPreset" | "mode"
        ),
        ProviderId::Claude => matches!(
            id,
            "model" | "effort" | "thinking" | "permission_mode" | "fast_mode" | "thinking_budget"
        ),
        ProviderId::Acp => true,
    }
}

impl ProviderDefaultsStore {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn with_home_dir(home_dir: PathBuf) -> Self {
        let mut loaded = HashMap::new();
        let profiles_root = home_dir.join("agent-data").join("profiles");
        if let Ok(profiles) = fs::read_dir(&profiles_root) {
            for profile_entry in profiles.flatten() {
                let defaults_dir = profile_entry.path().join("provider_defaults");
                let Ok(files) = fs::read_dir(&defaults_dir) else {
                    continue;
                };
                for file_entry in files.flatten() {
                    let path = file_entry.path();
                    if path.extension().and_then(|e| e.to_str()) != Some("json") {
                        continue;
                    }
                    let Ok(bytes) = fs::read(&path) else {
                        continue;
                    };
                    let Ok(entry) = serde_json::from_slice::<ProviderDefaultsEntry>(&bytes) else {
                        continue;
                    };
                    if entry.schema_version != SCHEMA_VERSION || !valid_profile(&entry.profile) {
                        continue;
                    }
                    let key = (
                        entry.profile.clone(),
                        entry.provider,
                        normalize_runtime_id(entry.runtime_id.as_deref()),
                        entry.scope.clone(),
                    );
                    loaded.insert(key, entry);
                }
            }
        }
        Self {
            entries: Arc::new(RwLock::new(loaded)),
            home_dir: Some(home_dir),
        }
    }

    fn disk_path(
        &self,
        profile: &str,
        provider: ProviderId,
        runtime_id: Option<&str>,
        scope: Option<&str>,
    ) -> Option<PathBuf> {
        let home = self.home_dir.as_ref()?;
        if !valid_profile(profile) {
            return None;
        }
        Some(
            home.join("agent-data")
                .join("profiles")
                .join(profile)
                .join("provider_defaults")
                .join(format!("{}{}.json", scope_filename(provider, runtime_id), scope.map(|scope| {
                    use sha2::{Digest,Sha256}; format!("-{}",hex::encode(Sha256::digest(scope.as_bytes())))
                }).unwrap_or_default())),
        )
    }

    pub fn get(
        &self,
        profile: &str,
        provider: ProviderId,
        runtime_id: Option<&str>,
    ) -> Option<ProviderDefaultsEntry> {
        self.get_scoped(profile,provider,runtime_id,None)
    }
    pub(crate) fn get_scoped(&self,profile:&str,provider:ProviderId,runtime_id:Option<&str>,scope:Option<&str>)->Option<ProviderDefaultsEntry>{
        if provider==ProviderId::Acp && scope.is_none(){return None;}
        let key = (
            profile.to_owned(),
            provider,
            normalize_runtime_id(runtime_id), scope.map(str::to_owned),
        );
        self.entries
            .read()
            .ok()
            .and_then(|guard| guard.get(&key).cloned())
    }

    pub fn upsert_option(
        &self,
        profile: &str,
        provider: ProviderId,
        runtime_id: Option<&str>,
        config_id: &str,
        value: Value,
        model_id: Option<&str>,
        model_scoped: Option<bool>,
    ) -> Result<ProviderDefaultsEntry, String> {
        self.upsert_option_scoped(profile,provider,runtime_id,config_id,value,model_id,model_scoped,None,false)
    }
    pub(crate) fn upsert_option_scoped(&self,profile:&str,provider:ProviderId,runtime_id:Option<&str>,config_id:&str,value:Value,
        model_id:Option<&str>,model_scoped:Option<bool>,scope:Option<&str>,model_control:bool)->Result<ProviderDefaultsEntry,String>{
        if provider==ProviderId::Acp && scope.is_none(){return Err("ACP defaults require their negotiated owner".into());}
        if !valid_profile(profile) {
            return Err("Invalid profile".to_owned());
        }
        let id = config_id.trim();
        if id.is_empty() || id.len() > 128 || id.chars().any(char::is_control) {
            return Err("Invalid configId".to_owned());
        }
        if !is_valid_control_value(&value) {
            return Err(format!("Unsupported default value for {id}"));
        }
        let normalized_runtime = normalize_runtime_id(runtime_id);
        let key = (profile.to_owned(), provider, normalized_runtime.clone(), scope.map(str::to_owned));
        let entry = {
            let mut guard = self
                .entries
                .write()
                .map_err(|_| "Provider defaults lock poisoned".to_owned())?;
            let mut entry = guard.get(&key).cloned().unwrap_or_else(|| ProviderDefaultsEntry {
                    schema_version: SCHEMA_VERSION,
                    profile: profile.to_owned(),
                    provider,
                    runtime_id: normalized_runtime.clone(),
                    scope:scope.map(str::to_owned), model_config_id:None,
                    model: None,
                    options: BTreeMap::new(),
                    model_options: BTreeMap::new(),
                    legacy_imported: false,
                    codex_legacy_migrated: false,
                    updated_at_ms: now_ms(),
                });
            if id == "model" || model_control {
                entry.model_config_id=Some(id.to_owned());
                entry.model = value
                    .as_str()
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .map(str::to_owned);
            } else if model_scoped.unwrap_or_else(|| is_model_scoped_option(id)) {
                let target_model = model_id
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .map(str::to_owned)
                    .or_else(|| entry.model.clone());
                if let Some(model_key) = target_model {
                    entry
                        .model_options
                        .entry(model_key)
                        .or_default()
                        .insert(id.to_owned(), value);
                } else {
                    entry.options.insert(id.to_owned(), value);
                }
            } else {
                entry.options.insert(id.to_owned(), value);
            }
            entry.updated_at_ms = now_ms();
            if let Some(path) = self.disk_path(profile, provider, normalized_runtime.as_deref(),scope) {
                write_json_atomic(&path, &entry).map_err(|err| format!("Provider defaults storage: {err}"))?;
            }
            guard.insert(key, entry.clone());
            entry
        };
        Ok(entry)
    }

    pub(crate) fn effective_model_option<'a>(
        entry: &'a ProviderDefaultsEntry,
        option_id: &str,
    ) -> Option<&'a Value> {
        entry
            .model
            .as_deref()
            .and_then(|m| entry.model_options.get(m))
            .and_then(|opts| opts.get(option_id))
            .or_else(|| entry.options.get(option_id))
    }

    /// Atomically updates Codex chat defaults inside the unified `provider_defaults` store
    /// while preserving `legacy_imported` and propagating any disk write failure.
    pub(crate) fn update_codex_chat_defaults(
        &self,
        profile: &str,
        runtime_id: Option<&str>,
        mutate: impl FnOnce(&mut ProviderDefaultsEntry, bool) -> Result<bool, String>,
    ) -> Result<ProviderDefaultsEntry, String> {
        if !valid_profile(profile) {
            return Err("Invalid profile".to_owned());
        }
        let normalized_runtime = normalize_runtime_id(runtime_id);
        let key = (profile.to_owned(), ProviderId::Codex, normalized_runtime.clone(), None);
        let mut guard = self
            .entries
            .write()
            .map_err(|_| "Provider defaults lock poisoned".to_owned())?;
        let existed = guard.contains_key(&key);
        let mut candidate = guard.get(&key).cloned().unwrap_or_else(|| ProviderDefaultsEntry {
            schema_version: SCHEMA_VERSION,
            profile: profile.to_owned(),
            provider: ProviderId::Codex,
            runtime_id: normalized_runtime.clone(),
            scope: None,
            model_config_id: None,
            model: None,
            options: BTreeMap::new(),
            model_options: BTreeMap::new(),
            legacy_imported: false,
            codex_legacy_migrated: false,
            updated_at_ms: now_ms(),
        });
        let changed = mutate(&mut candidate, existed)?;
        if changed {
            candidate.updated_at_ms = now_ms();
            if let Some(path) = self.disk_path(profile, ProviderId::Codex, normalized_runtime.as_deref(), None) {
                write_json_atomic(&path, &candidate)
                    .map_err(|err| format!("Codex defaults storage: {err}"))?;
            }
            guard.insert(key, candidate.clone());
        }
        Ok(candidate)
    }

    /// Overlays persisted user defaults onto a draft/provider [ProviderControlCatalog],
    /// validating every persisted value against the catalog's live choices so retired
    /// models or unsupported tiers are never surfaced.
    pub fn apply_to_catalog(
        &self,
        profile: &str,
        provider: ProviderId,
        runtime_id: Option<&str>,
        catalog: &mut ProviderControlCatalog,
    ) {
        self.apply_to_catalog_scoped(profile,provider,runtime_id,catalog,None)
    }
    pub(crate) fn apply_to_catalog_scoped(&self,profile:&str,provider:ProviderId,runtime_id:Option<&str>,catalog:&mut ProviderControlCatalog,scope:Option<&str>){

        if provider == ProviderId::Agy {
            catalog.config_options.retain(|o| o.id != "thinking");
            for rows in catalog.model_bound_controls.values_mut() {
                rows.retain(|o| o.id != "thinking");
            }
        }
        // Ensure every model's precomputed bound controls carry its native default when no value is set.
        for (model, rows) in &mut catalog.model_bound_controls {
            let default_effort = catalog.model_control_meta.get(model).and_then(|m| m.default_effort.as_deref());
            if let Some(default_effort) = default_effort {
                let candidate = json!(default_effort);
                for option in rows {
                    if option.value.is_null()
                        && matches!(option.id.as_str(), "effort" | "reasoningEffort" | "variant")
                        && !option.choices.is_empty()
                        && option_allows_value(option, &candidate)
                    {
                        option.value = candidate.clone();
                    }
                }
            }
        }
        let entry = self.get_scoped(profile, provider, runtime_id,scope);
        let observed_model = selected_catalog_model(catalog);
        if let Some(entry) = entry.as_ref() {
            if let Some(saved_model) = entry.model.as_deref() {
                let candidate = json!(saved_model);
                if let Some(model_opt) = catalog.config_options.iter_mut().find(|o| entry.model_config_id.as_deref().map_or(o.id == "model" || o.category == "model", |id|o.id==id)) {
                    if option_allows_value(model_opt, &candidate) { model_opt.value = candidate; }
                }
            }
            // Every model row owns its advertised choices and its persisted default.
            for (model, rows) in &mut catalog.model_bound_controls {
                for option in rows {
                    if let Some(value) = entry.model_options.get(model).and_then(|values| values.get(&option.id)).or_else(|| entry.options.get(&option.id)) {
                        if !option.choices.is_empty() && option_allows_value(option, value) { option.value=value.clone(); }
                    }
                }
            }
        }
        let effective_model = selected_catalog_model(catalog).or_else(||entry.as_ref().and_then(|e|e.model.clone()));
        if let Some(model) = effective_model.as_deref() {
            let bound = catalog.model_bound_controls.get(model);
            if let Some(bound) = bound {
                let meta = catalog.model_control_meta.get(model);
                let changed = observed_model.as_deref() != Some(model);
                let all_bound_ids: std::collections::HashSet<_> = catalog.model_bound_controls.values().flatten().map(|o| o.id.as_str()).collect();
                catalog.config_options.retain(|o| {
                    let offered = bound.iter().any(|b| b.id == o.id && !b.choices.is_empty());
                    offered || !(model_control_known(meta, &o.id) || changed && (all_bound_ids.contains(o.id.as_str()) || matches!(o.id.as_str(),"effort"|"reasoningEffort"|"variant"|"thinking")))
                });
                for advertised in bound.iter().filter(|b| !b.choices.is_empty()) {
                    if let Some(row) = catalog.config_options.iter_mut().find(|o| o.id == advertised.id) {
                        let actual = row.value.clone();
                        *row = advertised.clone();
                        if !changed && !actual.is_null() && option_allows_value(row, &actual) { row.value = actual; }
                    } else {
                        catalog.config_options.push(advertised.clone());
                    }
                }
            }
        }
        if let Some(entry) = entry.as_ref() {
            for option in &mut catalog.config_options {
                if option.id == "model" || option.category == "model" { continue; }
                let persisted = effective_model.as_deref().and_then(|m| entry.model_options.get(m)).and_then(|opts| opts.get(&option.id)).or_else(|| entry.options.get(&option.id));
                if let Some(value) = persisted {
                    if option_allows_value(option, value) { option.value = value.clone(); }
                }
            }
        }
    }

    /// Builds a fallback control map for new-session creation and first-turn dispatch,
    /// merging only keys not already supplied explicitly by the caller.
    pub fn merge_into_draft_controls(
        &self,
        profile: &str,
        provider: ProviderId,
        runtime_id: Option<&str>,
        params: &mut Value,
    ) {
        self.merge_into_draft_controls_scoped(profile,provider,runtime_id,params,None)
    }
    pub(crate) fn merge_into_draft_controls_scoped(&self,profile:&str,provider:ProviderId,runtime_id:Option<&str>,params:&mut Value,scope:Option<&str>){
        self.merge_into_draft_controls_observed(profile,provider,runtime_id,params,scope,None)
    }

    pub(super) fn merge_into_draft_controls_observed(&self,profile:&str,provider:ProviderId,runtime_id:Option<&str>,params:&mut Value,scope:Option<&str>,catalog:Option<&ProviderControlCatalog>){
        let Some(entry)=self.get_scoped(profile,provider,runtime_id,scope) else{return;};
        let model_config_id=entry.model_config_id.as_deref().unwrap_or("model");
        let Some(root) = params.as_object_mut() else {
            return;
        };
        let explicit_model = root
            .get(draft_controls::FIELD)
            .and_then(|v| v.as_object())
            .and_then(|m| m.get(model_config_id))
            .and_then(Value::as_str)
            .or_else(|| root.get("model").and_then(Value::as_str))
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_owned);
        let effective_model = explicit_model.clone().or_else(|| entry.model.clone()).or_else(||catalog.and_then(selected_catalog_model));

        let mut merged = Map::new();
        if explicit_model.is_none() {
            if let Some(model) = entry.model.as_deref() {
                if is_supported_draft_control(provider, model_config_id) {
                    merged.insert(model_config_id.to_owned(), json!(model));
                }
            }
        }
        for (id, value) in &entry.options {
            if is_supported_draft_control(provider, id) {
                merged.insert(id.clone(), value.clone());
            }
        }
        if let Some(model_key) = effective_model.as_deref() {
            if let Some(model_opts) = entry.model_options.get(model_key) {
                for (id, value) in model_opts {
                    if is_supported_draft_control(provider, id) {
                        merged.insert(id.clone(), value.clone());
                    }
                }
            }
        }
        // This only filters inherited defaults. Explicit user intent is still sent
        // unchanged and the native provider remains the authority.
        if let Some(catalog) = catalog {
            let model_opt = effective_model.as_deref();
            let bound = model_opt.and_then(|model| catalog.model_bound_controls.get(model));
            let meta = model_opt.and_then(|model| catalog.model_control_meta.get(model));
            merged.retain(|id, value| {
                let offered = bound.and_then(|rows| rows.iter().find(|o| o.id == *id && !o.choices.is_empty()));
                if let Some(option) = offered {
                    return option_allows_value(option, value);
                }
                if model_control_known(meta, id) {
                    return false;
                }
                if let Some(option) = catalog.config_options.iter().find(|o| o.id == *id && !o.choices.is_empty()) {
                    return option_allows_value(option, value);
                }
                true
            });
        }
        if merged.is_empty() {
            return;
        }
        if let Some(existing) = root
            .get_mut(draft_controls::FIELD)
            .and_then(Value::as_object_mut)
        {
            for (id, value) in merged {
                existing.entry(id).or_insert(value);
            }
        } else {
            root.insert(draft_controls::FIELD.to_owned(), Value::Object(merged));
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::{SystemTime, UNIX_EPOCH};

    fn temp_home(name: &str) -> PathBuf {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        std::env::temp_dir().join(format!("agclio-provider-defaults-{name}-{nanos}"))
    }

    fn sample_catalog(provider: ProviderId) -> ProviderControlCatalog {
        ProviderControlCatalog {
            provider,
            config_options: vec![
                ConfigOption {
                    id: "model".into(),
                    category: "model".into(),
                    label: "Model".into(),
                    description: None,
                    control_type: Some("select".into()),
                    value: json!("gpt-5.4-mini"),
                    choices: vec![
                        json!({"id": "gpt-5.4", "label": "GPT-5.4"}),
                        json!({"id": "gpt-5.4-mini", "label": "GPT-5.4 Mini"}),
                    ],
                },
                ConfigOption {
                    id: "effort".into(),
                    category: "thought_level".into(),
                    label: "Reasoning".into(),
                    description: None,
                    control_type: Some("select".into()),
                    value: json!("medium"),
                    choices: vec![
                        json!({"id": "low", "label": "Low"}),
                        json!({"id": "medium", "label": "Medium"}),
                        json!({"id": "high", "label": "High"}),
                    ],
                },
                ConfigOption {
                    id: "approvalPolicy".into(),
                    category: "permission".into(),
                    label: "Approval".into(),
                    description: None,
                    control_type: Some("select".into()),
                    value: json!("on-request"),
                    choices: vec![
                        json!({"id": "on-request", "label": "Ask"}),
                        json!({"id": "never", "label": "Auto"}),
                    ],
                },
            ],
            native_ext: Value::Null,
            model_bound_controls: Default::default(),
            model_control_meta: Default::default(),
        }
    }

    #[test]
    fn acp_defaults_use_exact_owner_and_native_model_config_id() {
        let store=ProviderDefaultsStore::new();
        assert!(store.upsert_option("work",ProviderId::Acp,Some("r"),"model",json!("old"),None,None).is_err());
        store.upsert_option_scoped("work",ProviderId::Acp,Some("r"),"native-model",json!("a"),None,None,Some("a"),true).unwrap();
        store.upsert_option_scoped("work",ProviderId::Acp,Some("r"),"native-model",json!("b"),None,None,Some("b"),true).unwrap();
        assert!(store.get("work",ProviderId::Acp,Some("r")).is_none());
        assert!(store.get_scoped("work",ProviderId::Acp,Some("r"),Some("other")).is_none());
        let mut params=json!({});
        store.merge_into_draft_controls_scoped("work",ProviderId::Acp,Some("r"),&mut params,Some("a"));
        assert_eq!(params["agclioDraftControls"]["native-model"],"a");
        assert!(params["agclioDraftControls"].get("model").is_none());
        let mut params=json!({"agclioDraftControls":{"native-model":"explicit"}});
        store.merge_into_draft_controls_scoped("work",ProviderId::Acp,Some("r"),&mut params,Some("b"));
        assert_eq!(params["agclioDraftControls"]["native-model"],"explicit");
    }

    #[test]
    fn persists_and_reloads_model_and_scoped_options() {
        let home = temp_home("reload");
        let store = ProviderDefaultsStore::with_home_dir(home.clone());
        store
            .upsert_option(
                "default",
                ProviderId::Codex,
                Some("linux"),
                "model",
                json!("gpt-5.4"),
                None,
                Some(false),
            )
            .unwrap();
        store
            .upsert_option(
                "default",
                ProviderId::Codex,
                Some("linux"),
                "effort",
                json!("high"),
                Some("gpt-5.4"),
                Some(true),
            )
            .unwrap();
        store
            .upsert_option(
                "default",
                ProviderId::Codex,
                Some("linux"),
                "approvalPolicy",
                json!("never"),
                Some("gpt-5.4"),
                Some(false),
            )
            .unwrap();

        let reloaded = ProviderDefaultsStore::with_home_dir(home.clone());
        let mut catalog = sample_catalog(ProviderId::Codex);
        reloaded.apply_to_catalog("default", ProviderId::Codex, Some("linux"), &mut catalog);
        assert_eq!(catalog.config_options[0].value, json!("gpt-5.4"));
        assert_eq!(catalog.config_options[1].value, json!("high"));
        assert_eq!(catalog.config_options[2].value, json!("never"));

        // Different runtime stays isolated.
        let mut other_catalog = sample_catalog(ProviderId::Codex);
        reloaded.apply_to_catalog(
            "default",
            ProviderId::Codex,
            Some("termux"),
            &mut other_catalog,
        );
        assert_eq!(other_catalog.config_options[0].value, json!("gpt-5.4-mini"));
        let _ = fs::remove_dir_all(&home);
    }

    #[test]
    fn ignores_retired_choices_when_applying_to_catalog() {
        let store = ProviderDefaultsStore::new();
        store
            .upsert_option(
                "default",
                ProviderId::Codex,
                None,
                "model",
                json!("retired-model"),
                None,
                Some(false),
            )
            .unwrap();
        store
            .upsert_option(
                "default",
                ProviderId::Codex,
                None,
                "effort",
                json!("ultra-max"),
                Some("gpt-5.4-mini"),
                Some(true),
            )
            .unwrap();
        let mut catalog = sample_catalog(ProviderId::Codex);
        store.apply_to_catalog("default", ProviderId::Codex, None, &mut catalog);
        assert_eq!(catalog.config_options[0].value, json!("gpt-5.4-mini"));
        assert_eq!(catalog.config_options[1].value, json!("medium"));
    }

    #[test]
    fn merges_defaults_into_draft_controls_without_overriding_explicit_keys() {
        let store = ProviderDefaultsStore::new();
        store
            .upsert_option(
                "default",
                ProviderId::Codex,
                None,
                "model",
                json!("gpt-5.4"),
                None,
                Some(false),
            )
            .unwrap();
        store
            .upsert_option(
                "default",
                ProviderId::Codex,
                None,
                "effort",
                json!("high"),
                Some("gpt-5.4"),
                Some(true),
            )
            .unwrap();
        let mut params = json!({
            "agclioDraftControls": {
                "effort": "low"
            }
        });
        store.merge_into_draft_controls("default", ProviderId::Codex, None, &mut params);
        assert_eq!(params["agclioDraftControls"]["model"], json!("gpt-5.4"));
        assert_eq!(params["agclioDraftControls"]["effort"], json!("low"));
    }

    #[test]
    fn selected_model_uses_its_non_overlapping_native_effort_choices() {
        let store=ProviderDefaultsStore::new();
        let mut catalog=sample_catalog(ProviderId::Codex);
        let a="gpt-5.4-mini"; let b="gpt-5.4";
        let mut old=catalog.config_options[1].clone();
        old.value=json!("low"); old.choices=vec![json!("low")];
        let mut next=old.clone();next.value=Value::Null;next.choices=vec![json!("high")];
        catalog.config_options[1]=old.clone();
        catalog.model_bound_controls.insert(a.into(),vec![old]);
        catalog.model_bound_controls.insert(b.into(),vec![next]);
        for model in [a,b] { catalog.model_control_meta.insert(model.into(),super::super::types::ModelControlMeta{efforts_known:Some(true),..Default::default()}); }
        store.upsert_option("default",ProviderId::Codex,None,"model",json!(b),None,None).unwrap();
        store.upsert_option("default",ProviderId::Codex,None,"effort",json!("high"),Some(b),Some(true)).unwrap();
        store.apply_to_catalog("default",ProviderId::Codex,None,&mut catalog);
        let effort=catalog.config_options.iter().find(|o|o.id=="effort").unwrap();
        assert_eq!(effort.choices,vec![json!("high")]);
        assert_eq!(effort.value,json!("high"));
        assert_eq!(catalog.model_bound_controls[b][0].value,json!("high"));
        let mut params=json!({});
        store.merge_into_draft_controls("default",ProviderId::Codex,None,&mut params);
        assert_eq!(params["agclioDraftControls"]["effort"],effort.value);
    }

    #[test]
    fn explicit_unsupported_drops_only_inherited_old_effort_not_user_intent() {
        let store=ProviderDefaultsStore::new();
        let model="gpt-5.4-mini";
        store.upsert_option("default",ProviderId::Codex,None,"effort",json!("high"),Some(model),Some(true)).unwrap();
        let mut catalog=sample_catalog(ProviderId::Codex);
        catalog.model_control_meta.insert(model.into(),super::super::types::ModelControlMeta{efforts_known:Some(true),..Default::default()});
        catalog.model_bound_controls.insert(model.into(),vec![]);
        let mut params=json!({"model":model});
        store.merge_into_draft_controls_observed("default",ProviderId::Codex,None,&mut params,None,Some(&catalog));
        assert!(params["agclioDraftControls"].get("effort").is_none());
        let mut explicit=json!({"model":model,"agclioDraftControls":{"effort":"high"}});
        store.merge_into_draft_controls_observed("default",ProviderId::Codex,None,&mut explicit,None,Some(&catalog));
        assert_eq!(explicit["agclioDraftControls"]["effort"],"high");
    }

    #[test]
    fn merge_into_draft_controls_filters_retired_non_model_bound_options() {
        let store = ProviderDefaultsStore::new();
        store.upsert_option("default", ProviderId::Codex, None, "approvalPolicy", json!("retired-policy"), None, Some(false)).unwrap();
        store.upsert_option("default", ProviderId::Codex, None, "effort", json!("high"), Some("gpt-5.4-mini"), Some(true)).unwrap();
        let catalog = sample_catalog(ProviderId::Codex);
        let mut params = json!({});
        store.merge_into_draft_controls_observed("default", ProviderId::Codex, None, &mut params, None, Some(&catalog));
        assert!(params["agclioDraftControls"].get("approvalPolicy").is_none());
        assert_eq!(params["agclioDraftControls"]["effort"], json!("high"));
    }

    #[test]
    fn apply_to_catalog_backfills_model_default_effort_and_strips_agy_thinking() {
        let store = ProviderDefaultsStore::new();
        let mut codex = sample_catalog(ProviderId::Codex);
        codex.model_bound_controls.insert("gpt-5.4".into(), vec![ConfigOption {
            id: "effort".into(),
            category: "thought_level".into(),
            label: "Reasoning".into(),
            description: None,
            control_type: Some("select".into()),
            value: Value::Null,
            choices: vec![json!("low"), json!("medium"), json!("high")],
        }]);
        codex.model_control_meta.insert("gpt-5.4".into(), crate::session_runtime::types::ModelControlMeta {
            efforts_known: Some(true),
            thinking_known: None,
            default_effort: Some("medium".into()),
        });
        store.apply_to_catalog("default", ProviderId::Codex, None, &mut codex);
        assert_eq!(codex.model_bound_controls["gpt-5.4"][0].value, json!("medium"));

        let mut agy = sample_catalog(ProviderId::Agy);
        agy.config_options.push(ConfigOption {
            id: "thinking".into(),
            category: "thought_level".into(),
            label: "Thinking".into(),
            description: None,
            control_type: Some("boolean".into()),
            value: json!(true),
            choices: vec![json!(true), json!(false)],
        });
        store.apply_to_catalog("default", ProviderId::Agy, None, &mut agy);
        assert!(agy.config_options.iter().all(|o| o.id != "thinking"));
    }
}
