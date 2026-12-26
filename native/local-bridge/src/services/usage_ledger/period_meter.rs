//! Private period-statistics facts used by native-driver receipts, not display snapshots.
//! This deliberately does not interpret older per-conversation UsageSummary values.
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::collections::BTreeMap;

const METER_VERSION: u16 = 1;
const RETENTION_MS: i64 = 400 * 24 * 60 * 60 * 1000;

#[derive(Clone, Copy, Debug, Deserialize, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct Consent {
    pub generation: u64,
    pub collect_since_ms: Option<i64>,
}
impl Consent {
    pub(crate) fn rotate(self, enabled: bool, now_ms: i64) -> Option<Self> {
        if now_ms <= 0 {
            return None;
        }
        Some(Self {
            generation: self.generation.checked_add(1)?,
            collect_since_ms: enabled
                .then_some(now_ms.max(self.collect_since_ms.unwrap_or(0).saturating_add(1))),
        })
    }
    fn permits(
        self,
        receipt_generation: u64,
        accounting_time_ms: i64,
        observed_at_ms: i64,
    ) -> bool {
        self.generation > 0
            && self.generation == receipt_generation
            && self.collect_since_ms.is_some_and(|since| {
                since > 0 && accounting_time_ms >= since && observed_at_ms >= since
            })
    }
}

/// 'home' means a proven native *storage* identity, not the executor process ID.
/// The same native store reopened by another executor is still the same scope;
/// similarly named conversations in unrelated native stores must not collapse.
#[derive(Clone, Debug, Deserialize, Eq, Ord, PartialEq, PartialOrd, Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct NativeScope {
    pub profile: String,
    pub provider: String,
    pub home: String,
    pub instance: Option<String>,
    pub account: Option<String>,
    pub thread: String,
}
impl NativeScope {
    fn valid(&self) -> bool {
        [
            self.profile.as_str(),
            self.provider.as_str(),
            self.home.as_str(),
            self.thread.as_str(),
        ]
        .into_iter()
        .chain(self.instance.as_deref())
        .chain(self.account.as_deref())
        .all(valid_id)
    }
    pub(crate) fn storage_key(&self) -> Option<String> {
        if !self.valid() {
            return None;
        }
        let bytes = serde_json::to_vec(self).ok()?;
        Some(hex::encode(Sha256::digest(bytes)))
    }
}

fn valid_id(value: &str) -> bool {
    !value.trim().is_empty() && value.len() <= 256 && !value.chars().any(char::is_control)
}

/// Provider-verified, mutually exclusive categories. Unreported is not zero.
#[derive(Clone, Copy, Debug, Default, Deserialize, Eq, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct TokenCounters {
    pub uncached_input: Option<u64>,
    pub cache_read_input: Option<u64>,
    pub cache_write_input: Option<u64>,
    pub visible_output: Option<u64>,
    pub reasoning_output: Option<u64>,
    pub gross_input: Option<u64>,
    pub gross_output: Option<u64>,
    pub gross_total: Option<u64>,
}

impl TokenCounters {
    /// Codex reports cached input inside gross input, and reasoning inside output.
    /// If a subset is absent, the remaining category stays unknown, never gross.
    pub(crate) fn codex(
        gross_input: u64,
        gross_output: u64,
        cached: Option<u64>,
        reasoning: Option<u64>,
    ) -> Option<Self> {
        if cached.is_some_and(|n| n > gross_input) || reasoning.is_some_and(|n| n > gross_output) {
            return None;
        }
        Some(Self {
            uncached_input: cached.map(|n| gross_input - n),
            cache_read_input: cached,
            cache_write_input: None,
            visible_output: reasoning.map(|n| gross_output - n),
            reasoning_output: reasoning,
            gross_input: Some(gross_input),
            gross_output: Some(gross_output),
            gross_total: Some(gross_input.checked_add(gross_output)?),
        })
    }

