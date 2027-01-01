//! Profile-isolated, Rust-owned persistent At-Rest control catalog.
//!
//! Stores non-secret `ProviderControlCatalog` snapshots (models, config options,
//! modes, permission profiles, service tiers) in the profile app.sqlite3.
//! Legacy at_rest_controls JSON is imported once and never rewritten.
//!
//! Enables instant 0-process UI rendering and configuration when CLI runtimes
//! are cold/asleep, while tracking freshness (`fresh` vs `cached`) and optional
//! binary fingerprints for targeted invalidation.

use super::inventory_receipt::{self, Revision};
use super::types::{now_ms, valid_profile, ConfigOption, ModelControlMeta, ProviderControlCatalog, ProviderId};
use serde_json::Value;
#[path = "at_rest_db.rs"]
pub(super) mod db;
use serde::{Deserialize, Serialize};
use std::{
    collections::{hash_map::DefaultHasher, HashMap},
    hash::{Hash, Hasher},
    path::PathBuf,
    sync::{Arc, RwLock, atomic::{AtomicU64, Ordering}},
};

// v1 persisted catalogs could have been populated by another live session.
const SCHEMA_VERSION: u32 = 2;
const FRESH_TTL_MS: i64 = 5 * 60 * 1000;

/// Freshness state of a served At-Rest control catalog.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum CatalogFreshness {
    Fresh,
    Cached,
}

impl CatalogFreshness {
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Fresh => "fresh",
            Self::Cached => "cached",
        }
    }
}

/// Persisted per-`(profile, provider, runtime_id)` control catalog entry.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PersistedControlEntry {
    pub schema_version: u32,
    pub provider: ProviderId,
    pub profile: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub runtime_id: Option<String>,
    /// Exact workdir and account metadata stamp for launchable control projection.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    scope: Option<String>,
    pub updated_at_ms: i64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub binary_fingerprint: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    inventory_revision: Option<String>,
    pub catalog: ProviderControlCatalog,
}

impl PersistedControlEntry {
    pub fn freshness(&self, expected_fingerprint: Option<&str>) -> CatalogFreshness {
        if let Some(expected) = expected_fingerprint {
            if self.binary_fingerprint.as_deref() != Some(expected) {
                return CatalogFreshness::Cached;
            }
        }
        let age_ms = now_ms().saturating_sub(self.updated_at_ms);
        if age_ms <= FRESH_TTL_MS {
            CatalogFreshness::Fresh
        } else {
            CatalogFreshness::Cached
        }
    }
}

type ControlKey = (String, ProviderId, Option<String>, Option<String>);

/// Profile-isolated persistent catalog of provider controls & models.
#[derive(Clone, Default)]
pub struct AtRestControlCatalog {
    entries: Arc<RwLock<HashMap<ControlKey, PersistedControlEntry>>>,
    // Fences an exact disk cache miss against native publication or invalidation.
    mutations: Arc<AtomicU64>,
    home_dir: Option<PathBuf>,
}


/** The native catalog distinguishes a missing observation from a known empty capability. */
pub(super) fn model_control_known(meta: Option<&ModelControlMeta>, id: &str) -> bool {
    match id {
        "effort" | "reasoningEffort" | "variant" => meta.and_then(|m| m.efforts_known) == Some(true),
        "thinking" => meta.and_then(|m| m.thinking_known) == Some(true),
        _ => false,
    }
}

pub(super) fn selected_catalog_model(catalog: &ProviderControlCatalog) -> Option<String> {
    let model = catalog.config_options.iter().find(|o| o.id == "model" || o.category == "model")?;
    let value = model.value.as_str();
    let id = |c: &Value| c["id"].as_str().or_else(|| c["value"].as_str()).or_else(|| c.as_str()).map(str::to_owned);
    if let Some(value) = value {
        if let Some(row) = model.choices.iter().find(|c| id(c).as_deref() == Some(value)) { return id(row); }
        let mut aliases = model.choices.iter().filter(|c| c["catalogKey"].as_str() == Some(value));
        if let Some(row) = aliases.next() { if aliases.next().is_none() { return id(row); } }
        return Some(value.to_owned());
    }
    let mut defaults = model.choices.iter().filter(|c| c["isDefault"] == true || c["native"]["isDefault"] == true);
    let row = defaults.next()?;
    if defaults.next().is_none() { id(row) } else { None }
}

