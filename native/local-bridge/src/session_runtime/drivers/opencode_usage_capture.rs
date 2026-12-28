//! Live OpenCode v2 accounting, local to the one owned native SSE subscription.
use super::usage_sample;
use crate::services::usage_ledger::{
    period_meter::{Consent, NativeScope, Observation, Outcome},
    period_store,
};
use serde_json::Value;
use std::{collections::BTreeMap, path::PathBuf};

const MAX_IN_FLIGHT: usize = 128;

struct Started {
    native: Value,
    consent: Consent,
}

pub(super) struct Capture {
    no_backup: PathBuf,
    profile: String,
    home: String,
    runtime: String,
    generation: String,
    opened_at_ms: i64,
    connected: bool,
    starts: BTreeMap<(String, String), Option<Started>>,
    compactions: BTreeMap<String, Option<Consent>>,
}

fn native_id(value: &Value) -> Option<&str> {
    value
        .as_str()
        .filter(|s| !s.trim().is_empty() && s.len() <= 224 && !s.chars().any(char::is_control))
}

impl Capture {
    pub(super) fn new(
        no_backup: PathBuf,
        profile: String,
        runtime: String,
        generation: String,
        home: String,
        opened_at_ms: i64,
    ) -> Self {
        Self {
            no_backup,
            profile,
            runtime,
            generation,
            home,
            opened_at_ms,
            connected: false,
            starts: BTreeMap::new(),
            compactions: BTreeMap::new(),
        }
    }

    pub(super) fn open(
        proxy: &super::OpenCodeProxy,
        profile: &str,
        generation: Option<&str>,
        opened_at_ms: i64,
    ) -> Option<Self> {
        let generation = generation?;
        let no_backup = crate::bootstrap::usage_statistics_no_backup()?;
        let (runtime, home) = proxy.device_usage_binding(profile, generation)?;
        Some(Self::new(
            no_backup,
            profile.to_owned(),
            runtime,
            generation.to_owned(),
            home,
            opened_at_ms,
        ))
    }

    pub(super) fn relevant(event: &Value) -> bool {
        matches!(
            event["type"].as_str(),
            Some(
                "server.connected"
                    | "session.step.started"
                    | "session.step.ended"
                    | "session.step.failed"
                    | "session.compaction.started"
                    | "session.compaction.ended"
                    | "session.compaction.failed"
                    | "session.execution.started"
                    | "session.execution.succeeded"
                    | "session.execution.failed"
                    | "session.execution.interrupted"
            )
        )
    }

    pub(super) fn matches_owner(&self, runtime: &str, home: &str) -> bool {
        self.runtime == runtime && self.home == home
    }

    pub(super) fn invalidate(&mut self) {
        self.starts.clear();
        self.compactions.clear();
    }