    fn checked_delta(self, previous: Self) -> Option<Self> {
        fn field(a: Option<u64>, b: Option<u64>) -> Option<Option<u64>> {
            match (a, b) {
                (Some(a), Some(b)) => a.checked_sub(b).map(Some),
                _ => Some(None),
            }
        }
        Some(Self {
            uncached_input: field(self.uncached_input, previous.uncached_input)?,
            cache_read_input: field(self.cache_read_input, previous.cache_read_input)?,
            cache_write_input: field(self.cache_write_input, previous.cache_write_input)?,
            visible_output: field(self.visible_output, previous.visible_output)?,
            reasoning_output: field(self.reasoning_output, previous.reasoning_output)?,
            gross_input: field(self.gross_input, previous.gross_input)?,
            gross_output: field(self.gross_output, previous.gross_output)?,
            gross_total: field(self.gross_total, previous.gross_total)?,
        })
    }
    fn any_reported(self) -> bool {
        [
            self.uncached_input,
            self.cache_read_input,
            self.cache_write_input,
            self.visible_output,
            self.reasoning_output,
            self.gross_input,
            self.gross_output,
            self.gross_total,
        ]
        .into_iter()
        .any(|n| n.is_some())
    }
    fn changed(self) -> bool {
        [
            self.uncached_input,
            self.cache_read_input,
            self.cache_write_input,
            self.visible_output,
            self.reasoning_output,
            self.gross_input,
            self.gross_output,
            self.gross_total,
        ]
        .into_iter()
        .flatten()
        .any(|n| n != 0)
    }
}

#[derive(Clone, Copy, Debug, Deserialize, Eq, PartialEq, Serialize)]
#[serde(rename_all = "snake_case")]
pub(crate) enum MoneyKind {
    Reported,
    Estimated,
}

#[derive(Clone, Debug, Deserialize, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct Money {
    pub amount: f64,
    pub currency: String,
    pub kind: MoneyKind,
}
impl Money {
    fn valid(&self) -> bool {
        self.amount.is_finite()
            && self.amount >= 0.0
            && self.currency.len() == 3
            && self.currency.bytes().all(|c| c.is_ascii_uppercase())
    }
}

#[derive(Clone, Debug)]
pub(crate) enum NativeSample {
    /// A provider-documented transaction, not an assistant bubble or context readout.
    Transaction {
        tokens: TokenCounters,
        requests: Option<u64>,
        money: Option<Money>,
    },
    /// Absolute counters on an already-owned uninterrupted feed. Ordinal belongs
    /// to this exact feed, and lineage is renewed on bind, reconnect, or account change.
    Absolute {
        lineage: String,
        ordinal: u64,
        total: TokenCounters,
        baseline_only: bool,
        first_live_response: bool,
    },
}

#[derive(Clone, Debug)]
pub(crate) struct Observation {
    pub scope: NativeScope,
    pub consent_generation: u64,
    pub source_id: String,
    pub runtime: String,
    pub runtime_generation: String,
    pub occurred_at_ms: Option<i64>,
    pub observed_at_ms: i64,
    pub model: Option<String>,
    pub sample: NativeSample,
}

#[derive(Clone, Debug, Deserialize, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct Entry {
    pub source_id: String,
    pub accounting_time_ms: i64,
    pub occurred_at_ms: Option<i64>,
    pub observed_at_ms: i64,
    pub runtime: String,
    pub runtime_generation: String,
    pub model: Option<String>,
    pub tokens: TokenCounters,
    pub requests: Option<u64>,
    pub money: Option<Money>,
}

#[derive(Clone, Debug, Deserialize, PartialEq, Serialize)]
struct CounterCheckpoint {
    lineage: String,
    runtime: String,
    runtime_generation: String,
    ordinal: u64,
    total: TokenCounters,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(crate) enum Outcome {
    Declined,
    Duplicate,
    Baseline,
    Recorded,
}

/// Serialize this *together* under the existing usage-ledger write lock, so
/// dedup/checkpoint and period rows cannot commit independently. Legacy buckets
/// have a different meaning and never populate this checkpoint.
#[derive(Debug, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct PeriodMeter {
    version: u16,
    pub(crate) scope: NativeScope,
    generation: u64,
    checkpoint: Option<CounterCheckpoint>,
    #[serde(default)]
    retired_lineages: BTreeMap<String, i64>,
    entries: BTreeMap<String, Entry>,
}

impl PeriodMeter {
    pub(crate) fn new(scope: NativeScope, generation: u64) -> Self {
        Self {
            version: METER_VERSION,
            scope,
            generation,
            checkpoint: None,
            retired_lineages: BTreeMap::new(),
            entries: BTreeMap::new(),
        }
    }