/// Preserve only actual prior same-model observations. A newly returned nonempty model
/// directory is authoritative for membership; an empty response is not evidence of removal.
/// A present, known-empty model capability is authoritative and retires its old row.
pub(super) fn retain_known_model_controls(catalog: &mut ProviderControlCatalog, previous: &ProviderControlCatalog, keep_draft_model: bool) {
    let selected_before = selected_catalog_model(previous);
    // DSH resolves provider groups independently. A failed group is not a
    // removal; successful groups (even empty) are authoritative for membership.
    let dsh_failures = (catalog.provider == ProviderId::Dsh).then(||catalog.native_ext["failedModelProviders"].as_array()).flatten();
    if let Some(failed) = dsh_failures {
        let is_failed = |row: &Value| row["provider"].as_str().is_some_and(|p|failed.iter().any(|v|v.as_str()==Some(p)));
        if let (Some(model),Some(prior)) = (catalog.config_options.iter_mut().find(|o|o.category=="model"),
            previous.config_options.iter().find(|o|o.category=="model")) {
            for choice in prior.choices.iter().filter(|row|is_failed(row)) {
                if !model.choices.iter().any(|row|row["id"]==choice["id"]) {
                    model.choices.push(choice.clone());
                    if let Some(id)=choice["id"].as_str() {
                        if let Some(prior_meta)=previous.model_control_meta.get(id) {
                            catalog.model_control_meta.entry(id.to_owned()).or_default().default_effort=prior_meta.default_effort.clone();
                        }
                    }
                }
            }
        }
    }
    let has_models = catalog.config_options.iter().any(|o| o.category == "model" && !o.choices.is_empty());
    if !has_models && keep_draft_model && dsh_failures.is_none() {
        if let Some(old) = previous.config_options.iter().find(|o| o.category == "model" && !o.choices.is_empty()) {
            if let Some(model) = catalog.config_options.iter_mut().find(|o| o.id == old.id) { *model = old.clone(); }
            else { catalog.config_options.insert(0, old.clone()); }
        }
    }
    let model_ids: Vec<String> = catalog.config_options.iter().filter(|o| o.category == "model")
        .flat_map(|o| &o.choices).filter_map(|c| c["id"].as_str().or_else(|| c["value"].as_str()).or_else(|| c.as_str()).map(str::to_owned)).collect();
    let diagnostics = catalog.native_ext["diagnostics"].as_array().cloned().unwrap_or_default();
    let unknown = |id: &str| diagnostics.iter().any(|d| d["control"].as_str() == Some(id));
    let mut old = previous.model_bound_controls.clone();
    // A v2 cache preceding structured metadata can still attest the selected native row.
    if let Some(model) = selected_before.as_ref() {
        let bound = old.entry(model.clone()).or_default();
        for option in &previous.config_options {
            if matches!(option.id.as_str(), "effort" | "reasoningEffort" | "variant" | "thinking") &&
                !option.choices.is_empty() && !bound.iter().any(|o| o.id == option.id) {
                bound.push(option.clone());
            }
        }
    }
    for (model, old_rows) in old {
        if !model_ids.contains(&model) && !catalog.model_bound_controls.contains_key(&model) { continue; }
        let meta = catalog.model_control_meta.entry(model.clone()).or_default();
        let rows = catalog.model_bound_controls.entry(model.clone()).or_default();
        for prior in old_rows {
            if prior.choices.is_empty() || model_control_known(Some(meta), &prior.id) { continue; }
            if !matches!(prior.id.as_str(), "effort" | "reasoningEffort" | "variant" | "thinking") && !unknown(&prior.id) { continue; }
            if rows.iter().any(|o| o.id == prior.id && !o.choices.is_empty()) { continue; }
            if let Some(row) = rows.iter_mut().find(|o| o.id == prior.id) {
                row.choices = prior.choices.clone();
                if row.value.is_null() && keep_draft_model { row.value = prior.value.clone(); }
            } else {
                rows.push(if keep_draft_model { prior } else { ConfigOption { value: Value::Null, ..prior } });
            }
            // Keep a historical observation as such; do not make a failed live
            // observation count as a newly confirmed capability.
        }
    }
    if keep_draft_model {
        let selected = selected_catalog_model(catalog);
        if selected == selected_before {
            for prior in &previous.config_options {
                if prior.choices.is_empty() || !unknown(&prior.id) { continue; }
                if !catalog.config_options.iter().any(|o| o.id == prior.id) { catalog.config_options.push(prior.clone()); }
            }
        }
    }
}

