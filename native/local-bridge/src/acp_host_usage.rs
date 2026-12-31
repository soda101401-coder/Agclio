//! Native ACP `period-v1` usage capture, scoped to live stdio turns.
use crate::services::usage_ledger::{
    period_meter::{Consent, NativeSample, NativeScope, Observation, TokenCounters},
    period_store,
};
use serde_json::Value;
use std::{
    collections::BTreeMap,
    path::{Path, PathBuf},
};
use tokio::sync::mpsc;

const MAX_SESSIONS: usize = 128;
const MAX_PENDING_OBSERVATIONS: usize = 256;
type PendingObservation = (PathBuf, Observation);

#[derive(Clone, Copy, PartialEq)]
enum UsageFeed { Transactions, AntigravityAbsolute }

struct ActiveTurn {
    id: String,
    consent: Consent,
    ordinal: u64,
    started_at_ms: i64,
    feed: Option<UsageFeed>,
    native_model: Option<String>,
    model_ambiguous: bool,
    last_absolute: Option<TokenCounters>,
}

#[derive(Default)]
pub(super) struct Capture {
    active: BTreeMap<(String, String, String), ActiveTurn>,
    writer: Option<mpsc::Sender<PendingObservation>>,
}

impl Capture {
    pub(super) fn begin_turn(
        &mut self,
        root: &Path,
        execution_id: &str,
        profile: &str,
        session_id: &str,
        turn_id: &str,
        now_ms: i64,
    ) {
        let key = (
            execution_id.to_owned(),
            profile.to_owned(),
            session_id.to_owned(),
        );
        let Ok(privacy) = period_store::privacy(root) else {
            self.active.remove(&key);
            return;
        };
        let consent = privacy.consent();
        if consent.generation == 0 || consent.collect_since_ms.is_none_or(|since| now_ms < since) {
            self.active.remove(&key);
            return;
        }
        if !self.active.contains_key(&key) && self.active.len() >= MAX_SESSIONS {
            if let Some(oldest) = self
                .active
                .iter()
                .min_by_key(|(_, state)| state.started_at_ms)
                .map(|(k, _)| k.clone())
            {
                self.active.remove(&oldest);
            }
        }
        self.active.insert(
            key,
            ActiveTurn {
                id: turn_id.to_owned(),
                consent,
                ordinal: 0,
                started_at_ms: now_ms,
                feed: None,
                native_model: None,
                model_ambiguous: false,
                last_absolute: None,
            },
        );
    }

    pub(super) fn finish_turn(
        &mut self,
        execution_id: &str,
        profile: &str,
        session_id: &str,
        turn_id: &str,
    ) {
        let key = (
            execution_id.to_owned(),
            profile.to_owned(),
            session_id.to_owned(),
        );
        if self
            .active
            .get(&key)
            .is_some_and(|state| state.id == turn_id)
        {
            self.active.remove(&key);
        }
    }

    pub(super) fn drop_execution(&mut self, execution_id: &str) {
        self.active.retain(|(exec, _, _), _| exec != execution_id);
    }

    pub(super) fn note_confirmed_model(
        &mut self, execution_id: &str, profile: &str, session_id: &str, model: Option<&str>,
    ) {
        let key = (execution_id.to_owned(), profile.to_owned(), session_id.to_owned());
        let Some(state) = self.active.get_mut(&key) else { return };
        let model = model.map(str::trim).filter(|id| known_model_id(id));
        if state.native_model.as_deref().is_some_and(|existing| Some(existing) != model) {
            state.model_ambiguous = true;
        } else if state.ordinal == 0 && !state.model_ambiguous {
            state.native_model = model.map(str::to_owned);
        }
    }

