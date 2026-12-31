//! Private native Codex accounting capture, scoped to one live subscription.
//! This is not used by session history, ingest, UI projection, or raw transcript replay.
use super::token_receipt;
use crate::services::usage_ledger::{
    period_meter::{Consent, NativeSample, NativeScope, Observation, Outcome, TokenCounters},
    period_store,
};
use serde_json::Value;
use std::{
    collections::BTreeMap,
    fs,
    os::unix::fs::MetadataExt,
    path::{Path, PathBuf},
    sync::atomic::{AtomicU64, Ordering},
};

static FEED_IDS: AtomicU64 = AtomicU64::new(0);
const MAX_THREADS: usize = 128;

#[derive(Default)]
struct ActiveThread {
    active: Option<(String, Consent)>,
    active_model: Option<String>,
    model_ambiguous: bool,
    observed_active_usage: bool,
    model_lookup_attempted: bool,
    epoch: u64,
    ordinal: u64,
    last_touch_ms: i64,
    consent_generation: u64,
    last_absolute: Option<TokenCounters>,
}

pub(super) struct Capture {
    no_backup: PathBuf,
    profile: String,
    home: String,
    runtime: String,
    native_generation: String,
    bridge_epoch: u64,
    feed_id: u64,
    by_thread: BTreeMap<String, ActiveThread>,
}

impl Capture {
    pub(super) fn new(
        no_backup: PathBuf,
        native_home: &Path,
        profile: String,
        runtime: String,
        native_generation: u64,
        bridge_epoch: u64,
    ) -> Option<Self> {
        if native_home.canonicalize().ok()?.as_path() != native_home {
            return None;
        }
        let mounted = fs::metadata(native_home).ok()?;
        if !mounted.is_dir() {
            return None;
        }
        let home = format!("{:x}:{:x}", mounted.dev(), mounted.ino());
        Some(Self {
            no_backup,
            profile,
            home,
            runtime,
            native_generation: native_generation.to_string(),
            bridge_epoch,
            feed_id: FEED_IDS.fetch_add(1, Ordering::Relaxed),
            by_thread: BTreeMap::new(),
        })
    }

    pub(super) fn invalidate(&mut self) {
        self.feed_id = FEED_IDS.fetch_add(1, Ordering::Relaxed);
        self.by_thread.clear();
    }

    pub(super) fn relevant(data: &Value) -> bool {
        matches!(
            data["method"].as_str(),
            Some("turn/started" | "turn/completed" | "model/rerouted" | "thread/tokenUsage/updated")
        )
    }

    pub(super) fn recover_turn_model(
        &mut self, data: &Value, rollout: Option<(&crate::codex_turn_meta::RolloutPaths, &Path)>,
    ) {
        let Some(frame) = token_receipt::parse(data) else { return; };
        let Some((paths, path)) = rollout else { return; };
        let Some(state) = self.by_thread.get_mut(frame.thread) else { return; };
        if state.active.as_ref().is_none_or(|(turn, _)| turn != frame.turn)
            || state.active_model.is_some() || state.model_ambiguous || state.model_lookup_attempted {
            return;
        }
        state.model_lookup_attempted = true;
        state.active_model = paths.read_turn_model(path, frame.thread, frame.turn).ok().flatten();
    }