    /// The caller has already revalidated the concrete managed endpoint,
    /// physical home, profile, native session owner and generation. This
    /// function is never invoked by snapshot, REST history or reconciliation.
    pub(super) fn accept(
        &mut self,
        event: &Value,
        thread: &str,
        observed_at_ms: i64,
    ) -> std::io::Result<Option<Outcome>> {
        if event["type"] == "server.connected" {
            self.invalidate();
            self.connected = native_id(&event["data"]["stream"]).is_some()
                && native_id(&event["id"])
                    .and_then(|id| id.strip_prefix("evt_"))
                    .is_some_and(|id| !id.is_empty());
            return Ok(None);
        }
        if !self.connected {
            return Ok(None);
        }
        let Some(data) = event.get("data") else {
            return Ok(None);
        };
        if native_id(&data["sessionID"]) != Some(thread)
            || event["durable"]["aggregateID"].as_str() != Some(thread)
            || event["durable"]["version"].as_u64() != Some(1)
            || event["durable"]["seq"].as_u64().is_none()
        {
            return Ok(None);
        }
        let Some(kind) = event["type"].as_str() else {
            return Ok(None);
        };
        if matches!(
            kind,
            "session.execution.started"
                | "session.execution.succeeded"
                | "session.execution.failed"
                | "session.execution.interrupted"
        ) {
            self.starts.retain(|(session, _), _| session != thread);
            return Ok(None);
        }
        if matches!(
            kind,
            "session.compaction.started"
                | "session.compaction.ended"
                | "session.compaction.failed"
        ) {
            return self.accept_compaction(event, kind, thread, observed_at_ms);
        }
        let Some(assistant) = native_id(&data["assistantMessageID"]) else {
            return Ok(None);
        };
        let key = (thread.to_owned(), assistant.to_owned());
        match kind {
            "session.step.started" => {
                // OpenCode publishes this event lazily, potentially on first
                // output. data.started is the actual provider request dispatch
                // time, and must itself belong to the current consent epoch.
                let Some(dispatch) = data["started"].as_i64().filter(|ms| *ms > 0) else {
                    return Ok(None);
                };
                let Some(created) = event["created"].as_i64() else {
                    return Ok(None);
                };
                if dispatch < self.opened_at_ms
                    || dispatch > created
                    || created > observed_at_ms
                    || native_id(&event["id"])
                        .and_then(|s| s.strip_prefix("evt_"))
                        .is_none_or(str::is_empty)
                {
                    return Ok(None);
                }
                let consent = period_store::privacy(&self.no_backup)?.consent();
                if consent.generation == 0
                    || consent
                        .collect_since_ms
                        .is_none_or(|since| since >= dispatch || since > observed_at_ms)
                {
                    self.starts.remove(&key);
                    return Ok(None);
                }
                if let Some(existing) = self.starts.get_mut(&key) {
                    if existing
                        .as_ref()
                        .is_some_and(|old| old.native["id"] == event["id"])
                    {
                        return Ok(None); // duplicate start cannot change its consent
                    }
                    // Ambiguous overlapping start: this message remains
                    // unmeterable until its native execution boundary.
                    *existing = None;
                    return Ok(None);
                }
                if self.starts.len() >= MAX_IN_FLIGHT {
                    return Ok(None);
                }
                // Keep only the attribution and durable routing fields, not
                // arbitrary event data or any credential slot.
                let native = serde_json::json!({
                    "type": kind,
                    "id": event["id"],
                    "created": created,
                    "durable": { "aggregateID": thread, "version": 1, "seq": event["durable"]["seq"] },
                    "data": {
                        "sessionID": thread, "assistantMessageID": assistant, "started": dispatch,
                        "model": {"providerID":data["model"]["providerID"],"id":data["model"]["id"]},
                    },
                });
                self.starts.insert(key, Some(Started { native, consent }));
                Ok(None)
            }
            "session.step.ended" | "session.step.failed" => {
                let Some(Some(start)) = self.starts.get(&key) else {
                    return Ok(None);
                };
                let Some(seq) = event["durable"]["seq"].as_u64() else {
                    return Ok(None);
                };
                let Some(created) = event["created"].as_i64() else {
                    return Ok(None);
                };
                if start.native["durable"]["seq"]
                    .as_u64()
                    .is_none_or(|old| old >= seq)
                    || start.native["created"]
                        .as_i64()
                        .is_none_or(|old| old > created)
                    || created > observed_at_ms
                {
                    // A stale terminal packet is not this in-flight request.
                    return Ok(None);
                }
                let start = self
                    .starts
                    .remove(&key)
                    .flatten()
                    .expect("matched OpenCode start");
                let Some((source_id, model, occurred_at_ms, sample)) =
                    usage_sample::opencode_v2_step_usage(event, thread, Some(&start.native))
                else {
                    return Ok(None);
                };
                let fact = Observation {
                    scope: NativeScope {
                        profile: self.profile.clone(),
                        provider: "opencode".into(),
                        home: self.home.clone(),
                        instance: None,
                        account: None,
                        thread: thread.to_owned(),
                    },
                    consent_generation: start.consent.generation,
                    source_id,
                    runtime: self.runtime.clone(),
                    runtime_generation: self.generation.clone(),
                    occurred_at_ms,
                    observed_at_ms,
                    model,
                    sample,
                };
                period_store::record(&self.no_backup, fact, super::now_ms()).map(Some)
            }
            _ => Ok(None),
        }
    }