    pub(crate) fn observe(&mut self, consent: Consent, fact: Observation, now_ms: i64) -> Outcome {
        let timestamp = fact.occurred_at_ms.unwrap_or(fact.observed_at_ms);
        if self.version != METER_VERSION
            || fact.scope != self.scope
            || !fact.scope.valid()
            || !valid_id(&fact.source_id)
            || !valid_id(&fact.runtime)
            || !valid_id(&fact.runtime_generation)
            || fact.model.as_deref().is_some_and(|s| !valid_id(s))
            || !consent.permits(fact.consent_generation, timestamp, fact.observed_at_ms)
            || timestamp < now_ms.saturating_sub(RETENTION_MS)
            || timestamp > fact.observed_at_ms
            || fact.observed_at_ms > now_ms
        {
            return Outcome::Declined;
        }

        let next_generation = consent.generation != self.generation;
        let absolute_valid = match &fact.sample {
            NativeSample::Transaction {
                tokens,
                requests,
                money,
            } => {
                (tokens.any_reported() || requests.is_some() || money.is_some())
                    && money.as_ref().is_none_or(Money::valid)
            }
            NativeSample::Absolute {
                lineage,
                ordinal,
                total,
                ..
            } => valid_id(lineage) && *ordinal != 0 && total.any_reported(),
        };
        if !absolute_valid {
            return Outcome::Declined;
        }

        if next_generation {
            self.generation = consent.generation;
            self.checkpoint = None;
            self.retired_lineages.clear();
        }
        let (entry_id, tokens, requests, money) = match fact.sample {
            NativeSample::Transaction {
                tokens,
                requests,
                money,
            } => {
                let id = format!("transaction:{}", fact.source_id);
                if self.entries.contains_key(&id) {
                    return Outcome::Duplicate;
                }
                (id, tokens, requests, money)
            }
            NativeSample::Absolute {
                lineage,
                ordinal,
                total,
                baseline_only,
                first_live_response,
            } => {
                if self.retired_lineages.contains_key(&lineage) {
                    return Outcome::Declined;
                }
                let prior = self.checkpoint.as_ref().filter(|c| c.lineage == lineage);
                if prior.is_some_and(|c| {
                    c.runtime != fact.runtime || c.runtime_generation != fact.runtime_generation
                }) {
                    return Outcome::Declined;
                }
                if prior.is_some_and(|c| ordinal <= c.ordinal) {
                    return Outcome::Duplicate;
                }
                // If the producer cannot prove continuity, it must mark an explicit
                // baseline on a fresh lineage. Never accept a counter reset as usage.
                let delta = prior.and_then(|c| total.checked_delta(c.total));
                if prior.is_some() && delta.is_none() {
                    return Outcome::Declined;
                }
                let contiguous = prior.is_some_and(|c| c.ordinal.checked_add(1) == Some(ordinal));
                let first =
                    prior.is_none() && ordinal == 1 && first_live_response && !baseline_only;
                let id = if first {
                    format!("absolute:first:{}", fact.source_id)
                } else {
                    format!("absolute:{lineage}:{ordinal}")
                };
                if let Some(old) = self.checkpoint.as_ref().filter(|c| c.lineage != lineage) {
                    self.retired_lineages
                        .insert(old.lineage.clone(), fact.observed_at_ms);
                }
                self.checkpoint = Some(CounterCheckpoint {
                    lineage,
                    runtime: fact.runtime.clone(),
                    runtime_generation: fact.runtime_generation.clone(),
                    ordinal,
                    total,
                });
                if baseline_only || !(contiguous || first) {
                    return Outcome::Baseline;
                }
                if first && self.entries.contains_key(&id) {
                    return Outcome::Duplicate;
                }
                let Some(tokens) =
                    (if first { Some(total) } else { delta }).filter(|t| t.changed())
                else {
                    return Outcome::Baseline;
                };
                (id, tokens, None, None)
            }
        };
        let cutoff = now_ms.saturating_sub(RETENTION_MS);
        self.entries
            .retain(|_, entry| entry.accounting_time_ms >= cutoff);
        self.retired_lineages.retain(|_, time| *time >= cutoff);
        self.entries.insert(
            entry_id,
            Entry {
                source_id: fact.source_id,
                accounting_time_ms: timestamp,
                occurred_at_ms: fact.occurred_at_ms,
                observed_at_ms: fact.observed_at_ms,
                runtime: fact.runtime,
                runtime_generation: fact.runtime_generation,
                model: fact.model,
                tokens,
                requests,
                money,
            },
        );
        Outcome::Recorded
    }