    #[allow(clippy::too_many_arguments)]
    pub(super) fn accept(
        &mut self,
        execution_id: &str,
        profile: &str,
        session_id: &str,
        provider_id: Option<&str>,
        runtime_id: &str,
        home: &str,
        update: &Value,
        observed_at_ms: i64,
    ) -> Option<Observation> {
        // Standard ACP transactions and Antigravity's absolute per-prompt receipt
        // are different feeds. Never count both in the same native turn.
        let agy = provider_id == Some("agy");
        let (feed, counters) = if update["sessionUpdate"] == "token_usage" {
            (UsageFeed::Transactions, parse_usage_object(update.get("usage")?.as_object()?)?)
        } else if agy {
            let raw = if update["sessionUpdate"] == "usage_update" {
                update.pointer("/_meta/antigravity/turnUsage")?
            } else if update["stopReason"].as_str().is_some_and(|s| !s.is_empty()) {
                update.get("usage")?
            } else { return None };
            let measured = crate::session_runtime::drivers::acp::agy_usage::measurement(raw)?;
            let gross_input = measured.input_tokens.checked_add(measured.cached_input_tokens)?
                .checked_add(measured.cache_write_input_tokens)?;
            let gross_output = measured.output_tokens.checked_add(measured.reasoning_tokens)?;
            (UsageFeed::AntigravityAbsolute, TokenCounters {
                uncached_input: Some(measured.input_tokens),
                cache_read_input: Some(measured.cached_input_tokens),
                cache_write_input: Some(measured.cache_write_input_tokens),
                gross_input: Some(gross_input),
                visible_output: Some(measured.output_tokens),
                reasoning_output: Some(measured.reasoning_tokens),
                gross_output: Some(gross_output),
                gross_total: Some(measured.total_tokens),
            })
        } else { return None; };
        if !valid_id(profile) || !valid_id(session_id) || !valid_id(runtime_id) || !valid_id(home) {
            return None;
        }
        let key = (execution_id.to_owned(), profile.to_owned(), session_id.to_owned());
        let state = self.active.get_mut(&key)?;
        if state.feed.is_some_and(|existing| existing != feed) { return None; }
        if feed == UsageFeed::AntigravityAbsolute && state.last_absolute == Some(counters) { return None; }
        state.feed = Some(feed);
        state.ordinal = state.ordinal.checked_add(1)?;
        let reported = update.get("model").and_then(Value::as_str).map(str::trim).filter(|s| known_model_id(s));
        let model = if feed == UsageFeed::AntigravityAbsolute && state.model_ambiguous {
            None
        } else {
            reported.map(str::to_owned).or_else(|| {
                (agy && !state.model_ambiguous).then(|| state.native_model.clone()).flatten()
            })
        };
        let sample = match feed {
            UsageFeed::Transactions => NativeSample::Transaction { tokens: counters, requests: None, money: None },
            UsageFeed::AntigravityAbsolute => {
                state.last_absolute = Some(counters);
                NativeSample::Absolute {
                    lineage: format!("agy:{execution_id}:{}", state.id),
                    ordinal: state.ordinal,
                    total: counters,
                    baseline_only: false,
                    first_live_response: state.ordinal == 1,
                }
            }
        };
        Some(Observation {
            scope: NativeScope {
                profile: profile.to_owned(),
                provider: if agy { "agy".into() } else { "acp".into() },
                home: home.to_owned(),
                instance: provider_id
                    .map(str::trim)
                    .filter(|s| valid_id(s))
                    .map(str::to_owned),
                // ACP accounts are for display, not a verified ledger identity.
                account: None,
                thread: session_id.to_owned(),
            },
            consent_generation: state.consent.generation,
            source_id: format!("{execution_id}:{}:{}", state.id, state.ordinal),
            runtime: runtime_id.to_owned(),
            runtime_generation: execution_id.to_owned(),
            occurred_at_ms: None,
            observed_at_ms,
            model,
            sample,
        })
    }

    pub(super) fn enqueue(&mut self, root: PathBuf, fact: Observation) {
        if self.writer.as_ref().is_none_or(mpsc::Sender::is_closed) {
            let (tx, rx) = mpsc::channel(MAX_PENDING_OBSERVATIONS);
            tokio::spawn(write_in_order(rx));
            self.writer = Some(tx);
        }
        if let Some(writer) = &self.writer {
            // Optional metering never stalls a native turn or replays a write.
            // Each transaction is independent, so a dropped row cannot inflate a later one.
            let _ = writer.try_send((root, fact));
        }
    }
}

async fn write_in_order(mut pending: mpsc::Receiver<PendingObservation>) {
    while let Some((root, fact)) = pending.recv().await {
        let _ = tokio::task::spawn_blocking(move || {
            period_store::record(&root, fact, crate::session_runtime::types::now_ms())
        })
        .await;
    }
}