impl AtRestControlCatalog {
    pub fn new() -> Self {
        Self::default()
    }

    /// Loads previously persisted control catalogs from disk into memory.
    /// Spawns zero CLI processes.
    pub fn with_home_dir(home_dir: PathBuf) -> Self {
        let mut loaded = HashMap::new();
        for entry in db::load_profiles::<PersistedControlEntry>(&home_dir) {
            let key = (entry.profile.clone(), entry.provider, entry.runtime_id.clone(), entry.scope.clone());
            loaded.insert(key, entry);
        }
        Self {
            entries: Arc::new(RwLock::new(loaded)),
            mutations: Arc::new(AtomicU64::new(0)),
            home_dir: Some(home_dir),
        }
    }

    pub(super) fn inventory_revision(&self, profile: &str, provider: ProviderId, runtime_id: Option<&str>) -> Revision {
        inventory_receipt::revision(self.home_dir.as_deref(), profile, provider, runtime_id)
    }

    pub fn get(
        &self,
        profile: &str,
        provider: ProviderId,
        runtime_id: Option<&str>,
    ) -> Option<PersistedControlEntry> {
        self.get_scoped(profile, provider, runtime_id, None)
    }

    pub(super) fn get_scoped(
        &self, profile: &str, provider: ProviderId, runtime_id: Option<&str>, scope: Option<&str>,
    ) -> Option<PersistedControlEntry> {
        self.get_scoped_with(profile,provider,runtime_id,scope,||
            db::read_row::<PersistedControlEntry>(self.home_dir.as_ref()?,profile,provider,runtime_id,scope).ok()?)
    }

    fn get_scoped_with(
        &self, profile: &str, provider: ProviderId, runtime_id: Option<&str>, scope: Option<&str>,
        read: impl FnOnce() -> Option<PersistedControlEntry>,
    ) -> Option<PersistedControlEntry> {
        let key = (profile.to_owned(), provider, runtime_id.map(str::to_owned), scope.map(str::to_owned));
        let revision = self.inventory_revision(profile, provider, runtime_id).ok()?;
        let observed_mutations = {
            let guard = self.entries.read().unwrap_or_else(|e| e.into_inner());
            if let Some(hit) = guard.get(&key) {
                return (hit.inventory_revision == revision).then(|| hit.clone());
            }
            self.mutations.load(Ordering::Relaxed)
        };
        // Exact SQLite point lookup, no lock held during disk reads. The
        // publication fence is sampled under the same entries lock that
        // protects native updates and logout invalidation.
        let entry = read();
        let mut guard = self.entries.write().unwrap_or_else(|e| e.into_inner());
        if self.inventory_revision(profile,provider,runtime_id) != Ok(revision.clone()) {
            return None;
        }
        if let Some(hit)=guard.get(&key) {
            return (hit.inventory_revision==revision).then(||hit.clone());
        }
        if self.mutations.load(Ordering::Relaxed)!=observed_mutations {
            // A concurrent native update (possibly logout) may have removed
            // this row while SQLite was reading an earlier snapshot. A miss
            // is safe; publishing that stale observation is not.
            return None;
        }
        let entry=entry?;
        if entry.inventory_revision != revision || entry.profile!=profile || entry.provider!=provider
            || entry.runtime_id.as_deref()!=runtime_id || entry.scope.as_deref()!=scope { return None; }
        guard.insert(key, entry.clone());
        Some(entry)
    }

    #[cfg(test)]
    pub fn upsert(
        &self,
        profile: &str,
        runtime_id: Option<&str>,
        catalog: ProviderControlCatalog,
        binary_fingerprint: Option<String>,
    ) -> PersistedControlEntry {
        let revision = self.inventory_revision(profile, catalog.provider, runtime_id);
        self.upsert_observed(profile, runtime_id, catalog, binary_fingerprint, revision).unwrap()
    }