    /// Owner was checked by the native subscriber, before passing this actual
    /// frame here. A broadcast lag or an actual account event invalidates it.
    pub(super) fn accept(&mut self, data: &Value, observed_at_ms: i64) -> std::io::Result<Outcome> {
        let params = &data["params"];
        let Some(thread) = id(&params["threadId"]).or_else(|| id(&params["thread"]["id"])) else {
            return Ok(Outcome::Declined);
        };
        if data["method"] == "turn/started" {
            let Some(turn) = id(&params["turn"]["id"]).or_else(|| id(&params["turnId"])) else {
                return Ok(Outcome::Declined);
            };
            let consent = period_store::privacy(&self.no_backup)?.consent();
            if consent
                .collect_since_ms
                .is_none_or(|since| observed_at_ms < since)
            {
                self.by_thread.remove(thread);
                return Ok(Outcome::Declined);
            }
            if !self.by_thread.contains_key(thread) && self.by_thread.len() >= MAX_THREADS {
                if let Some(key) = self
                    .by_thread
                    .iter()
                    .min_by_key(|(_, state)| state.last_touch_ms)
                    .map(|(key, _)| key.clone())
                {
                    self.by_thread.remove(&key);
                }
            }
            let state = self.by_thread.entry(thread.to_owned()).or_default();
            if state
                .active
                .as_ref()
                .is_some_and(|(active, old)| active == turn && old.generation == consent.generation)
            {
                return Ok(Outcome::Duplicate);
            }
            if state.consent_generation != consent.generation {
                state.consent_generation = consent.generation;
                state.epoch = FEED_IDS.fetch_add(1, Ordering::Relaxed);
                state.ordinal = 0;
                state.last_absolute = None;
            }
            state.active = Some((turn.to_owned(), consent));
            state.active_model = model_id(&params["turn"]["model"])
                .or_else(|| model_id(&params["model"]))
                .map(str::to_owned);
            state.model_ambiguous = false;
            state.observed_active_usage = false;
            state.model_lookup_attempted = false;
            state.last_touch_ms = observed_at_ms;
            return Ok(Outcome::Baseline);
        }
        if data["method"] == "model/rerouted" {
            let turn = id(&params["turnId"]).or_else(|| id(&params["turn"]["id"]));
            let to_model = model_id(&params["toModel"]);
            if let (Some(turn), Some(to_model), Some(state)) =
                (turn, to_model, self.by_thread.get_mut(thread))
            {
                if state
                    .active
                    .as_ref()
                    .is_some_and(|(active_turn, _)| active_turn == turn)
                {
                    if state.active_model.as_deref().is_some_and(|prev| prev != to_model)
                        && state.observed_active_usage
                    {
                        state.model_ambiguous = true;
                        state.active_model = None;
                    } else if !state.model_ambiguous {
                        state.active_model = Some(to_model.to_owned());
                    }
                    state.last_touch_ms = observed_at_ms;
                }
            }
            return Ok(Outcome::Declined);
        }
        if data["method"] == "turn/completed" {
            let turn = id(&params["turn"]["id"]).or_else(|| id(&params["turnId"]));
            let Some(state) = self.by_thread.get_mut(thread) else {
                return Ok(Outcome::Declined);
            };
            if state
                .active
                .as_ref()
                .is_some_and(|(id, _)| Some(id.as_str()) == turn)
            {
                state.active = None;
                state.active_model = None;
                state.model_ambiguous = false;
                state.observed_active_usage = false;
                state.last_touch_ms = observed_at_ms;
            }
            return Ok(Outcome::Declined);
        }
        let Some(frame) = token_receipt::parse(data) else {
            return Ok(Outcome::Declined);
        };
        let Some(state) = self.by_thread.get_mut(frame.thread) else {
            return Ok(Outcome::Declined);
        };
        let Some((turn, consent)) = state.active.as_ref() else {
            return Ok(Outcome::Declined);
        };
        if turn != frame.turn {
            return Ok(Outcome::Declined);
        }
        if state.last_absolute == Some(frame.absolute) {
            return Ok(Outcome::Duplicate);
        }
        let Some(ordinal) = state.ordinal.checked_add(1) else {
            return Ok(Outcome::Declined);
        };
        let lineage = format!(
            "codex:{}:{}:{}",
            self.bridge_epoch, self.feed_id, state.epoch
        );
        let observation = Observation {
            scope: NativeScope {
                profile: self.profile.clone(),
                provider: "codex".into(),
                home: self.home.clone(),
                instance: None,
                account: None,
                thread: frame.thread.to_owned(),
            },
            consent_generation: consent.generation,
            source_id: frame.turn.to_owned(),
            runtime: self.runtime.clone(),
            runtime_generation: self.native_generation.clone(),
            occurred_at_ms: None,
            observed_at_ms,
            model: (!state.model_ambiguous)
                .then(|| state.active_model.clone())
                .flatten(),
            sample: NativeSample::Absolute {
                lineage,
                ordinal,
                total: frame.absolute,
                baseline_only: false,
                // A first current native turn with total==last can only have one
                // measured response; do not use last merely to fill missing deltas.
                first_live_response: ordinal == 1 && frame.last == Some(frame.absolute),
            },
        };
        let outcome = period_store::record(
            &self.no_backup,
            observation,
            crate::session_runtime::types::now_ms(),
        );
        // Loss of a durable write is an observation gap. Never sum its later
        // absolute difference on the original observed turn/window.
        if outcome.is_err() || matches!(outcome, Ok(Outcome::Declined)) {
            state.epoch = FEED_IDS.fetch_add(1, Ordering::Relaxed);
            state.ordinal = 0;
            state.active = None;
            state.active_model = None;
            state.model_ambiguous = false;
            state.observed_active_usage = false;
            state.last_absolute = None;
        } else {
            state.ordinal = ordinal;
            state.last_absolute = Some(frame.absolute);
            state.observed_active_usage = true;
            state.last_touch_ms = observed_at_ms;
        }
        outcome
    }
}

