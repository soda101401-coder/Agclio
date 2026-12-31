//! Bounded period summary for the eventual App-only endpoint. No raw receipt
//! IDs or account/home metadata cross this display contract.
use super::{
    period_meter::{Entry, MoneyKind},
    period_store,
};
use crate::services::pricing_catalog::ModelPricingSnapshot;
use serde::{Deserialize, Serialize};
use std::{collections::BTreeMap, io, path::Path};

const MAX_WINDOWS: usize = 401;

#[derive(Clone, Debug, Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct Count {
    pub value: Option<u64>,
    pub observed: u64,
}
impl Count {
    fn add(&mut self, incoming: Option<u64>) {
        if let Some(n) = incoming {
            self.value = Some(self.value.unwrap_or_default().saturating_add(n));
            self.observed = self.observed.saturating_add(1);
        }
    }
}

#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct CurrencyTotal {
    pub currency: String,
    pub kind: MoneyKind,
    pub amount: f64,
    pub observed: u64,
}

#[derive(Clone, Debug, Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct UsageTotals {
    pub receipts: u64,
    pub gross_total: Count,
    pub gross_input: Count,
    pub gross_output: Count,
    pub uncached_input: Count,
    pub cache_read_input: Count,
    pub cache_write_input: Count,
    pub visible_output: Count,
    pub reasoning_output: Count,
    pub native_requests: Count,
    pub money: Vec<CurrencyTotal>,
}

impl UsageTotals {
    fn add_money(&mut self, currency: &str, kind: MoneyKind, amount: f64) {
        if !amount.is_finite() || amount < 0.0 {
            return;
        }
        if let Some(m) = self
            .money
            .iter_mut()
            .find(|m| m.currency == currency && m.kind == kind)
        {
            let next = m.amount + amount;
            if next.is_finite() {
                m.amount = next;
                m.observed = m.observed.saturating_add(1);
            }
        } else {
            self.money.push(CurrencyTotal {
                currency: currency.to_owned(),
                kind,
                amount,
                observed: 1,
            });
        }
    }