    pub(super) fn upsert_observed(&self, profile: &str, runtime_id: Option<&str>, catalog: ProviderControlCatalog,
        binary_fingerprint: Option<String>, observed: Revision) -> Option<PersistedControlEntry> {
        self.upsert_observed_scoped(profile, runtime_id, catalog, binary_fingerprint, observed, None)
    }

    pub(super) fn upsert_observed_scoped(&self, profile: &str, runtime_id: Option<&str>, catalog: ProviderControlCatalog,
        binary_fingerprint: Option<String>, observed: Revision, scope: Option<&str>) -> Option<PersistedControlEntry> {
        let revision = observed.ok()?;
        let mut entry = PersistedControlEntry {
            schema_version: SCHEMA_VERSION,
            provider: catalog.provider,
            profile: profile.to_owned(),
            runtime_id: runtime_id.map(str::to_owned),
            scope: scope.map(str::to_owned),
            updated_at_ms: now_ms(),
            binary_fingerprint,
            inventory_revision: revision.clone(),
            catalog,
        };
        let key = (
            entry.profile.clone(),
            entry.provider,
            entry.runtime_id.clone(),
            entry.scope.clone(),
        );
        {
            let mut guard = self.entries.write().unwrap_or_else(|e| e.into_inner());
            if self.inventory_revision(profile, entry.provider, runtime_id) != Ok(revision) { return None; }
            if let Some(prior) = guard.get(&key).filter(|p| p.inventory_revision == entry.inventory_revision) {
                retain_known_model_controls(&mut entry.catalog, &prior.catalog, true);
            }
            guard.insert(key, entry.clone());
            self.mutations.fetch_add(1, Ordering::Relaxed);
            // Serialise persistence with the observation update so an older write cannot replace a newer one.
            if let Some(home) = self.home_dir.as_ref() {
                if let Err(e) = db::upsert(home, &entry) { eprintln!("at-rest control persistence failed: {e}"); }
            }
        }
        (self.inventory_revision(profile, entry.provider, runtime_id) == Ok(entry.inventory_revision.clone())).then_some(entry)
    }

    pub fn invalidate(&self, profile: &str, provider: ProviderId, runtime_id: Option<&str>) {
        let mut guard = self.entries.write().unwrap_or_else(|e| e.into_inner());
        guard.retain(|(p, id, rt, _), _| p != profile || *id != provider || rt.as_deref() != runtime_id);
        self.mutations.fetch_add(1, Ordering::Relaxed);
        if let Some(home) = self.home_dir.as_ref() {
            if let Err(e) = db::invalidate::<PersistedControlEntry>(home, profile, provider, runtime_id) {
                eprintln!("at-rest control invalidation failed: {e}");
            }
        }
    }

}

impl db::Row for PersistedControlEntry {
    const KIND: &'static str = "at_rest_controls";
    fn profile(&self) -> &str { &self.profile }
    fn provider(&self) -> ProviderId { self.provider }
    fn runtime(&self) -> Option<&str> { self.runtime_id.as_deref() }
    fn scope(&self) -> Option<&str> { self.scope.as_deref() }
    fn valid(&self) -> bool { self.schema_version == SCHEMA_VERSION && self.catalog.provider == self.provider }
    fn legacy_filename(&self) -> String {
        let mut name = scope_filename(self.provider, self.runtime());
        if let Some(scope) = self.scope() { name.push_str(&format!(".scope-{scope}")); }
        format!("{name}.json")
    }
}

