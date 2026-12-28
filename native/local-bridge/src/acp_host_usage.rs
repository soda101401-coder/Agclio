//! Native ACP `period-v1` usage capture, scoped to live `acp_host::Host` channels.
use crate::services::usage_ledger::{
    period_meter::{Consent, NativeSample, NativeScope, Observation, TokenCounters},
    period_store,
};
use serde_json::Value;
use std::{
    collections::BTreeMap,
    path::Path,
    sync::atomic::{AtomicU64, Ordering},
};

static ACP_EPOCHS: AtomicU64 = AtomicU64::new(1);
const MAX_SESSIONS: usize = 128;

#[derive(Clone, Copy, PartialEq, Eq)]
enum SourceMode {
    CumulativeUpdate,
    TokenUsage,
}

#[derive(Default)]
struct ActiveSession {
    active: Option<(String, Consent)>,
    epoch: u64,
    ordinal: u64,
    consent_generation: u64,
    last_touch_ms: i64,
    last_absolute: Option<TokenCounters>,
    source_mode: Option<SourceMode>,
}

#[derive(Default)]
pub(super) struct Capture {
    by_session: BTreeMap<(String, String), ActiveSession>,
}

impl Capture {
    pub(super) fn begin_turn(
        &mut self,
        root: &Path,
        execution_id: &str,
        session_id: &str,
        turn_id: &str,
        now_ms: i64,
    ) {
        let key = (execution_id.to_owned(), session_id.to_owned());
        let Ok(privacy) = period_store::privacy(root) else {
            self.by_session.remove(&key);
            return;
        };
        let consent = privacy.consent();
        if consent.generation == 0
            || consent
                .collect_since_ms
                .is_none_or(|since| now_ms < since)
        {
            self.by_session.remove(&key);
            return;
        }
        if !self.by_session.contains_key(&key) && self.by_session.len() >= MAX_SESSIONS {
            if let Some(oldest) = self
                .by_session
                .iter()
                .min_by_key(|(_, state)| state.last_touch_ms)
                .map(|(k, _)| k.clone())
            {
                self.by_session.remove(&oldest);
            }
        }
        let state = self.by_session.entry(key).or_default();
        if state.consent_generation != consent.generation {
            state.consent_generation = consent.generation;
            state.epoch = ACP_EPOCHS.fetch_add(1, Ordering::Relaxed);
            state.ordinal = 0;
            state.last_absolute = None;
            state.source_mode = None;
        } else if state.epoch == 0 {
            state.epoch = ACP_EPOCHS.fetch_add(1, Ordering::Relaxed);
        }
        state.active = Some((turn_id.to_owned(), consent));
        state.last_touch_ms = now_ms;
    }

    pub(super) fn finish_turn(&mut self, execution_id: &str, session_id: &str, turn_id: &str) {
        let key = (execution_id.to_owned(), session_id.to_owned());
        if let Some(state) = self.by_session.get_mut(&key) {
            if state
                .active
                .as_ref()
                .is_some_and(|(active, _)| active == turn_id)
            {
                state.active = None;
            }
        }
    }