    fn add(&mut self, entry: &Entry, estimated_usd: Option<f64>) {
        self.receipts = self.receipts.saturating_add(1);
        let t = entry.tokens;
        self.gross_total.add(t.gross_total);
        self.gross_input.add(t.gross_input);
        self.gross_output.add(t.gross_output);
        self.uncached_input.add(t.uncached_input);
        self.cache_read_input.add(t.cache_read_input);
        self.cache_write_input.add(t.cache_write_input);
        self.visible_output.add(t.visible_output);
        self.reasoning_output.add(t.reasoning_output);
        self.native_requests.add(entry.requests);
        if let Some(money) = &entry.money {
            self.add_money(&money.currency, money.kind, money.amount);
        } else if let Some(usd) = estimated_usd {
            self.add_money("USD", MoneyKind::Estimated, usd);
        }
    }
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct Row {
    pub provider: String,
    pub model: Option<String>,
    pub totals: UsageTotals,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct PeriodSummary {
    pub boundaries_ms: Vec<i64>,
    pub windows: Vec<UsageTotals>,
    pub total: UsageTotals,
    pub providers: BTreeMap<String, UsageTotals>,
    pub by_model: Vec<Row>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub(crate) struct Selection {
    provider: String,
    model_id: Option<String>,
    unidentified_model: bool,
}

impl Selection {
    fn includes(&self, scope: &str, model: Option<&str>) -> bool {
        self.provider == scope
            && if self.unidentified_model {
                model.is_none()
            } else {
                self.model_id.as_deref().is_none_or(|id| Some(id) == model)
            }
    }
}

const PROVIDERS: [&str; 6] = ["claude", "codex", "opencode", "dsh", "agy", "acp"];

pub(crate) fn query(
    no_backup: &Path,
    profile: &str,
    boundaries_ms: Vec<i64>,
) -> io::Result<PeriodSummary> {
    query_selected(no_backup, profile, boundaries_ms, None)
}
/// Presentation picks calendar boundaries (including DST). Counting stays
/// here; a missing bucket value is explicitly unknown.
pub(crate) fn query_selected(
    no_backup: &Path,
    profile: &str,
    boundaries_ms: Vec<i64>,
    selection: Option<Selection>,
) -> io::Result<PeriodSummary> {
    query_selected_with_pricing(no_backup, profile, boundaries_ms, selection, None)
}

pub(crate) fn query_selected_with_pricing(
    no_backup: &Path,
    profile: &str,
    boundaries_ms: Vec<i64>,
    selection: Option<Selection>,
    pricing: Option<&ModelPricingSnapshot>,
) -> io::Result<PeriodSummary> {
    if selection.as_ref().is_some_and(|filter| {
        !PROVIDERS.contains(&filter.provider.as_str())
            || filter.unidentified_model && filter.model_id.is_some()
            || filter.model_id.as_ref().is_some_and(|id| {
                id.trim().is_empty() || id.len() > 256 || id.chars().any(char::is_control)
            })
    }) {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "invalid usage breakdown scope",
        ));
    }
    if !(2..=MAX_WINDOWS + 1).contains(&boundaries_ms.len())
        || boundaries_ms.windows(2).any(|w| w[0] >= w[1])
    {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "usage boundaries must be increasing",
        ));
    }
    let mut windows = vec![UsageTotals::default(); boundaries_ms.len() - 1];
    let mut total = UsageTotals::default();
    let mut providers: BTreeMap<String, UsageTotals> = PROVIDERS
        .into_iter()
        .map(|p| (p.to_owned(), UsageTotals::default()))
        .collect();
    let mut models: BTreeMap<(String, Option<String>), UsageTotals> = BTreeMap::new();
    let start = boundaries_ms[0];
    let end = *boundaries_ms.last().unwrap();
    period_store::visit_period(no_backup, profile, start, end, |scope, entry| {
        if selection
            .as_ref()
            .is_some_and(|f| !f.includes(&scope.provider, entry.model.as_deref()))
        {
            return;
        }
        let index = boundaries_ms
            .partition_point(|b| *b <= entry.accounting_time_ms)
            .saturating_sub(1);
        let estimated_usd = if entry.money.is_none() {
            pricing.and_then(|catalog| estimate_entry_cost(catalog, &scope.provider, entry))
        } else {
            None
        };
        windows[index].add(entry, estimated_usd);
        total.add(entry, estimated_usd);
        providers
            .entry(scope.provider.clone())
            .or_default()
            .add(entry, estimated_usd);
        models
            .entry((scope.provider.clone(), entry.model.clone()))
            .or_default()
            .add(entry, estimated_usd);
    })?;
    let by_model = models
        .into_iter()
        .map(|((provider, model), totals)| Row {
            provider,
            model,
            totals,
        })
        .collect();
    Ok(PeriodSummary {
        boundaries_ms,
        windows,
        total,
        providers,
        by_model,
    })
}

/// Recover only mathematically determined pricing partitions. When multiple
/// unreported categories remain, their rates must be equal for a total estimate.
fn priced_partition<const N: usize>(
    gross: Option<u64>, counts: [Option<u64>; N], rates: [f64; N],
) -> Option<[u64; N]> {
    let mut values = [0; N];
    let mut first_missing: Option<usize> = None;
    let mut equal_missing_rates = true;
    let mut known = 0u64;
    for (index, count) in counts.into_iter().enumerate() {
        if let Some(count) = count {
            known = known.checked_add(count)?;
            values[index] = count;
        } else if let Some(first) = first_missing {
            equal_missing_rates &= rates[index] == rates[first];
        } else {
            first_missing = Some(index);
        }
    }
    let Some(first) = first_missing else {
        return gross.is_none_or(|total| total == known).then_some(values);
    };
    let remainder = gross?.checked_sub(known)?;
    if remainder > 0 {
        if !equal_missing_rates { return None; }
        // Only the monetary sum is determined here, not the individual counters.
        values[first] = remainder;
    }
    Some(values)
}