pub(crate) fn scope_filename(provider: ProviderId, runtime_id: Option<&str>) -> String {
    let base = provider.as_str();
    let Some(rid) = runtime_id.map(str::trim).filter(|s| !s.is_empty()) else {
        return base.to_owned();
    };
    let mut sanitized: String = rid
        .chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() || c == '_' || c == '-' {
                c
            } else {
                '_'
            }
        })
        .take(40)
        .collect();
    if sanitized.is_empty() {
        sanitized.push_str("scoped");
    }
    let mut hasher = DefaultHasher::new();
    rid.hash(&mut hasher);
    format!("{base}__{sanitized}_{:08x}", hasher.finish() as u32)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::session_runtime::types::ConfigOption;
    use serde_json::json;

    fn sample_catalog(provider: ProviderId, model: &str) -> ProviderControlCatalog {
        ProviderControlCatalog {
            provider,
            config_options: vec![ConfigOption {
                id: "model".into(),
                category: "model".into(),
                label: "Model".into(),
                description: None,
                control_type: Some("select".into()),
                value: json!(model),
                choices: vec![json!({"id": model, "label": model})],
            }],
            native_ext: json!({"models": [{"id": model}]}),
            model_bound_controls: Default::default(),
            model_control_meta: Default::default(),
        }
    }

    #[test]
    fn model_bound_controls_and_efforts_known_roundtrip() {
        use crate::session_runtime::types::ModelControlMeta;
        let dir = tempfile::tempdir().unwrap();
        let writer = AtRestControlCatalog::with_home_dir(dir.path().to_path_buf());
        let mut catalog = sample_catalog(ProviderId::Codex, "gpt-5.4");
        catalog.model_control_meta.insert(
            "gpt-5.4".into(),
            ModelControlMeta {
                efforts_known: Some(true),
                thinking_known: None,
                default_effort: Some("medium".into()),
            },
        );
        catalog.model_control_meta.insert(
            "gpt-unknown".into(),
            ModelControlMeta {
                efforts_known: Some(false),
                thinking_known: None,
                default_effort: None,
            },
        );
        catalog.model_bound_controls.insert(
            "gpt-5.4".into(),
            vec![ConfigOption {
                id: "effort".into(),
                category: "thought_level".into(),
                label: "Reasoning Effort".into(),
                description: None,
                control_type: Some("select".into()),
                value: json!("medium"),
                choices: vec![json!({"id": "low", "label": "low"}), json!({"id": "medium", "label": "medium"})],
            }],
        );
        writer.upsert("default", None, catalog, Some("fp-m1".into()));
        let reader = AtRestControlCatalog::with_home_dir(dir.path().to_path_buf());
        let loaded = reader.get("default", ProviderId::Codex, None).unwrap();
        assert_eq!(loaded.catalog.model_control_meta["gpt-5.4"].efforts_known, Some(true));
        assert_eq!(loaded.catalog.model_control_meta["gpt-5.4"].default_effort.as_deref(), Some("medium"));
        assert_eq!(loaded.catalog.model_control_meta["gpt-unknown"].efforts_known, Some(false));
        assert_eq!(loaded.catalog.model_bound_controls["gpt-5.4"].len(), 1);
        assert_eq!(loaded.catalog.model_bound_controls["gpt-5.4"][0].id, "effort");
    }

    #[test]
    fn disk_roundtrip_and_zero_process_warm_rehydrate() {
        let dir = tempfile::tempdir().unwrap();
        let writer = AtRestControlCatalog::with_home_dir(dir.path().to_path_buf());
        let saved = writer.upsert(
            "default",
            None,
            sample_catalog(ProviderId::Claude, "claude-opus-4-6"),
            Some("fp-1".into()),
        );
        assert_eq!(saved.freshness(Some("fp-1")), CatalogFreshness::Fresh);
        assert_eq!(saved.freshness(Some("fp-2")), CatalogFreshness::Cached);

        let reader = AtRestControlCatalog::with_home_dir(dir.path().to_path_buf());
        let hydrated = reader.get("default", ProviderId::Claude, None).unwrap();
        assert_eq!(hydrated.catalog, saved.catalog);
        assert_eq!(hydrated.binary_fingerprint.as_deref(), Some("fp-1"));
    }

    #[test]
    fn in_flight_disk_cache_miss_cannot_override_native_update_or_logout() {
        let dir=tempfile::tempdir().unwrap();
        let catalog=AtRestControlCatalog::with_home_dir(dir.path().to_owned());
        let stale=catalog.upsert("default",Some("rt"),sample_catalog(ProviderId::Codex,"old"),None);
        // Simulate a reader whose in-memory cache missed while another catalog
        // instance had persisted an observation.
        catalog.entries.write().unwrap().clear();
        let got=catalog.get_scoped_with("default",ProviderId::Codex,Some("rt"),None,||{
            catalog.invalidate("default",ProviderId::Codex,Some("rt"));
            Some(stale.clone())
        });
        assert!(got.is_none());
        assert!(catalog.get("default",ProviderId::Codex,Some("rt")).is_none());
        let got=catalog.get_scoped_with("default",ProviderId::Codex,Some("rt"),None,||{
            catalog.upsert("default",Some("rt"),sample_catalog(ProviderId::Codex,"new"),None);
            Some(stale)
        }).unwrap();
        assert_eq!(got.catalog.config_options[0].value,json!("new"));
        assert_eq!(catalog.get("default",ProviderId::Codex,Some("rt")).unwrap().catalog,got.catalog);
    }

    #[test]
    fn runtime_scope_isolation_and_invalidation() {
        let dir = tempfile::tempdir().unwrap();
        let catalog = AtRestControlCatalog::with_home_dir(dir.path().to_path_buf());
        catalog.upsert(
            "default",
            Some("acp:gemini"),
            sample_catalog(ProviderId::Acp, "gemini-3-pro"),
            None,
        );
        catalog.upsert(
            "default",
            Some("acp:qwen"),
            sample_catalog(ProviderId::Acp, "qwen-coder"),
            None,
        );

        let gemini = catalog.get("default", ProviderId::Acp, Some("acp:gemini")).unwrap();
        assert_eq!(gemini.catalog.config_options[0].value, json!("gemini-3-pro"));

        catalog.invalidate("default", ProviderId::Acp, Some("acp:gemini"));
        assert!(catalog.get("default", ProviderId::Acp, Some("acp:gemini")).is_none());
        assert!(catalog.get("default", ProviderId::Acp, Some("acp:qwen")).is_some());
    }
}