fn model_id(value: &Value) -> Option<&str> {
    id(value).map(str::trim).filter(|s| !matches!(s.to_ascii_lowercase().as_str(), "default" | "auto" | "unknown"))
}

fn id(value: &Value) -> Option<&str> {
    value
        .as_str()
        .filter(|s| !s.trim().is_empty() && s.len() <= 256 && !s.chars().any(char::is_control))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::session_runtime::types::now_ms;
    use serde_json::json;

    fn turn(thread: &str, t: &str, state: &str) -> Value {
        json!({"method":state,"params":{"threadId":thread,"turn":{"id":t}}})
    }
    fn usage(thread: &str, t: &str, cumulative: u64, last: u64) -> Value {
        let value = |input: u64| json!({"inputTokens":input,"outputTokens":10,"cachedInputTokens":5,"reasoningOutputTokens":3,"cacheWriteInputTokens":0,"totalTokens":input+10});
        json!({"method":"thread/tokenUsage/updated","params":{"threadId":thread,"turnId":t,"tokenUsage":{"modelContextWindow":5000,"total":value(cumulative),"last":value(last)}}})
    }

    #[test]
    fn same_native_input_is_collected_without_ui_and_resumed_historical_totals_are_not_added() {
        let d = tempfile::tempdir().unwrap();
        let path = d.path().canonicalize().unwrap();
        let at = now_ms().saturating_sub(10);
        period_store::migrate_consent(
            &path,
            period_store::PreviousConsent {
                collection_started_at_ms: Some(1),
            },
            at,
        )
        .unwrap();
        let mut capture =
            Capture::new(path.clone(), &path, "default".into(), "linux".into(), 1, 5).unwrap();
        assert_eq!(
            capture
                .accept(&usage("thread", "old", 500, 100), at + 1)
                .unwrap(),
            Outcome::Declined
        );
        capture
            .accept(&turn("thread", "current", "turn/started"), at + 2)
            .unwrap();
        assert_eq!(
            capture
                .accept(&usage("thread", "current", 600, 100), at + 3)
                .unwrap(),
            Outcome::Baseline
        );
        // Actual thread totals rise by input only in this fixture.
        assert_eq!(
            capture
                .accept(&usage("thread", "current", 700, 100), at + 4)
                .unwrap(),
            Outcome::Recorded
        );
        assert_eq!(
            capture
                .accept(&usage("thread", "current", 700, 100), at + 5)
                .unwrap(),
            Outcome::Duplicate
        );
        capture
            .accept(&turn("thread", "current", "turn/completed"), at + 6)
            .unwrap();
        assert_eq!(
            capture
                .accept(&usage("thread", "current", 900, 100), at + 7)
                .unwrap(),
            Outcome::Declined
        );
        let mut total = 0;
        period_store::visit_period(&path, "default", at, at + 100, |_, entry| {
            total += entry.tokens.gross_total.unwrap_or(0);
            assert!(entry.model.is_none() && entry.requests.is_none() && entry.money.is_none());
        })
        .unwrap();
        assert_eq!(total, 100);
    }

    #[test]
    fn legitimate_first_inference_counts_once_across_rebind_and_consent_revocation_fences_inflight()
    {
        let d = tempfile::tempdir().unwrap();
        let path = d.path().canonicalize().unwrap();
        let at = now_ms().saturating_sub(10);
        let p = period_store::migrate_consent(
            &path,
            period_store::PreviousConsent {
                collection_started_at_ms: Some(1),
            },
            at,
        )
        .unwrap();
        let mut capture =
            Capture::new(path.clone(), &path, "default".into(), "linux".into(), 1, 5).unwrap();
        capture
            .accept(&turn("thread", "t", "turn/started"), at + 1)
            .unwrap();
        assert_eq!(
            capture
                .accept(&usage("thread", "t", 50, 50), at + 2)
                .unwrap(),
            Outcome::Recorded
        );
        capture.invalidate();
        capture
            .accept(&turn("thread", "t", "turn/started"), at + 3)
            .unwrap();
        assert_eq!(
            capture
                .accept(&usage("thread", "t", 50, 50), at + 4)
                .unwrap(),
            Outcome::Duplicate
        );
        period_store::change_privacy(
            &path,
            p.consent().generation,
            period_store::PrivacyChange::Disable,
            at + 5,
        )
        .unwrap();
        assert_eq!(
            capture
                .accept(&usage("thread", "t", 100, 50), at + 6)
                .unwrap(),
            Outcome::Declined
        );
    }

    #[test]
    fn exact_native_rollout_context_recovers_only_the_admitted_turn_model() {
        let tmp = tempfile::tempdir().unwrap();
        let root = tmp.path();
        let home = root.join("codex");
        std::fs::create_dir_all(home.join("sessions")).unwrap();
        let path = home.join("sessions/rollout.jsonl");
        std::fs::write(&path, concat!(
            "{\"type\":\"session_meta\",\"payload\":{\"id\":\"th\"}}\n",
            "{\"type\":\"turn_context\",\"payload\":{\"turn_id\":\"prior\",\"model\":\"wrong-model\"}}\n",
            "{\"type\":\"turn_context\",\"payload\":{\"turn_id\":\"t1\",\"model\":\"gpt-5.4\"}}\n",
            "{\"type\":\"turn_context\",\"payload\":{\"turn_id\":\"next\",\"model\":\"other-model\"}}\n"
        )).unwrap();
        let paths = crate::codex_turn_meta::RolloutPaths { guest: home.clone(), host: home.clone() };
        assert_eq!(paths.read_turn_model(&path,"th","t1").unwrap().as_deref(),Some("gpt-5.4"));
        assert!(paths.read_turn_model(&path,"another-thread","t1").unwrap().is_none());
        assert!(paths.read_turn_model(&path,"th","missing").unwrap().is_none());
        let at = now_ms()-1000;
        period_store::change_privacy(root,0,period_store::PrivacyChange::Enable,at).unwrap();
        let mut capture = Capture::new(root.to_owned(),&home,"work".into(),"r".into(),1,1).unwrap();
        capture.accept(&turn("th","t1","turn/started"),at+1).unwrap();
        let sample = usage("th","t1",20,20);
        capture.recover_turn_model(&sample,Some((&paths,&path)));
        assert_eq!(capture.by_thread["th"].active_model.as_deref(),Some("gpt-5.4"));
        assert_eq!(capture.accept(&sample,at+2).unwrap(),Outcome::Recorded);
        let mut models = Vec::new();
        period_store::visit_period(root,"work",at,at+10,|_,entry|models.push(entry.model.clone())).unwrap();
        assert_eq!(models,vec![Some("gpt-5.4".to_owned())]);
        capture.accept(&turn("th","t2","turn/started"),at+3).unwrap();
        assert!(capture.by_thread["th"].active_model.is_none());
    }

    #[test]
    fn turn_model_and_reroute_attribute_codex_usage_and_clear_on_completion() {
        let tmp = tempfile::tempdir().unwrap();
        let path = tmp.path().join("nobackup");
        let home = tmp.path().join("codex");
        fs::create_dir_all(&path).unwrap();
        fs::create_dir_all(&home).unwrap();
        let home = home.canonicalize().unwrap();
        let at = now_ms() - 10_000;
        period_store::change_privacy(&path, 0, period_store::PrivacyChange::Enable, at).unwrap();
        let mut capture = Capture::new(path.clone(), &home, "work".into(), "r".into(), 1, 1).unwrap();
        assert!(Capture::relevant(&json!({"method":"model/rerouted"})));

        let start = json!({"method":"turn/started","params":{"threadId":"th","turn":{"id":"t1","model":"gpt-5.4"}}});
        assert_eq!(capture.accept(&start, at + 1).unwrap(), Outcome::Baseline);
        let reroute = json!({"method":"model/rerouted","params":{"threadId":"th","turnId":"t1","fromModel":"gpt-5.4","toModel":"gpt-5.4-mini"}});
        assert_eq!(capture.accept(&reroute, at + 2).unwrap(), Outcome::Declined);
        assert_eq!(
            capture.accept(&usage("th", "t1", 50, 50), at + 3).unwrap(),
            Outcome::Recorded
        );
        let mut models = Vec::new();
        period_store::visit_period(&path, "work", at, at + 10_000, |_, e| {
            models.push(e.model.clone());
        })
        .unwrap();
        assert_eq!(models, vec![Some("gpt-5.4-mini".to_owned())]);

        // Completion clears active model; next turn without model stays None.
        assert_eq!(capture.accept(&turn("th", "t1", "turn/completed"), at + 4).unwrap(), Outcome::Declined);
        assert_eq!(capture.accept(&turn("th", "t2", "turn/started"), at + 5).unwrap(), Outcome::Baseline);
        assert_eq!(
            capture.accept(&usage("th", "t2", 120, 70), at + 6).unwrap(),
            Outcome::Recorded
        );
        let mut models2 = Vec::new();
        period_store::visit_period(&path, "work", at, at + 10_000, |_, e| {
            models2.push(e.model.clone());
        })
        .unwrap();
        models2.sort();
        assert_eq!(models2, vec![None, Some("gpt-5.4-mini".to_owned())]);
    }

    #[test]
    fn reroute_before_first_usage_in_next_turn_is_not_ambiguous_due_to_history() {
        let tmp = tempfile::tempdir().unwrap();
        let path = tmp.path().canonicalize().unwrap();
        let at = now_ms() - 1_000;
        period_store::change_privacy(&path, 0, period_store::PrivacyChange::Enable, at).unwrap();
        let mut capture = Capture::new(path.clone(), &path, "work".into(), "r".into(), 1, 1).unwrap();
        let known_start = |t| json!({"method":"turn/started","params":{"threadId":"th","turn":{"id":t,"model":"model-a"}}});
        let reroute = |t| json!({"method":"model/rerouted","params":{"threadId":"th","turnId":t,"fromModel":"model-a","toModel":"model-b"}});
        capture.accept(&known_start("old"), at + 1).unwrap();
        assert_eq!(capture.accept(&usage("th", "old", 50, 50), at + 2).unwrap(), Outcome::Recorded);
        capture.accept(&turn("th", "old", "turn/completed"), at + 3).unwrap();

        capture.accept(&known_start("new"), at + 4).unwrap();
        capture.accept(&reroute("new"), at + 5).unwrap();
        assert_eq!(capture.accept(&usage("th", "new", 100, 50), at + 6).unwrap(), Outcome::Recorded);
        capture.accept(&turn("th", "new", "turn/completed"), at + 7).unwrap();

        capture.accept(&known_start("mixed"), at + 8).unwrap();
        assert_eq!(capture.accept(&usage("th", "mixed", 150, 50), at + 9).unwrap(), Outcome::Recorded);
        capture.accept(&reroute("mixed"), at + 10).unwrap();
        assert_eq!(capture.accept(&usage("th", "mixed", 200, 50), at + 11).unwrap(), Outcome::Recorded);

        let mut models = Vec::new();
        period_store::visit_period(&path, "work", at, at + 100, |_, entry| {
            if entry.source_id == "new" { assert_eq!(entry.model.as_deref(), Some("model-b")); }
            models.push(entry.model.clone());
        }).unwrap();
        models.sort();
        assert_eq!(models, vec![None, Some("model-a".into()), Some("model-a".into()), Some("model-b".into())]);
    }
}