fn estimate_entry_cost(catalog: &ModelPricingSnapshot, provider: &str, entry: &Entry) -> Option<f64> {
    let model = entry.model.as_deref()?.trim();
    if matches!(model.to_ascii_lowercase().as_str(), "" | "default" | "unknown" | "auto") { return None; }
    let rates = catalog.resolve(model, Some(provider))?;
    let t = entry.tokens;
    let input = priced_partition(t.gross_input,
        [t.uncached_input, t.cache_read_input, t.cache_write_input],
        [rates.input_per_million, rates.cache_read_per_million.unwrap_or(rates.input_per_million),
         rates.cache_write_per_million.unwrap_or(rates.input_per_million)])?;
    let output = priced_partition(t.gross_output,
        [t.visible_output, t.reasoning_output],
        [rates.output_per_million, rates.reasoning_per_million.unwrap_or(rates.output_per_million)])?;
    catalog.estimate_cost_usd(provider, Some(model), input[0], output[0], output[1], input[1], input[2])
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::services::usage_ledger::period_meter::{
        NativeSample, NativeScope, Observation, TokenCounters,
    };
    use crate::services::usage_ledger::period_store::PreviousConsent;

    #[test]
    fn unknown_partition_is_not_fabricated_into_an_api_cost() {
        assert_eq!(priced_partition(Some(100),[Some(80),Some(20),None],[3.,0.3,3.75]),Some([80,20,0]));
        assert_eq!(priced_partition(Some(100),[None,None],[15.,15.]),Some([100,0]));
        assert_eq!(priced_partition(Some(100),[None,None],[15.,30.]),None);
        assert_eq!(priced_partition(None,[Some(100),None],[3.,3.]),None);
    }

    #[test]
    fn returns_unknown_for_unreported_providers_and_separates_bounds_and_gross() {
        let tmp = tempfile::tempdir().unwrap();
        let path = tmp.path();
        let state = period_store::migrate_consent(
            path,
            PreviousConsent {
                collection_started_at_ms: Some(1),
            },
            10,
        )
        .unwrap();
        period_store::record(
            path,
            Observation {
                scope: NativeScope {
                    profile: "test".into(),
                    provider: "codex".into(),
                    home: "bound".into(),
                    instance: None,
                    account: None,
                    thread: "native".into(),
                },
                source_id: "native-event".into(),
                runtime: "linux".into(),
                runtime_generation: "one".into(),
                occurred_at_ms: Some(19),
                observed_at_ms: 25,
                consent_generation: state.consent().generation,
                model: None,
                sample: NativeSample::Transaction {
                    tokens: TokenCounters::codex(30, 20, Some(10), Some(9)).unwrap(),
                    requests: None,
                    money: None,
                },
            },
            25,
        )
        .unwrap();
        let result = query(path, "test", vec![10, 19, 30]).unwrap();
        assert_eq!(result.providers.len(), PROVIDERS.len());
        assert!(PROVIDERS.iter().all(|provider| result.providers.contains_key(*provider)));
        assert_eq!(result.providers["dsh"].gross_total.value, None);
        assert_eq!(result.providers["codex"].gross_total.value, Some(50));
        assert_eq!(result.total.native_requests.value, None);
        assert_eq!(result.windows[0].gross_total.value, None);
        assert_eq!(result.windows[1].gross_total.value, Some(50));
        assert_eq!(result.by_model[0].model, None);
        assert!(query(path, "test", vec![30, 19]).is_err());
        let missing = query_selected(
            path,
            "test",
            vec![10, 19, 30],
            Some(Selection {
                provider: "codex".into(),
                model_id: Some("fake-current-model".into()),
                unidentified_model: false,
            }),
        )
        .unwrap();
        assert_eq!(missing.total.gross_total.value, None);
        let unknown = query_selected(
            path,
            "test",
            vec![10, 19, 30],
            Some(Selection {
                provider: "codex".into(),
                model_id: None,
                unidentified_model: true,
            }),
        )
        .unwrap();
        assert_eq!(unknown.total.gross_total.value, Some(50));
    }

    #[test]
    fn estimates_equivalent_api_usd_cost_for_unpriced_models_without_overwriting_native_money() {
        use crate::services::pricing_catalog::ModelTokenRates;
        use crate::services::usage_ledger::period_meter::Money;

        let tmp = tempfile::tempdir().unwrap();
        let path = tmp.path();
        let state = period_store::migrate_consent(
            path,
            PreviousConsent {
                collection_started_at_ms: Some(1),
            },
            10,
        )
        .unwrap();
        // 1. Subscription Claude entry with no native money -> should get Estimated USD.
        period_store::record(
            path,
            Observation {
                scope: NativeScope {
                    profile: "test".into(),
                    provider: "claude".into(),
                    home: "bound".into(),
                    instance: None,
                    account: None,
                    thread: "t1".into(),
                },
                source_id: "e1".into(),
                runtime: "linux".into(),
                runtime_generation: "g1".into(),
                occurred_at_ms: Some(15),
                observed_at_ms: 20,
                consent_generation: state.consent().generation,
                model: Some("claude-sonnet-4-5".into()),
                sample: NativeSample::Transaction {
                    tokens: TokenCounters::codex(11_000_000, 200_000, Some(10_000_000), None)
                    .unwrap(),
                    requests: Some(1),
                    money: None,
                },
            },
            20,
        )
        .unwrap();
        // 2. Paid DSH entry with native CNY money -> must preserve Reported CNY only.
        period_store::record(
            path,
            Observation {
                scope: NativeScope {
                    profile: "test".into(),
                    provider: "dsh".into(),
                    home: "bound".into(),
                    instance: None,
                    account: None,
                    thread: "t2".into(),
                },
                source_id: "e2".into(),
                runtime: "linux".into(),
                runtime_generation: "g1".into(),
                occurred_at_ms: Some(16),
                observed_at_ms: 21,
                consent_generation: state.consent().generation,
                model: Some("deepseek-chat".into()),
                sample: NativeSample::Transaction {
                    tokens: TokenCounters::codex(100_000, 50_000, None, None).unwrap(),
                    requests: Some(1),
                    money: Some(Money {
                        amount: 0.42,
                        currency: "CNY".into(),
                        kind: MoneyKind::Reported,
                    }),
                },
            },
            21,
        )
        .unwrap();
        // 3. Unknown model entry -> must not emit fake $0.00 estimated cost.
        period_store::record(
            path,
            Observation {
                scope: NativeScope {
                    profile: "test".into(),
                    provider: "codex".into(),
                    home: "bound".into(),
                    instance: None,
                    account: None,
                    thread: "t3".into(),
                },
                source_id: "e3".into(),
                runtime: "linux".into(),
                runtime_generation: "g1".into(),
                occurred_at_ms: Some(17),
                observed_at_ms: 22,
                consent_generation: state.consent().generation,
                model: None,
                sample: NativeSample::Transaction {
                    tokens: TokenCounters::codex(10_000, 5_000, None, None).unwrap(),
                    requests: Some(1),
                    money: None,
                },
            },
            22,
        )
        .unwrap();

        let mut catalog = ModelPricingSnapshot::default();
        catalog.scoped_rates.insert(
            "anthropic/claude-sonnet-4-5".into(),
            ModelTokenRates {
                input_per_million: 3.0,
                output_per_million: 15.0,
                cache_read_per_million: Some(0.3),
                cache_write_per_million: Some(3.75),
                reasoning_per_million: None,
                context_window: None,
            },
        );
        let summary =
            query_selected_with_pricing(path, "test", vec![10, 30], None, Some(&catalog)).unwrap();
        // 1M * $3 + 10M * $0.3 + 0.2M * $15 = $3 + $3 + $3 = $9.00
        let claude_est = summary.providers["claude"]
            .money
            .iter()
            .find(|m| m.currency == "USD" && m.kind == MoneyKind::Estimated)
            .expect("expected estimated USD cost for claude");
        assert!((claude_est.amount - 9.0).abs() < 1e-6);
        assert_eq!(summary.providers["dsh"].money.len(), 1);
        assert_eq!(summary.providers["dsh"].money[0].kind, MoneyKind::Reported);
        assert_eq!(summary.providers["dsh"].money[0].currency, "CNY");
        assert!(summary.providers["codex"].money.is_empty());
    }
}