#[cfg(test)]
mod inventory_tests {
    use super::*;
    #[test]
    fn shared_receipt_invalidates_same_runtime_only_and_rejects_late_probe_after_restart() {
        let dir = tempfile::tempdir().unwrap();
        let cache = AtRestControlCatalog::with_home_dir(dir.path().to_path_buf());
        let a = Some("app:linux:debian");
        let b = Some("app:linux:ubuntu");
        let model = |provider| ProviderControlCatalog { provider, config_options: vec![], native_ext: serde_json::Value::Null, model_bound_controls: Default::default(), model_control_meta: Default::default() };
        for (profile, provider, runtime) in [("default", ProviderId::Codex, a),("work", ProviderId::Codex,a),("default",ProviderId::Codex,b),("default",ProviderId::Claude,a),("default",ProviderId::Codex,None)] {
            cache.upsert(profile,runtime,model(provider),None);
        }
        let old = cache.inventory_revision("default",ProviderId::Codex,a);
        inventory_receipt::publish_fixture(dir.path(),ProviderId::Codex,None,a,&"a".repeat(32));
        assert!(cache.get("default",ProviderId::Codex,a).is_none());
        assert!(cache.get("work",ProviderId::Codex,a).is_none());
        assert!(cache.get("default",ProviderId::Codex,b).is_some());
        assert!(cache.get("default",ProviderId::Claude,a).is_some());
        assert!(cache.get("default",ProviderId::Codex,None).is_some());
        assert!(cache.upsert_observed("default",a,model(ProviderId::Codex),None,old).is_none());
        let cold = AtRestControlCatalog::with_home_dir(dir.path().to_path_buf());
        assert!(cold.get("default",ProviderId::Codex,a).is_none());
        cold.upsert("default",a,model(ProviderId::Codex),None);
        assert!(AtRestControlCatalog::with_home_dir(dir.path().to_path_buf()).get("default",ProviderId::Codex,a).is_some());
    }

