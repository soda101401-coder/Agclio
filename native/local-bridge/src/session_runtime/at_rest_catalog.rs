//! Profile-isolated, Rust-owned persistent At-Rest control catalog.
//!
//! Stores non-secret `ProviderControlCatalog` snapshots (models, config options,
//! modes, permission profiles, service tiers) atomically on disk under:
//! `<home>/agent-data/profiles/<profile>/at_rest_controls/<scope_key>.json`
//!
//! Enables instant 0-process UI rendering and configuration when CLI runtimes
//! are cold/asleep, while tracking freshness (`fresh` vs `cached`) and optional
//! binary fingerprints for targeted invalidation. Zero SQLite.

use super::inventory_receipt::{self, Revision};
use super::types::{now_ms, valid_profile, ProviderControlCatalog, ProviderId};
use crate::services::storage::write_json_atomic;
use serde::{Deserialize, Serialize};
use std::{
    collections::{hash_map::DefaultHasher, HashMap},
    fs,
    hash::{Hash, Hasher},
    path::PathBuf,
    sync::{Arc, RwLock},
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
    home_dir: Option<PathBuf>,
}

impl AtRestControlCatalog {
    pub fn new() -> Self {
        Self::default()
    }

    /// Loads previously persisted control catalogs from disk into memory.
    /// Spawns zero CLI processes.
    pub fn with_home_dir(home_dir: PathBuf) -> Self {
        let mut loaded = HashMap::new();
        let profiles_root = home_dir.join("agent-data").join("profiles");
        if let Ok(profiles) = fs::read_dir(&profiles_root) {
            for profile_entry in profiles.flatten() {
                let controls_dir = profile_entry.path().join("at_rest_controls");
                let Ok(files) = fs::read_dir(&controls_dir) else {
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
                    let Ok(entry) = serde_json::from_slice::<PersistedControlEntry>(&bytes) else {
                        continue;
                    };
                    if entry.schema_version != SCHEMA_VERSION || !valid_profile(&entry.profile) {
                        continue;
                    }
                    let key = (
                        entry.profile.clone(),
                        entry.provider,
                        entry.runtime_id.clone(),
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
        let key = (profile.to_owned(), provider, runtime_id.map(str::to_owned), scope.map(str::to_owned));
        let revision = self.inventory_revision(profile, provider, runtime_id).ok()?;
        {
            let guard = self.entries.read().unwrap_or_else(|e| e.into_inner());
            if let Some(hit) = guard.get(&key) {
                return (hit.inventory_revision == revision).then(|| hit.clone());
            }
        }
        // Lazy disk fallback in case a file was written externally or after startup.
        let path = self.entry_path(profile, provider, runtime_id, scope)?;
        let bytes = fs::read(path).ok()?;
        let entry = serde_json::from_slice::<PersistedControlEntry>(&bytes).ok()?;
        if entry.schema_version != SCHEMA_VERSION || entry.profile != profile || entry.provider != provider
            || entry.runtime_id.as_deref() != runtime_id || entry.scope.as_deref() != scope || entry.inventory_revision != revision {
            return None;
        }
        let mut guard = self.entries.write().unwrap_or_else(|e| e.into_inner());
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
        let entry = PersistedControlEntry {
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
            guard.insert(key, entry.clone());
        }
        if let Some(path) = self.entry_path(profile, entry.provider, runtime_id, scope) {
            let _ = write_json_atomic(&path, &entry);
        }
        (self.inventory_revision(profile, entry.provider, runtime_id) == Ok(entry.inventory_revision.clone())).then_some(entry)
    }

    pub fn invalidate(&self, profile: &str, provider: ProviderId, runtime_id: Option<&str>) {
        let mut guard = self.entries.write().unwrap_or_else(|e| e.into_inner());
        guard.retain(|(p, id, rt, _), _| p != profile || *id != provider || rt.as_deref() != runtime_id);
        if let Some(base) = self.entry_path(profile, provider, runtime_id, None) {
            let _ = fs::remove_file(&base);
            if let (Some(dir), Some(stem)) = (base.parent(), base.file_stem().and_then(|s| s.to_str())) {
                if let Ok(files) = fs::read_dir(dir) {
                    let prefix = format!("{stem}.scope-");
                    for file in files.flatten() {
                        if file.file_name().to_str().is_some_and(|n| n.starts_with(&prefix) && n.ends_with(".json")) {
                            let _ = fs::remove_file(file.path());
                        }
                    }
                }
            }
        }
    }

    fn entry_path(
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
        let mut filename = scope_filename(provider, runtime_id);
        if let Some(scope) = scope { filename.push_str(&format!(".scope-{scope}")); }
        Some(
            home.join("agent-data")
                .join("profiles")
                .join(profile)
                .join("at_rest_controls")
                .join(format!("{filename}.json")),
        )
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
}