    fn accept_compaction(
        &mut self,
        event: &Value,
        kind: &str,
        thread: &str,
        observed_at_ms: i64,
    ) -> std::io::Result<Option<Outcome>> {
        let Some(created) = event["created"].as_i64().filter(|v| *v > 0) else {
            return Ok(None);
        };
        if created < self.opened_at_ms
            || created > observed_at_ms
            || native_id(&event["id"])
                .and_then(|s| s.strip_prefix("evt_"))
                .is_none_or(str::is_empty)
        {
            return Ok(None);
        }
        if kind == "session.compaction.started" {
            let consent = period_store::privacy(&self.no_backup)?.consent();
            if consent.generation == 0
                || consent
                    .collect_since_ms
                    .is_none_or(|since| since > created || since > observed_at_ms)
            {
                self.compactions.remove(thread);
                return Ok(None);
            }
            if let Some(existing) = self.compactions.get_mut(thread) {
                *existing = None;
                return Ok(None);
            }
            if self.compactions.len() >= MAX_IN_FLIGHT {
                return Ok(None);
            }
            self.compactions.insert(thread.to_owned(), Some(consent));
            return Ok(None);
        }
        let consent = match self.compactions.remove(thread) {
            Some(Some(consent)) => consent,
            Some(None) => return Ok(None),
            None => {
                let live = period_store::privacy(&self.no_backup)?.consent();
                if live.generation == 0
                    || live
                        .collect_since_ms
                        .is_none_or(|since| since > created || since > observed_at_ms)
                {
                    return Ok(None);
                }
                live
            }
        };
        let Some((source_id, model, occurred_at_ms, sample)) =
            usage_sample::opencode_v2_compaction_usage(event, thread)
        else {
            return Ok(None);
        };
        let fact = Observation {
            scope: NativeScope {
                profile: self.profile.clone(),
                provider: "opencode".into(),
                home: self.home.clone(),
                instance: None,
                account: None,
                thread: thread.to_owned(),
            },
            consent_generation: consent.generation,
            source_id,
            runtime: self.runtime.clone(),
            runtime_generation: self.generation.clone(),
            occurred_at_ms,
            observed_at_ms,
            model,
            sample,
        };
        period_store::record(&self.no_backup, fact, super::now_ms()).map(Some)
    }
}

// Only the original SSE frame reaches this path. The worker rechecks the
// exact existing owner before reading consent or persisting. No CSS/HTTP
// snapshot and no Kotlin telemetry is accepted as a native receipt.
pub(super) async fn collect_owned(
    capture: &mut Option<Capture>,
    proxy: &super::OpenCodeProxy,
    owners: &std::sync::Arc<
        std::sync::Mutex<std::collections::HashMap<super::SessionKey, super::OpenCodeOwner>>,
    >,
    store: &super::SessionStore,
    event: &Value,
    observed_at_ms: i64,
) {
    if !Capture::relevant(event) {
        return;
    }
    let Some(mut meter) = capture.take() else {
        return;
    };
    let (proxy, owners, store, event) =
        (proxy.clone(), owners.clone(), store.clone(), event.clone());
    *capture = tokio::task::spawn_blocking(move || {
        if !proxy
            .device_usage_binding(&meter.profile, &meter.generation)
            .is_some_and(|(runtime, home)| meter.matches_owner(&runtime, &home))
        {
            meter.invalidate();
            meter.connected = false;
            return meter;
        }
        if event["type"] == "server.connected" {
            let _ = meter.accept(&event, "", observed_at_ms);
            return meter;
        }
        let Some(key) = super::opencode_event_key(&meter.profile, &event) else {
            meter.invalidate();
            return meter;
        };
        let exact_owner = owners.lock().unwrap().get(&key).is_some_and(|owner| {
            owner.generation == meter.generation
                && owner.runtime_id.as_deref() == Some(meter.runtime.as_str())
        });
        if !exact_owner
            || !store
                .inspect_snapshot(&key, |s| {
                    s.native_ext["openCodeRuntimeId"].as_str() == Some(meter.runtime.as_str())
                })
                .unwrap_or(false)
        {
            meter.invalidate();
            return meter;
        }
        if meter
            .accept(&event, &key.conversation_id, observed_at_ms)
            .is_err()
        {
            // Collection is optional; don't disrupt native chat or log payloads.
            eprintln!("[opencode_usage] private native observation was not persisted");
            meter.invalidate();
        }
        meter
    })
    .await
    .ok();
}

