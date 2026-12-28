//! Meter only newly accepted Claude stdout, never replays or UI projections.
use crate::services::usage_ledger::{
    period_meter::{NativeScope, Observation},
    period_store,
};
use crate::session_runtime::{
    drivers::claude_projection::usage_sample::claude_result_usage, types::now_ms,
};
use serde_json::Value;
use std::{
    collections::{BTreeMap, BTreeSet},
    fs,
    os::unix::fs::MetadataExt,
    path::{Path, PathBuf},
};

const MAX_NATIVE_RESULTS: usize = 16384;

pub(super) struct Binding {
    no_backup: PathBuf,
    home: PathBuf,
    inode: (u64, u64),
    scope: NativeScope,
    runtime: String,
}

impl Binding {
    pub(super) fn prove(
        files: &Path,
        no_backup: PathBuf,
        host_config: &Path,
        guest_config: &str,
        transcript: &Path,
        runtime: &str,
        thread: &str,
    ) -> Option<Self> {
        let profiles = files.join("agent-data/profiles");
        let relative = host_config.strip_prefix(&profiles).ok()?;
        let profile = relative.parent()?.to_str()?;
        if !crate::services::storage::shared_profile(profile)
            || profile.contains('/')
            || relative.file_name()?.to_str()? != "claude"
            || host_config.canonicalize().ok()?.as_path() != host_config
            || transcript.canonicalize().ok()?.as_path() != transcript
            || transcript.parent() != Some(host_config.join("projects").as_path())
        {
            return None;
        }
        let expected_guest = if runtime == "app:termux" {
            host_config.to_str()?.to_owned()
        } else if runtime.starts_with("app:linux:") {
            format!("/opt/agclio/agent-data/profiles/{profile}/claude")
        } else {
            return None;
        };
        if guest_config != expected_guest {
            return None;
        }
        let metadata = fs::metadata(host_config).ok()?;
        if !metadata.is_dir() {
            return None;
        }
        Some(Self {
            no_backup,
            home: host_config.to_owned(),
            inode: (metadata.dev(), metadata.ino()),
            scope: NativeScope {
                profile: profile.to_owned(),
                provider: "claude".into(),
                home: format!("android:agent-data/profiles/{profile}/claude"),
                instance: None,
                account: None,
                thread: thread.to_owned(),
            },
            runtime: runtime.to_owned(),
        })
    }

    fn home_matches(&self) -> bool {
        self.home.canonicalize().ok().as_ref() == Some(&self.home)
            && fs::metadata(&self.home)
                .ok()
                .is_some_and(|m| m.is_dir() && (m.dev(), m.ino()) == self.inode)
    }
}

#[derive(Default)]
pub(super) struct Meter {
    binding: Option<Binding>,
    generation: u64,
    permits: BTreeMap<String, u64>,
    active_prompt: Option<String>,
    turn_model: Option<String>,
    turn_model_ambiguous: bool,
    seen_results: BTreeSet<String>,
    fenced: bool,
}

pub(super) struct Accepted {
    no_backup: PathBuf,
    observation: Observation,
}

impl Accepted {
    pub(super) fn persist(self) {
        if period_store::record(&self.no_backup, self.observation, now_ms()).is_err() {
            eprintln!("[claude_usage] native receipt persistence unavailable");
        }
    }
}

impl Meter {
    pub(super) fn new(binding: Option<Binding>, generation: u64) -> Self {
        Self {
            binding,
            generation,
            ..Self::default()
        }
    }
    pub(super) fn fence(&mut self) {
        self.fenced = true;
        self.permits.clear();
        self.active_prompt = None;
        self.turn_model = None;
        self.turn_model_ambiguous = false;
    }