    pub(super) fn drop_execution(&mut self, execution_id: &str) {
        self.by_session
            .retain(|(exec, _), _| exec != execution_id);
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
        let kind = update["sessionUpdate"].as_str()?;
        let (mode, counters, model) = match kind {
            "usage_update" => {
                let obj = update.get("cumulativeUsage")?.as_object()?;
                let counters = parse_usage_object(obj)?;
                (SourceMode::CumulativeUpdate, counters, None)
            }
            "token_usage" => {
                let obj = update.get("usage")?.as_object()?;
                let counters = parse_usage_object(obj)?;
                let model = update
                    .get("model")
                    .and_then(Value::as_str)
                    .map(str::trim)
                    .filter(|s| valid_id(s))
                    .map(str::to_owned);
                (SourceMode::TokenUsage, counters, model)
            }
            _ => return None,
        };
        if !valid_id(profile) || !valid_id(session_id) || !valid_id(runtime_id) || !valid_id(home)
        {
            return None;
        }
        let key = (execution_id.to_owned(), session_id.to_owned());
        let state = self.by_session.get_mut(&key)?;
        let (turn_id, consent) = state.active.as_ref()?;
        if state.source_mode.is_some_and(|prev| prev != mode) {
            return None;
        }
        if state.last_absolute == Some(counters) {
            return None;
        }
        let ordinal = state.ordinal.checked_add(1)?;
        let lineage = format!("acp:{execution_id}:{}", state.epoch);
        let obs = Observation {
            scope: NativeScope {
                profile: profile.to_owned(),
                provider: "acp".into(),
                home: home.to_owned(),
                instance: provider_id
                    .map(str::trim)
                    .filter(|s| valid_id(s))
                    .map(str::to_owned),
                account: None,
                thread: session_id.to_owned(),
            },
            consent_generation: consent.generation,
            source_id: format!("{execution_id}:{turn_id}:{ordinal}"),
            runtime: runtime_id.to_owned(),
            runtime_generation: execution_id.to_owned(),
            occurred_at_ms: None,
            observed_at_ms,
            model,
            sample: NativeSample::Absolute {
                lineage,
                ordinal,
                total: counters,
                baseline_only: false,
                first_live_response: ordinal == 1,
            },
        };
        state.source_mode = Some(mode);
        state.ordinal = ordinal;
        state.last_absolute = Some(counters);
        state.last_touch_ms = observed_at_ms;
        Some(obs)
    }
}

fn valid_id(s: &str) -> bool {
    !s.trim().is_empty() && s.len() <= 256 && !s.chars().any(char::is_control)
}