pub(super) fn gap(capture: &mut Option<Capture>) {
    if let Some(capture) = capture.as_mut() {
        capture.invalidate();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::services::usage_ledger::period_store::{
        PreviousConsent, PrivacyChange, change_privacy, migrate_consent, visit_period,
    };
    use serde_json::json;
    use std::path::Path;

    fn fixture(now: i64, session: &str, assistant: &str, seq: u64, ended: bool) -> Value {
        let payload = if ended {
            json!({"sessionID":session,"assistantMessageID":assistant,
                "tokens":{"input":10,"output":6,"reasoning":2,"cache":{"read":3,"write":1}}})
        } else {
            json!({"sessionID":session,"assistantMessageID":assistant,
                "started":now-1,"model":{"providerID":"native","id":"model-a"},"credentialID":"not-an-account"})
        };
        json!({
            "type": if ended {"session.step.ended"} else {"session.step.started"},
            "id": format!("evt_{session}_{seq}"),
            "created": now,
            "durable": {"aggregateID":session,"version":1,"seq":seq},
            "data": payload
        })
    }

    fn handshake(c: &mut Capture) {
        c.accept(
            &json!({"type":"server.connected","id":"evt_feed","data":{"stream":"stream-id"}}),
            "",
            super::super::now_ms(),
        )
        .unwrap();
    }
    fn capture(path: &Path, profile: &str) -> Capture {
        let mut capture = Capture::new(
            path.to_owned(),
            profile.into(),
            "app:linux:debian".into(),
            "generation-a".into(),
            "dev:inode".into(),
            super::super::now_ms() - 110,
        );
        handshake(&mut capture);
        capture
    }

    fn count(path: &Path, profile: &str, since: i64, end: i64) -> usize {
        let mut count = 0;
        visit_period(path, profile, since, end, |scope, entry| {
            assert_eq!(scope.account, None);
            assert_eq!(entry.model.as_deref(), Some("native/model-a"));
            assert_eq!(entry.tokens.gross_total, Some(22));
            count += 1;
        })
        .unwrap();
        count
    }

    #[test]
    fn no_ui_two_native_steps_record_once_each_only_with_live_pair() {
        let tmp = tempfile::tempdir().unwrap();
        let path = tmp.path();
        let t = super::super::now_ms() - 100;
        migrate_consent(
            path,
            PreviousConsent {
                collection_started_at_ms: Some(t - 1),
            },
            t,
        )
        .unwrap();
        let mut c = capture(path, "work");
        let first = fixture(t + 5, "thread", "one", 1, false);
        let end = fixture(t + 6, "thread", "one", 2, true);
        assert_eq!(c.accept(&end, "thread", t + 6).unwrap(), None);
        c.accept(&first, "thread", t + 5).unwrap();
        c.accept(&first, "thread", t + 5).unwrap();
        assert_eq!(
            c.accept(&end, "thread", t + 6).unwrap(),
            Some(Outcome::Recorded)
        );
        c.accept(&end, "thread", t + 6).unwrap();
        c.accept(&fixture(t + 7, "thread", "two", 3, false), "thread", t + 7)
            .unwrap();
        assert_eq!(
            c.accept(&fixture(t + 8, "thread", "two", 4, true), "thread", t + 8)
                .unwrap(),
            Some(Outcome::Recorded)
        );
        // Simulated duplicate fresh pair/reconnection still deduplicates
        // native durable IDs in the persistent shared ledger.
        let mut again = capture(path, "work");
        again.accept(&first, "thread", t + 9).unwrap();
        assert_eq!(
            again.accept(&end, "thread", t + 10).unwrap(),
            Some(Outcome::Duplicate)
        );
        assert_eq!(count(path, "work", t, t + 90), 2);
        assert_eq!(count(path, "personal", t, t + 90), 0);
    }

    #[test]
    fn late_start_disable_clear_disconnect_and_mismatched_thread_cannot_meter() {
        let tmp = tempfile::tempdir().unwrap();
        let path = tmp.path();
        let t = super::super::now_ms() - 100;
        let initial = migrate_consent(
            path,
            PreviousConsent {
                collection_started_at_ms: Some(t - 1),
            },
            t,
        )
        .unwrap();
        let mut c = capture(path, "work");
        let mut late = fixture(t + 5, "thread", "old", 1, false);
        late["data"]["started"] = json!(t - 10);
        c.accept(&late, "thread", t + 5).unwrap();
        assert_eq!(
            c.accept(&fixture(t + 6, "thread", "old", 2, true), "thread", t + 6)
                .unwrap(),
            None
        );
        c.accept(
            &fixture(t + 7, "thread", "revoked", 3, false),
            "thread",
            t + 7,
        )
        .unwrap();
        let generation = initial.consent().generation;
        let disabled = change_privacy(path, generation, PrivacyChange::Disable, t + 9).unwrap();
        let reenabled = change_privacy(
            path,
            disabled.state.consent().generation,
            PrivacyChange::Enable,
            t + 10,
        )
        .unwrap();
        assert_eq!(
            c.accept(
                &fixture(t + 11, "thread", "revoked", 4, true),
                "thread",
                t + 11
            )
            .unwrap(),
            Some(Outcome::Declined)
        );
        let start = fixture(t + 12, "thread", "gap", 5, false);
        c.accept(&start, "thread", t + 12).unwrap();
        c.invalidate();
        assert_eq!(
            c.accept(&fixture(t + 13, "thread", "gap", 6, true), "thread", t + 13)
                .unwrap(),
            None
        );
        c.accept(
            &fixture(t + 14, "thread", "wrong", 7, false),
            "other",
            t + 14,
        )
        .unwrap();
        assert_eq!(
            c.accept(
                &fixture(t + 15, "thread", "wrong", 8, true),
                "thread",
                t + 15
            )
            .unwrap(),
            None
        );
        c.accept(
            &fixture(t + 16, "thread", "cleared", 9, false),
            "thread",
            t + 16,
        )
        .unwrap();
        change_privacy(
            path,
            reenabled.state.consent().generation,
            PrivacyChange::Clear,
            t + 17,
        )
        .unwrap();
        assert_eq!(
            c.accept(
                &fixture(t + 18, "thread", "cleared", 10, true),
                "thread",
                t + 18
            )
            .unwrap(),
            Some(Outcome::Declined)
        );
        assert_eq!(count(path, "work", t, t + 90), 0);
    }
    #[test]
    fn prior_feed_dispatch_and_ambiguous_assistant_stay_unknown() {
        let tmp = tempfile::tempdir().unwrap();
        let path = tmp.path();
        let t = super::super::now_ms() - 100;
        migrate_consent(
            path,
            PreviousConsent {
                collection_started_at_ms: Some(t - 1),
            },
            t,
        )
        .unwrap();
        let mut c = Capture::new(
            path.to_owned(),
            "work".into(),
            "runtime".into(),
            "generation-a".into(),
            "dev:inode".into(),
            t + 4,
        );
        // A newly connected SSE could receive StepStarted late at first output;
        // its actual dispatch preceded this subscription, so don't recover
        // the historical request into the local period ledger.
        // A provider-shaped frame without the native subscription handshake
        // proves no live session receipt.
        c.accept(
            &fixture(t + 6, "thread", "no-feed", 1, false),
            "thread",
            t + 6,
        )
        .unwrap();
        assert_eq!(
            c.accept(
                &fixture(t + 7, "thread", "no-feed", 2, true),
                "thread",
                t + 7
            )
            .unwrap(),
            None
        );
        handshake(&mut c);
        let prior = fixture(t + 3, "thread", "prior", 1, false);
        c.accept(&prior, "thread", t + 5).unwrap();
        assert_eq!(
            c.accept(&fixture(t + 6, "thread", "prior", 2, true), "thread", t + 6)
                .unwrap(),
            None
        );
        // Overlapping native starts using one assistant identity cannot be
        // repaired by accepting an arbitrary subsequent terminal.
        for seq in 3..=5 {
            c.accept(
                &fixture(t + 8, "thread", "ambiguous", seq, false),
                "thread",
                t + 8,
            )
            .unwrap();
        }
        assert_eq!(
            c.accept(
                &fixture(t + 9, "thread", "ambiguous", 6, true),
                "thread",
                t + 9
            )
            .unwrap(),
            None
        );
        assert_eq!(count(path, "work", t, t + 90), 0);
    }

    #[test]
    fn v2_compaction_records_once_with_model_and_respects_consent() {
        let tmp = tempfile::tempdir().unwrap();
        let path = tmp.path();
        let t = super::super::now_ms() - 10_000;
        period_store::change_privacy(path, 0, period_store::PrivacyChange::Enable, t).unwrap();
        let mut c = Capture::new(
            path.to_owned(),
            "work".into(),
            "r".into(),
            "1".into(),
            "h".into(),
            t + 1,
        );
        assert!(Capture::relevant(&json!({"type":"session.compaction.ended"})));
        c.accept(&json!({"type":"server.connected","id":"evt_connected","data":{"stream":"live"}}), "thread", t + 2).unwrap();
        let compact = json!({
            "type": "session.compaction.ended",
            "id": "evt_compact_1",
            "created": t + 5,
            "durable": { "aggregateID": "thread", "version": 1, "seq": 10 },
            "data": {
                "sessionID": "thread",
                "model": { "providerID": "openai", "id": "compact-native" },
                "tokens": { "input": 100, "output": 20, "reasoning": 5, "cache": { "read": 10, "write": 0 } },
                "cost": 0.02
            }
        });
        assert_eq!(
            c.accept(&compact, "thread", t + 6).unwrap(),
            Some(Outcome::Recorded)
        );
        assert_eq!(
            c.accept(&compact, "thread", t + 7).unwrap(),
            Some(Outcome::Duplicate)
        );
        let mut models = Vec::new();
        period_store::visit_period(path, "work", t, t + 90, |_, e| {
            models.push(e.model.clone());
        })
        .unwrap();
        assert_eq!(models, vec![Some("openai/compact-native".to_owned())]);
    }
}