    #[test]
    fn partial_model_capability_keeps_same_scope_disk_choices_until_native_removes_them() {
        use crate::session_runtime::types::{ConfigOption,ModelControlMeta};
        let home=tempfile::tempdir().unwrap();
        let store=AtRestControlCatalog::with_home_dir(home.path().to_path_buf());
        let model="model-a";
        let mk=|known:bool, choices:Vec<serde_json::Value>|{
            let mut c:ProviderControlCatalog=serde_json::from_value(serde_json::json!({"provider":"codex","configOptions":[{"id":"model","category":"model","label":"Model","value":model,"choices":[{"id":model}]}]})).unwrap();
            c.model_control_meta.insert(model.into(),ModelControlMeta{efforts_known:Some(known),..Default::default()});
            let mut bound=Vec::new();
            if !choices.is_empty(){bound.push(ConfigOption{id:"effort".into(),category:"thought_level".into(),label:"Effort".into(),description:None,control_type:Some("select".into()),value:serde_json::json!("high"),choices});}
            c.model_bound_controls.insert(model.into(),bound);
            c
        };
        let rev=store.inventory_revision("default",ProviderId::Codex,Some("r"));
        store.upsert_observed_scoped("default",Some("r"),mk(true,vec![serde_json::json!("high")]),None,rev.clone(),Some("same")).unwrap();
        store.upsert_observed_scoped("default",Some("r"),mk(false,vec![]),None,rev.clone(),Some("same")).unwrap();
        let reloaded=AtRestControlCatalog::with_home_dir(home.path().to_path_buf());
        let cached=reloaded.get_scoped("default",ProviderId::Codex,Some("r"),Some("same")).unwrap();
        assert_eq!(cached.catalog.model_bound_controls[model][0].choices,vec![serde_json::json!("high")]);
        assert!(reloaded.get_scoped("default",ProviderId::Codex,Some("r"),Some("other")).is_none());
        reloaded.upsert_observed_scoped("default",Some("r"),mk(true,vec![]),None,rev,Some("same")).unwrap();
        assert!(reloaded.get_scoped("default",ProviderId::Codex,Some("r"),Some("same")).unwrap().catalog.model_bound_controls[model].is_empty());
    }
    #[test]
    fn dsh_failed_provider_retains_only_its_same_scope_models() {
        use serde_json::json;
        use crate::session_runtime::types::{ConfigOption,ModelControlMeta};
        let home=tempfile::tempdir().unwrap();
        let store=AtRestControlCatalog::with_home_dir(home.path().to_path_buf());
        let mk=|ids:&[&str], failed:Option<&[&str]>| {
            let rows:Vec<_>=ids.iter().map(|id|json!({"id":id,"provider":id.split_once(':').unwrap().0})).collect();
            let mut c:ProviderControlCatalog=serde_json::from_value(json!({"provider":"dsh","configOptions":[{"id":"model","category":"model","label":"Model","value":"a:m","choices":rows}],"nativeExt":{"failedModelProviders":failed}})).unwrap();
            for id in ids {
                c.model_bound_controls.insert((*id).to_owned(),vec![ConfigOption{id:"reasoningEffort".into(),category:"thought_level".into(),label:"Effort".into(),description:None,control_type:None,value:json!("high"),choices:vec![json!("high")]}]);
                c.model_control_meta.insert((*id).to_owned(),ModelControlMeta{efforts_known:Some(true),default_effort:Some("high".into()),..Default::default()});
            }
            c
        };
        let rev=store.inventory_revision("default",ProviderId::Dsh,Some("r"));
        store.upsert_observed_scoped("default",Some("r"),mk(&["a:m","b:m","c:old"],None),None,rev.clone(),Some("same")).unwrap();
        store.upsert_observed_scoped("default",Some("r"),mk(&["b:m"],Some(&["a"])),None,rev.clone(),Some("same")).unwrap();
        let cold=AtRestControlCatalog::with_home_dir(home.path().to_path_buf());
        let saved=cold.get_scoped("default",ProviderId::Dsh,Some("r"),Some("same")).unwrap().catalog;
        assert!(saved.config_options[0].choices.iter().any(|r|r["id"]=="a:m"));
        assert!(!saved.config_options[0].choices.iter().any(|r|r["id"]=="c:old"));
        assert_eq!(saved.model_bound_controls["a:m"][0].choices,vec![json!("high")]);
        assert_eq!(saved.model_control_meta["a:m"].efforts_known,None);
        assert!(cold.get_scoped("default",ProviderId::Dsh,Some("r"),Some("other")).is_none());
        cold.upsert_observed_scoped("default",Some("r"),mk(&[],Some(&[])),None,rev,Some("same")).unwrap();
        assert!(cold.get_scoped("default",ProviderId::Dsh,Some("r"),Some("same")).unwrap().catalog.config_options[0].choices.is_empty());
    }

}