fn parse_usage_object(obj: &serde_json::Map<String, Value>) -> Option<TokenCounters> {
    let input = obj.get("inputTokens").and_then(Value::as_u64);
    let output = obj.get("outputTokens").and_then(Value::as_u64);
    let cached = obj.get("cachedReadTokens").and_then(Value::as_u64);
    let thought = obj.get("thoughtTokens").and_then(Value::as_u64);
    let total = obj.get("totalTokens").and_then(Value::as_u64);
    if input.is_none()
        && output.is_none()
        && cached.is_none()
        && thought.is_none()
        && total.is_none()
    {
        return None;
    }
    let uncached_input = match (input, cached) {
        (Some(inp), Some(c)) => inp.checked_sub(c),
        (Some(inp), None) => Some(inp),
        _ => None,
    };
    let (visible_output, reasoning_output, gross_output) = match (output, thought, input, total) {
        (Some(out), Some(th), Some(inp), Some(tot))
            if inp.saturating_add(out).saturating_add(th) == tot =>
        {
            (Some(out), Some(th), out.checked_add(th))
        }
        (Some(out), Some(th), _, _) if out >= th => (Some(out - th), Some(th), Some(out)),
        (Some(out), None, _, _) => (Some(out), None, Some(out)),
        (None, Some(th), _, _) => (None, Some(th), Some(th)),
        (Some(out), Some(th), _, _) => (Some(out), Some(th), out.checked_add(th)),
        _ => (None, None, None),
    };
    let gross_total = total.or_else(|| match (input, gross_output) {
        (Some(inp), Some(out)) => inp.checked_add(out),
        _ => None,
    });
    let counters = TokenCounters {
        uncached_input,
        cache_read_input: cached,
        cache_write_input: None,
        gross_input: input,
        visible_output,
        reasoning_output,
        gross_output,
        gross_total,
    };
    (counters != TokenCounters::default()).then_some(counters)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::services::usage_ledger::period_store::{PreviousConsent, migrate_consent};
    use serde_json::json;

    #[test]
    fn acp_token_usage_records_model_and_thought_tokens_with_consent() {
        let tmp = tempfile::tempdir().unwrap();
        let root = tmp.path();
        migrate_consent(
            root,
            PreviousConsent {
                collection_started_at_ms: Some(1_000),
            },
            1_000,
        )
        .unwrap();
        let mut capture = Capture::default();
        capture.begin_turn(root, "exec-1", "ses-1", "acp-prompt-1", 2_000);
        let obs = capture
            .accept(
                "exec-1",
                "default",
                "ses-1",
                Some("gemini-cli"),
                "acp:gemini-cli",
                "/tmp/acp-home",
                &json!({
                    "sessionUpdate": "token_usage",
                    "model": "gemini-2.5-pro",
                    "usage": {
                        "inputTokens": 18000,
                        "outputTokens": 2500,
                        "cachedReadTokens": 4000,
                        "thoughtTokens": 500,
                        "totalTokens": 21000
                    }
                }),
                2_100,
            )
            .expect("expected observation");
        assert_eq!(obs.scope.provider, "acp");
        assert_eq!(obs.scope.instance.as_deref(), Some("gemini-cli"));
        assert_eq!(obs.model.as_deref(), Some("gemini-2.5-pro"));
        let NativeSample::Absolute {
            ordinal,
            total,
            first_live_response,
            ..
        } = obs.sample
        else {
            panic!("expected absolute sample");
        };
        assert_eq!(ordinal, 1);
        assert!(first_live_response);
        assert_eq!(total.uncached_input, Some(14000));
        assert_eq!(total.cache_read_input, Some(4000));
        assert_eq!(total.visible_output, Some(2500));
        assert_eq!(total.reasoning_output, Some(500));
        assert_eq!(total.gross_output, Some(3000));
        assert_eq!(total.gross_total, Some(21000));

        // Recording persists cleanly into period_store and projection.
        period_store::record(root, obs, 2_200).unwrap();

        // Mixing usage_update.cumulativeUsage on the same session is ignored to avoid double-counting.
        assert!(
            capture
                .accept(
                    "exec-1",
                    "default",
                    "ses-1",
                    Some("gemini-cli"),
                    "acp:gemini-cli",
                    "/tmp/acp-home",
                    &json!({
                        "sessionUpdate": "usage_update",
                        "cumulativeUsage": {
                            "inputTokens": 20000,
                            "outputTokens": 3000,
                            "totalTokens": 23000
                        }
                    }),
                    2_300,
                )
                .is_none()
        );
    }

    #[test]
    fn acp_usage_update_declines_without_consent_or_after_turn_finish() {
        let tmp = tempfile::tempdir().unwrap();
        let root = tmp.path();
        let mut capture = Capture::default();
        // No consent seeded yet -> begin_turn does not arm session.
        capture.begin_turn(root, "exec-2", "ses-2", "acp-prompt-1", 2_000);
        assert!(
            capture
                .accept(
                    "exec-2",
                    "default",
                    "ses-2",
                    Some("codex-acp"),
                    "acp:codex-acp",
                    "/tmp/acp-home",
                    &json!({
                        "sessionUpdate": "usage_update",
                        "cumulativeUsage": { "inputTokens": 100, "outputTokens": 50, "totalTokens": 150 }
                    }),
                    2_100,
                )
                .is_none()
        );

        migrate_consent(
            root,
            PreviousConsent {
                collection_started_at_ms: Some(1_000),
            },
            1_000,
        )
        .unwrap();
        capture.begin_turn(root, "exec-2", "ses-2", "acp-prompt-2", 2_200);
        capture.finish_turn("exec-2", "ses-2", "acp-prompt-2");
        assert!(
            capture
                .accept(
                    "exec-2",
                    "default",
                    "ses-2",
                    Some("codex-acp"),
                    "acp:codex-acp",
                    "/tmp/acp-home",
                    &json!({
                        "sessionUpdate": "usage_update",
                        "cumulativeUsage": { "inputTokens": 100, "outputTokens": 50, "totalTokens": 150 }
                    }),
                    2_300,
                )
                .is_none()
        );
    }
}