    pub(crate) fn range(&self, start_ms: i64, end_ms: i64) -> impl Iterator<Item = &Entry> {
        self.entries
            .values()
            .filter(move |e| e.accounting_time_ms >= start_ms && e.accounting_time_ms < end_ms)
    }

    /// Used only by the durable clear transaction (never on mere opt-out).
    pub(crate) fn clear(&mut self, new_generation: u64) {
        self.generation = new_generation;
        self.checkpoint = None;
        self.retired_lineages.clear();
        self.entries.clear();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::BTreeSet;

    fn fixture() -> (NativeScope, Consent) {
        (
            NativeScope {
                profile: "profile".into(),
                provider: "codex".into(),
                home: "home-binding".into(),
                instance: None,
                account: None,
                thread: "native-thread".into(),
            },
            Consent {
                generation: 1,
                collect_since_ms: Some(10),
            },
        )
    }
    fn sample(scope: &NativeScope, consent: Consent, at: i64, sample: NativeSample) -> Observation {
        Observation {
            scope: scope.clone(),
            consent_generation: consent.generation,
            source_id: "native-turn-5".into(),
            runtime: "runtime-a".into(),
            runtime_generation: "generation-a".into(),
            occurred_at_ms: None,
            observed_at_ms: at,
            model: None,
            sample,
        }
    }
    fn cumulative(
        lineage: &str,
        ordinal: u64,
        input: u64,
        output: u64,
        cache: u64,
        reason: u64,
    ) -> NativeSample {
        NativeSample::Absolute {
            lineage: lineage.into(),
            ordinal,
            baseline_only: false,
            first_live_response: false,
            total: TokenCounters::codex(input, output, Some(cache), Some(reason)).unwrap(),
        }
    }
    fn delta() -> NativeSample {
        NativeSample::Transaction {
            tokens: TokenCounters::codex(20, 10, Some(4), None).unwrap(),
            requests: None,
            money: None,
        }
    }

    #[test]
    fn codex_does_not_count_old_absolute_totals_or_duplicate_cache_and_reasoning() {
        let (scope, consent) = fixture();
        let mut meter = PeriodMeter::new(scope.clone(), consent.generation);
        assert_eq!(
            meter.observe(
                consent,
                sample(
                    &scope,
                    consent,
                    100,
                    cumulative("feed", 1, 9000, 2500, 7000, 1200)
                ),
                100
            ),
            Outcome::Baseline
        );
        assert_eq!(
            meter.observe(
                consent,
                sample(
                    &scope,
                    consent,
                    200,
                    cumulative("feed", 2, 9090, 2540, 7050, 1220)
                ),
                200
            ),
            Outcome::Recorded
        );
        let entry = meter.range(200, 201).next().unwrap();
        assert_eq!(entry.tokens.gross_total, Some(130));
        assert_eq!(entry.tokens.uncached_input, Some(40));
        assert_eq!(entry.tokens.cache_read_input, Some(50));
        assert_eq!(entry.tokens.reasoning_output, Some(20));
        assert_eq!(entry.tokens.visible_output, Some(20));
        assert_eq!(
            (entry.model.as_ref(), entry.requests, entry.money.as_ref()),
            (None, None, None)
        );
        assert_eq!(meter.range(0, 200).count(), 0);
        assert!(TokenCounters::codex(10, 2, Some(11), None).is_none());
    }

    #[test]
    fn persisted_native_transaction_deduplicates_across_runtime_rebind_without_borrowing_current_model()
     {
        let (scope, consent) = fixture();
        let mut meter = PeriodMeter::new(scope.clone(), consent.generation);
        let mut event = sample(&scope, consent, 30, delta());
        event.occurred_at_ms = Some(27);
        assert_eq!(meter.observe(consent, event.clone(), 30), Outcome::Recorded);
        let mut disk: PeriodMeter =
            serde_json::from_slice(&serde_json::to_vec(&meter).unwrap()).unwrap();
        event.runtime = "runtime-b".into();
        event.runtime_generation = "generation-b".into();
        event.observed_at_ms = 52;
        event.model = Some("now-selected-but-not-native".into());
        assert_eq!(disk.observe(consent, event, 52), Outcome::Duplicate);
        let entry = disk.range(27, 28).next().unwrap();
        assert_eq!(entry.model, None);
        assert_eq!(entry.tokens.reasoning_output, None);
        assert_eq!(entry.tokens.visible_output, None);
        assert_eq!(entry.tokens.gross_total, Some(30));
    }

    #[test]
    fn consent_off_clear_and_reenable_reject_previous_or_late_receipts() {
        let (scope, consent) = fixture();
        let mut meter = PeriodMeter::new(scope.clone(), consent.generation);
        assert_eq!(
            meter.observe(consent, sample(&scope, consent, 11, delta()), 11),
            Outcome::Recorded
        );
        let off = consent.rotate(false, 20).unwrap();
        assert_eq!(
            meter.observe(off, sample(&scope, off, 21, delta()), 21),
            Outcome::Declined
        );
        assert_eq!(meter.range(0, 100).count(), 1);
        let on = off.rotate(true, 30).unwrap();
        meter.clear(on.generation);
        assert_eq!(
            meter.observe(on, sample(&scope, consent, 31, delta()), 31),
            Outcome::Declined
        );
        let mut late = sample(&scope, on, 32, delta());
        late.occurred_at_ms = Some(12);
        assert_eq!(meter.observe(on, late, 32), Outcome::Declined);
        assert_eq!(meter.range(0, 100).count(), 0);
    }

    #[test]
    fn counters_use_fresh_baseline_on_gap_cancelled_observer_and_scope_changes() {
        let (scope, consent) = fixture();
        let mut meter = PeriodMeter::new(scope.clone(), consent.generation);
        assert_eq!(
            meter.observe(
                consent,
                sample(&scope, consent, 15, cumulative("x", 1, 200, 20, 50, 3)),
                15
            ),
            Outcome::Baseline
        );
        assert_eq!(
            meter.observe(
                consent,
                sample(&scope, consent, 25, cumulative("x", 3, 300, 25, 52, 4)),
                25
            ),
            Outcome::Baseline
        );
        assert_eq!(
            meter.observe(
                consent,
                sample(&scope, consent, 22, cumulative("x", 2, 250, 22, 52, 4)),
                25
            ),
            Outcome::Duplicate
        );
        assert_eq!(
            meter.observe(
                consent,
                sample(&scope, consent, 30, cumulative("y", 1, 400, 45, 55, 5)),
                30
            ),
            Outcome::Baseline
        );
        assert_eq!(
            meter.observe(
                consent,
                sample(&scope, consent, 35, cumulative("x", 4, 500, 57, 60, 10)),
                35
            ),
            Outcome::Declined
        );
        let mut next_account = scope.clone();
        next_account.account = Some("opaque-account-other".into());
        assert_ne!(scope.storage_key(), next_account.storage_key());
        assert_eq!(
            meter.observe(consent, sample(&next_account, consent, 40, delta()), 40),
            Outcome::Declined
        );
        assert_eq!(meter.range(0, 100).count(), 0);
    }

    #[test]
    fn backend_does_not_convert_or_mix_native_report_and_estimate() {
        let (scope, consent) = fixture();
        let mut meter = PeriodMeter::new(scope.clone(), consent.generation);
        for (i, (currency, kind)) in [("CNY", MoneyKind::Reported), ("USD", MoneyKind::Estimated)]
            .into_iter()
            .enumerate()
        {
            let mut event = sample(
                &scope,
                consent,
                35,
                NativeSample::Transaction {
                    tokens: TokenCounters::default(),
                    requests: None,
                    money: Some(Money {
                        amount: 1.2,
                        currency: currency.into(),
                        kind,
                    }),
                },
            );
            event.source_id = format!("native-{i}");
            assert_eq!(meter.observe(consent, event, 35), Outcome::Recorded);
        }
        assert_eq!(
            meter
                .range(30, 40)
                .map(|e| e.money.as_ref().unwrap().currency.as_str())
                .collect::<BTreeSet<_>>(),
            ["CNY", "USD"].into_iter().collect()
        );
    }
}
