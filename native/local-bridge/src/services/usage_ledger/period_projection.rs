//! Bounded period summary for the eventual App-only endpoint. No raw receipt
//! IDs or account/home metadata cross this display contract.
use super::{
    period_meter::{Entry, MoneyKind},
    period_store,
};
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
    fn add(&mut self, entry: &Entry) {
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
            let existing = self
                .money
                .iter_mut()
                .find(|m| m.currency == money.currency && m.kind == money.kind);
            if let Some(m) = existing {
                let amount = m.amount + money.amount;
                if amount.is_finite() {
                    m.amount = amount;
                    m.observed = m.observed.saturating_add(1);
                }
            } else {
                self.money.push(CurrencyTotal {
                    currency: money.currency.clone(),
                    kind: money.kind,
                    amount: money.amount,
                    observed: 1,
                });
            }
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
        windows[index].add(entry);
        total.add(entry);
        providers
            .entry(scope.provider.clone())
            .or_default()
            .add(entry);
        models
            .entry((scope.provider.clone(), entry.model.clone()))
            .or_default()
            .add(entry);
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

#[cfg(test)]
mod tests {
    use super::*;
    use crate::services::usage_ledger::period_meter::{
        NativeSample, NativeScope, Observation, TokenCounters,
    };
    use crate::services::usage_ledger::period_store::PreviousConsent;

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
}