    pub(super) fn observe_assistant_model(&mut self, event: &Value) {
        if self.fenced || self.active_prompt.is_none() || event["type"] != "assistant" {
            return;
        }
        let Some(model) = event["message"]["model"]
            .as_str()
            .map(str::trim)
            .filter(|s| {
                !s.is_empty()
                    && *s != "<synthetic>"
                    && s.len() <= 256
                    && !s.chars().any(char::is_control)
            })
        else {
            return;
        };
        if self.turn_model_ambiguous {
            return;
        }
        match self.turn_model.as_deref() {
            None => self.turn_model = Some(model.to_owned()),
            Some(prev) if prev == model => {}
            Some(_) => {
                self.turn_model = None;
                self.turn_model_ambiguous = true;
            }
        }
    }
    // Called under the native admission lock, before stdin write. Never infer
    // billing consent from an arriving result after a privacy transition.
    pub(super) fn admit(&mut self, frame: &Value, initialized: bool) {
        if self.fenced || self.binding.is_none() {
            return;
        }
        if frame["type"] == "control_request"
            && frame["request"]["subtype"]
                .as_str()
                .is_some_and(|s| matches!(s, "interrupt" | "cancel" | "abort"))
        {
            self.fence();
        }
        if frame["type"] != "user" {
            return;
        }
        let Some(prompt) = frame["uuid"].as_str().filter(|p| !p.is_empty()) else {
            self.fence();
            return;
        };
        if !initialized || self.active_prompt.is_some() {
            // The result contains no prompt UUID. Do not guess across overlap;
            // native transport remains functional, only accounting is fenced.
            self.fence();
            return;
        }
        let Some(binding) = self.binding.as_ref().filter(|b| b.home_matches()) else {
            self.fence();
            return;
        };
        self.active_prompt = Some(prompt.to_owned());
        self.turn_model = None;
        self.turn_model_ambiguous = false;
        if let Ok(state) = period_store::privacy(&binding.no_backup) {
            let consent = state.consent();
            if consent.generation > 0
                && consent
                    .collect_since_ms
                    .is_some_and(|since| now_ms() >= since)
            {
                self.permits.insert(prompt.to_owned(), consent.generation);
            }
        }
    }