fn known_model_id(s: &str) -> bool {
    valid_id(s) && !matches!(s.to_ascii_lowercase().as_str(), "default" | "unknown" | "auto")
}

fn valid_id(s: &str) -> bool {
    !s.trim().is_empty() && s.len() <= 256 && !s.chars().any(char::is_control)
}

fn parse_usage_object(obj: &serde_json::Map<String, Value>) -> Option<TokenCounters> {
    let input = obj.get("inputTokens").and_then(Value::as_u64);
    let output = obj.get("outputTokens").and_then(Value::as_u64);
    let cached_read = obj.get("cachedReadTokens").and_then(Value::as_u64);
    let cached_write = obj.get("cachedWriteTokens").and_then(Value::as_u64);
    let thought = obj.get("thoughtTokens").and_then(Value::as_u64);
    let total = obj.get("totalTokens").and_then(Value::as_u64);

    let uncached_input = input
        .zip(cached_read)
        .zip(cached_write)
        .and_then(|((inp, read), write)| inp.checked_sub(read)?.checked_sub(write));
    let (visible_output, gross_output) = match (output, thought, input, total) {
        // Continue accepting legacy adapters that explicitly report reasoning
        // outside outputTokens, only when the reported total proves that split.
        (Some(out), Some(th), Some(inp), Some(tot))
            if inp.checked_add(out).and_then(|n| n.checked_add(th)) == Some(tot)
                && inp.checked_add(out) != Some(tot) =>
        {
            (Some(out), out.checked_add(th))
        }
        (Some(out), Some(th), _, _) => (out.checked_sub(th), Some(out)),
        (Some(out), None, _, _) => (None, Some(out)),
        _ => (None, None),
    };
    let gross_total = total.or_else(|| input.zip(gross_output).and_then(|(i, o)| i.checked_add(o)));
    let counters = TokenCounters {
        uncached_input,
        cache_read_input: cached_read,
        cache_write_input: cached_write,
        gross_input: input,
        visible_output,
        reasoning_output: thought,
        gross_output,
        gross_total,
    };
    (counters != TokenCounters::default()).then_some(counters)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::services::usage_ledger::period_meter::Outcome;
    use serde_json::json;

    fn token(input: u64, output: u64) -> Value {
        json!({"sessionUpdate":"token_usage","model":"model-a","usage":{
            "inputTokens":input,"outputTokens":output,"cachedReadTokens":10,
            "cachedWriteTokens":5,"thoughtTokens":3,"totalTokens":input+output,
        }})
    }

    fn open(root: &Path) -> i64 {
        let at = crate::session_runtime::types::now_ms() - 1000;
        period_store::change_privacy(root, 0, period_store::PrivacyChange::Enable, at).unwrap();
        at
    }

    fn observe(capture: &mut Capture, update: &Value, at: i64) -> Option<Observation> {
        capture.accept(
            "execution-a",
            "profile-a",
            "session-a",
            Some("cli-a"),
            "runtime-a",
            "/home-a",
            update,
            at,
        )
    }

    #[test]
    fn antigravity_real_turn_receipts_are_global_and_model_scoped_without_double_count() {
        let tmp = tempfile::tempdir().unwrap();
        let root = tmp.path();
        let at = open(root);
        let mut capture = Capture::default();
        let receipt = |n: u64| json!({
            "inputTokens": 103*n, "outputTokens": 24*n, "cachedReadTokens": 20*n,
            "cachedWriteTokens": 0, "thoughtTokens": 7*n, "totalTokens":147*n
        });
        let notification = |n| json!({"sessionUpdate":"usage_update","used":147,"size":1048576,
            "_meta":{"antigravity":{"turnUsage":receipt(n)}}});
        let accept = |capture: &mut Capture, update: &Value, at| capture.accept(
            "execution-a", "profile-a", "session-a", Some("agy"), "runtime-a", "/home-a", update, at);
        for (index, turn) in ["turn-one", "turn-two"].into_iter().enumerate() {
            let begin = at + 1 + 10*index as i64;
            capture.begin_turn(root, "execution-a", "profile-a", "session-a", turn, begin);
            capture.note_confirmed_model("execution-a", "profile-a", "session-a", Some("gemini-4-neon"));
            let first = accept(&mut capture, &notification(1), begin + 1).unwrap();
            assert_eq!(first.scope.provider, "agy");
            assert_eq!(first.model.as_deref(), Some("gemini-4-neon"));
            assert_eq!(period_store::record(root, first, begin+1).unwrap(), Outcome::Recorded);
            if index == 0 {
                // A second native provider step is cumulative; its difference is one
                // additional real receipt, not the entire cumulative snapshot again.
                let second = accept(&mut capture, &notification(2), begin+2).unwrap();
                assert_eq!(period_store::record(root, second, begin+2).unwrap(), Outcome::Recorded);
                assert!(accept(&mut capture, &token(100,20), begin+3).is_none());
            }
            let terminal = json!({"stopReason":"end_turn","usage":receipt(if index == 0 {2} else {1})});
            assert!(accept(&mut capture, &terminal, begin+4).is_none());
            capture.finish_turn("execution-a", "profile-a", "session-a", turn);
            assert!(accept(&mut capture, &notification(1), begin+5).is_none());
        }
        let mut totals = (0, 0);
        period_store::visit_period(root, "profile-a", at, at+30, |scope, entry| {
            assert_eq!(scope.provider,"agy");
            assert_eq!(entry.model.as_deref(),Some("gemini-4-neon"));
            totals.0 += entry.tokens.gross_total.unwrap();
            totals.1 += entry.tokens.uncached_input.unwrap();
            assert!(entry.requests.is_none() && entry.money.is_none());
        }).unwrap();
        assert_eq!(totals,(441,309));
        // A mid-turn native model change means subsequent aggregate receipts are unknown;
        // the next independently admitted turn does not inherit that ambiguity.
        capture.begin_turn(root, "execution-a", "profile-a", "session-a", "turn-three", at+31);
        capture.note_confirmed_model("execution-a", "profile-a", "session-a", Some("gemini-4-neon"));
        capture.note_confirmed_model("execution-a", "profile-a", "session-a", Some("gemini-4-neon-other"));
        let result = accept(&mut capture, &json!({"stopReason":"end_turn","usage":receipt(1)}), at+32).unwrap();
        assert!(result.model.is_none());
    }

    #[test]
    fn equal_and_smaller_acp_calls_are_distinct_transactions_without_cumulative_history() {
        let tmp = tempfile::tempdir().unwrap();
        let root = tmp.path();
        let at = open(root);
        let mut capture = Capture::default();
        capture.begin_turn(root, "execution-a", "profile-a", "session-a", "t", at + 1);
        let historical = json!({"sessionUpdate":"usage_update","used":30,"size":1000,
            "cumulativeUsage":{"totalTokens":999_999,"inputTokens":900_000,"outputTokens":99_999}});
        assert!(observe(&mut capture, &historical, at + 2).is_none());
        let mut receipts = Vec::new();
        for (i, frame) in [token(100, 20), token(100, 20), token(40, 5)]
            .iter()
            .enumerate()
        {
            let fact = observe(&mut capture, frame, at + 3 + i as i64).expect("native call");
            assert_eq!(fact.scope.instance.as_deref(), Some("cli-a"));
            assert_eq!(fact.model.as_deref(), Some("model-a"));
            let NativeSample::Transaction {
                tokens, requests, ..
            } = &fact.sample
            else {
                panic!("ACP token_usage is not an absolute sample");
            };
            assert_eq!(tokens.cache_read_input, Some(10));
            assert_eq!(tokens.cache_write_input, Some(5));
            assert_eq!(tokens.uncached_input, Some(if i == 2 { 25 } else { 85 }));
            assert_eq!(tokens.visible_output, Some(if i == 2 { 2 } else { 17 }));
            assert_eq!(*requests, None);
            receipts.push(fact);
        }
        assert!(observe(&mut capture, &historical, at + 6).is_none());
        for receipt in receipts.iter().cloned() {
            assert_eq!(
                period_store::record(root, receipt, at + 7).unwrap(),
                Outcome::Recorded
            );
        }
        assert_eq!(
            period_store::record(root, receipts[0].clone(), at + 8).unwrap(),
            Outcome::Duplicate
        );
        let mut totals = Vec::new();
        period_store::visit_period(root, "profile-a", at, at + 10, |_, row| {
            totals.push(row.tokens.gross_total.unwrap());
        })
        .unwrap();
        assert_eq!(totals, vec![120, 120, 45]);
    }

    #[test]
    fn exact_profile_execution_and_turn_lifetime_fence_native_usage() {
        let tmp = tempfile::tempdir().unwrap();
        let root = tmp.path();
        let at = open(root);
        let mut capture = Capture::default();
        capture.begin_turn(root, "execution-a", "profile-a", "session-a", "t", at + 1);
        let update = token(100, 20);
        assert!(
            capture
                .accept(
                    "execution-a",
                    "profile-b",
                    "session-a",
                    None,
                    "r",
                    "/h",
                    &update,
                    at + 2
                )
                .is_none()
        );
        assert!(
            capture
                .accept(
                    "execution-b",
                    "profile-a",
                    "session-a",
                    None,
                    "r",
                    "/h",
                    &update,
                    at + 2
                )
                .is_none()
        );
        capture.finish_turn("execution-a", "profile-a", "session-a", "other-turn");
        assert!(observe(&mut capture, &update, at + 2).is_some());
        capture.finish_turn("execution-a", "profile-a", "session-a", "t");
        assert!(observe(&mut capture, &update, at + 3).is_none());
        capture.begin_turn(
            root,
            "execution-a",
            "profile-a",
            "session-a",
            "next",
            at + 4,
        );
        capture.drop_execution("execution-a");
        assert!(observe(&mut capture, &update, at + 5).is_none());
        capture.begin_turn(
            root,
            "execution-b",
            "profile-a",
            "session-a",
            "next",
            at + 6,
        );
        assert!(
            capture
                .accept(
                    "execution-b",
                    "profile-a",
                    "session-a",
                    None,
                    "r",
                    "/h",
                    &update,
                    at + 7
                )
                .is_some()
        );
        assert!(observe(&mut capture, &update, at + 7).is_none());
    }

    #[tokio::test]
    async fn writer_drains_native_transactions_in_order_and_rechecks_current_consent() {
        let tmp = tempfile::tempdir().unwrap();
        let root = tmp.path();
        let at = open(root);
        let mut capture = Capture::default();
        capture.begin_turn(root, "execution-a", "profile-a", "session-a", "one", at + 1);
        let a = observe(&mut capture, &token(100, 20), at + 2).unwrap();
        let b = observe(&mut capture, &token(40, 5), at + 3).unwrap();
        let (send, receive) = mpsc::channel(3);
        send.try_send((root.to_path_buf(), a.clone())).unwrap();
        send.try_send((root.to_path_buf(), b)).unwrap();
        send.try_send((root.to_path_buf(), a.clone())).unwrap();
        drop(send);
        write_in_order(receive).await;
        let mut rows = Vec::new();
        period_store::visit_period(root, "profile-a", at, at + 100, |_, row| {
            rows.push((row.source_id.clone(), row.tokens.gross_total.unwrap()));
        })
        .unwrap();
        assert_eq!(
            rows,
            vec![
                ("execution-a:one:1".into(), 120),
                ("execution-a:one:2".into(), 45)
            ]
        );

        let consent = period_store::privacy(root).unwrap().consent();
        period_store::change_privacy(
            root,
            consent.generation,
            period_store::PrivacyChange::Disable,
            at + 10,
        )
        .unwrap();
        let mut late = a;
        late.source_id = "late-receipt".into();
        let (send, receive) = mpsc::channel(1);
        send.try_send((root.to_path_buf(), late)).unwrap();
        drop(send);
        write_in_order(receive).await;
        let mut count = 0;
        period_store::visit_period(root, "profile-a", at, at + 100, |_, _| count += 1).unwrap();
        assert_eq!(count, 2);
    }

    #[test]
    fn missing_breakdown_is_not_reported_as_zero() {
        let usage = json!({"totalTokens":120,"inputTokens":100,"outputTokens":20});
        let got = parse_usage_object(usage.as_object().unwrap()).unwrap();
        assert_eq!(got.gross_total, Some(120));
        assert_eq!(got.gross_input, Some(100));
        assert_eq!(got.gross_output, Some(20));
        assert_eq!(got.uncached_input, None);
        assert_eq!(got.visible_output, None);
    }
}