    pub(super) fn result(
        &mut self,
        event: &Value,
        correlated_prompt: Option<&str>,
    ) -> Option<Accepted> {
        if self.fenced || event["type"] != "result" {
            return None;
        }
        let binding = self.binding.as_ref()?;
        if !binding.home_matches() {
            self.fence();
            return None;
        }
        let sample = claude_result_usage(event, &binding.scope.thread);
        // Remember native ids even with consent off, so a delayed duplicate
        // cannot borrow another prompt's later consent.
        let id = event["uuid"]
            .as_str()
            .filter(|s| s.len() == 36 && s.bytes().all(|b| b.is_ascii_hexdigit() || b == b'-'));
        let Some(id) = id else {
            self.fence();
            return None;
        };
        let id = id.to_ascii_lowercase();
        if self.seen_results.contains(&id) {
            return None;
        }
        if self.seen_results.len() >= MAX_NATIVE_RESULTS {
            self.fence();
            return None;
        }
        self.seen_results.insert(id);
        let Some(prompt) = correlated_prompt else {
            if self.active_prompt.is_some() {
                self.fence()
            }
            return None;
        };
        if self.active_prompt.as_deref() != Some(prompt) {
            if self.active_prompt.is_some() {
                self.fence();
            }
            return None;
        }
        self.active_prompt = None;
        let observed_model = (!self.turn_model_ambiguous)
            .then(|| self.turn_model.take())
            .flatten();
        self.turn_model = None;
        self.turn_model_ambiguous = false;
        let consent_generation = self.permits.remove(prompt)?;
        let (source_id, model, occurred_at_ms, sample) = sample?;
        Some(Accepted {
            no_backup: binding.no_backup.clone(),
            observation: Observation {
                scope: binding.scope.clone(),
                consent_generation,
                source_id,
                runtime: binding.runtime.clone(),
                runtime_generation: self.generation.to_string(),
                occurred_at_ms,
                observed_at_ms: now_ms(),
                model: model.or(observed_model),
                sample,
            },
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    const THREAD: &str = "123e4567-e89b-12d3-a456-426614174000";
    const RESULT1: &str = "123e4567-e89b-12d3-a456-426614174001";
    const RESULT2: &str = "123e4567-e89b-12d3-a456-426614174002";
    fn binding(tmp: &Path) -> Binding {
        let files = tmp.join("files");
        let no_backup = tmp.join("nobackup");
        fs::create_dir(&no_backup).unwrap();
        let home = files.join("agent-data/profiles/work/claude");
        let transcript = home.join("projects/work");
        fs::create_dir_all(&transcript).unwrap();
        Binding::prove(
            &files,
            no_backup,
            &home,
            "/opt/agclio/agent-data/profiles/work/claude",
            &transcript,
            "app:linux:debian",
            THREAD,
        )
        .unwrap()
    }
    fn prompt(id: &str) -> Value {
        json!({"type":"user","uuid":id})
    }
    fn result(id: &str) -> Value {
        json!({"type":"result","uuid":id,"session_id":THREAD,"subtype":"success","usage":{"input_tokens":5,"cache_creation_input_tokens":7,"cache_read_input_tokens":9,"output_tokens":4},"total_cost_usd":122.0,"num_turns":8})
    }
    fn change(root: &Path, change: period_store::PrivacyChange) {
        let old = period_store::privacy(root).unwrap().consent();
        period_store::change_privacy(root, old.generation, change, now_ms() - 100).unwrap();
    }
    #[test]
    fn accepted_stdout_books_once_without_ui_and_clear_fences_inflight() {
        let tmp = tempfile::tempdir().unwrap();
        let b = binding(tmp.path());
        let root = b.no_backup.clone();
        change(&root, period_store::PrivacyChange::Enable);
        let mut meter = Meter::new(Some(b), 77);
        meter.admit(&prompt("turn1"), true);
        meter
            .result(&result(RESULT1), Some("turn1"))
            .unwrap()
            .persist();
        meter.admit(&prompt("turn2"), true);
        assert!(meter.result(&result(RESULT1), Some("turn2")).is_none());
        change(&root, period_store::PrivacyChange::Clear);
        meter
            .result(&result(RESULT2), Some("turn2"))
            .unwrap()
            .persist();
        let mut found = 0;
        let now = now_ms();
        period_store::visit_period(&root, "work", now - 10000, now + 10000, |_, _| found += 1)
            .unwrap();
        assert_eq!(found, 0);
        // Fresh consent generation, fresh unique native receipt.
        meter.admit(&prompt("turn3"), true);
        meter
            .result(
                &result("123e4567-e89b-12d3-a456-426614174003"),
                Some("turn3"),
            )
            .unwrap()
            .persist();
        period_store::visit_period(&root, "work", now - 10000, now + 10000, |scope, entry| {
            found += 1;
            assert_eq!(scope.profile, "work");
            assert_eq!(scope.account, None);
            assert_eq!(entry.tokens.gross_total, Some(25));
            assert_eq!(entry.requests, None);
            assert_eq!(entry.money, None);
            assert_eq!(entry.runtime_generation, "77");
        })
        .unwrap();
        assert_eq!(found, 1);
    }
    #[test]
    fn off_to_on_overlapping_prompt_and_native_cancellation_cannot_borrow_consent() {
        let tmp = tempfile::tempdir().unwrap();
        let b = binding(tmp.path());
        let root = b.no_backup.clone();
        let mut meter = Meter::new(Some(b), 1);
        meter.admit(&prompt("before"), true);
        change(&root, period_store::PrivacyChange::Enable);
        meter.admit(&prompt("after"), true);
        assert!(meter.result(&result(RESULT1), Some("after")).is_none());
        assert!(meter.fenced);
        let mut meter = Meter::default();
        meter.fence();
        assert!(meter.result(&result(RESULT2), Some("after")).is_none());
    }
    #[test]
    fn assistant_model_attributes_single_model_turn_and_rejects_synthetic_or_mixed() {
        let tmp = tempfile::tempdir().unwrap();
        let b = binding(tmp.path());
        let root = b.no_backup.clone();
        change(&root, period_store::PrivacyChange::Enable);
        let mut meter = Meter::new(Some(b), 1);

        // Single-model turn with synthetic frame ignored.
        meter.admit(&prompt("p1"), true);
        meter.observe_assistant_model(&json!({"type":"assistant","message":{"model":"<synthetic>"}}));
        meter.observe_assistant_model(&json!({"type":"assistant","message":{"model":"claude-sonnet-4-6"}}));
        let accepted = meter.result(&result(RESULT1), Some("p1")).unwrap();
        assert_eq!(accepted.observation.model.as_deref(), Some("claude-sonnet-4-6"));

        // Next turn does not leak previous model, and mixed models stay None.
        meter.admit(&prompt("p2"), true);
        meter.observe_assistant_model(&json!({"type":"assistant","message":{"model":"claude-sonnet-4-6"}}));
        meter.observe_assistant_model(&json!({"type":"assistant","message":{"model":"claude-opus-4-6"}}));
        let accepted2 = meter.result(&result(RESULT2), Some("p2")).unwrap();
        assert_eq!(accepted2.observation.model, None);
    }
}
