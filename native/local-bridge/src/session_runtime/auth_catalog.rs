//! Unified Rust provider authentication and quota contract for SessionRuntime.
//!
//! Caches and serves per-`(profile, provider)` authentication snapshots across
//! Codex, Claude, OpenCode, ACP, AGY, and DSH without ever storing or
//! returning raw credentials.

mod observed_quota;
pub(super) mod stream;

use super::inventory_receipt::{self, Revision};
use super::{
    at_rest_catalog::{scope_filename, db},
    types::{now_ms, valid_profile, ProviderId},
};
use crate::services::storage::resolve_profile;
use axum::{
    extract::{Query, State},
    http::{header, HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    routing::get,
    Json, Router,
};

// Match Claude's interactive OAuth LOGIN_TIMEOUT (900s) so auth_catalog does not
// falsely expire a still-active sign-in attempt at the 5-minute mark.
const SIGNING_IN_TTL_MS: i64 = 15 * 60 * 1000;
const SIGNING_IN_TTL: Duration = Duration::from_secs(15 * 60);
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::{
    collections::{BTreeMap, HashMap},
    path::PathBuf,
    sync::{Arc, RwLock},
    time::{Duration, Instant},
};

/// Normalized authentication lifecycle phase shared across all providers.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub enum AuthPhase {
    #[default]
    Unknown,
    SignedOut,
    SigningIn,
    SignedIn,
    Expired,
    Error,
}

/// Normalized usage/rate-limit window (e.g. Codex primary/secondary, Claude 5h/7d).
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct QuotaWindow {
    pub id: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub label: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub used_percent: Option<f64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub remaining_percent: Option<f64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub window_duration_mins: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub resets_at_ms: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub delta_used_percent: Option<f64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub observed_at_ms: Option<i64>,
}

/// Pre-filtered, pre-labeled, normalized quota window ready for UI presentation.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CanonicalQuotaWindow {
    pub id: String,
    pub label: String,
    /// Slot role: "primary", "secondary", or "other".
    pub slot: String,
    /// Remaining share normalized to [0.0, 1.0].
    pub remaining_fraction: f64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub resets_at_ms: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub observed_at_ms: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub delta_used_percent: Option<f64>,
}

/// Fraction-verified AGY quota window (only emitted when native remainingFraction is finite in [0, 1]).
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CanonicalAgyQuotaWindow {
    pub window: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub display_name: String,
    pub remaining_fraction: f64,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub remaining_pct: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub used_pct: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reset_time: Option<String>,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub countdown: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub description: String,
}

/// Fraction-verified AGY quota group.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CanonicalAgyQuotaGroup {
    pub group_id: String,
    pub group_name: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub description: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub five_hour: Option<CanonicalAgyQuotaWindow>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub weekly: Option<CanonicalAgyQuotaWindow>,
    #[serde(default)]
    pub is_claude_shared_bucket: bool,
}

/// Strongly-typed, fraction-verified AGY quota summary.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct CanonicalAgyQuotaSummary {
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub groups: Vec<CanonicalAgyQuotaGroup>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_updated: Option<String>,
}

/// Normalized primary wallet balance projected by Rust (shared across DSH managed routes).
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CanonicalBalanceSummary {
    pub currency: String,
    pub total_balance: f64,
    pub low_threshold: f64,
    pub is_low: bool,
}

/// Optional account action links (e.g., DSH top-up / usage links).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct CanonicalAccountLinks {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub top_up_url: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub usage_url: Option<String>,
}

/// Strongly-typed Claude plan quota window (`ClaudeQuotaWindowV2` wire shape).
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CanonicalClaudeQuotaWindow {
    pub label: String,
    pub remaining: f64,
    pub used_percent: f64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reset_iso: Option<String>,
}

/// Strongly-typed Claude plan quota group (`ClaudeQuotaGroupV2` wire shape).
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CanonicalClaudeQuotaGroup {
    pub id: String,
    pub title: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub five_hour: Option<CanonicalClaudeQuotaWindow>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub weekly: Vec<CanonicalClaudeQuotaWindow>,
}

/// Strongly-typed auth/quota metadata promoted out of `ProviderAuthStatus.native_ext`.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct AuthCanonicalMeta {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub retryable: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub account_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub server_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub generation: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub codex_quota_default_limit_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub avatar_url: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub agy_quota_summary: Option<Value>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub display_quota_windows: Option<Vec<CanonicalQuotaWindow>>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub confirmed_agy_quota_summary: Option<CanonicalAgyQuotaSummary>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub normalized_balance: Option<CanonicalBalanceSummary>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub account_links: Option<CanonicalAccountLinks>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub claude_quota_groups: Option<Vec<CanonicalClaudeQuotaGroup>>,
}

fn derive_display_quota_windows(
    provider: ProviderId,
    phase: AuthPhase,
    quotas: &[QuotaWindow],
    codex_default_limit_id: Option<&str>,
) -> Option<Vec<CanonicalQuotaWindow>> {
    if phase != AuthPhase::SignedIn || quotas.is_empty() {
        return None;
    }
    let selected: Vec<&QuotaWindow> = if provider == ProviderId::Codex {
        let mut buckets: HashMap<&str, Vec<&QuotaWindow>> = HashMap::new();
        for w in quotas {
            let bucket = w.id.rsplit_once(':').map(|(b, _)| b).unwrap_or(w.id.as_str());
            buckets.entry(bucket).or_default().push(w);
        }
        if let Some(default_id) = codex_default_limit_id {
            buckets.remove(default_id).unwrap_or_default()
        } else if let Some(default_bucket) = buckets.remove("default") {
            default_bucket
        } else if buckets.len() == 1 {
            buckets.into_values().next().unwrap_or_default()
        } else {
            Vec::new()
        }
    } else {
        quotas.iter().collect()
    };
    let mut out = Vec::with_capacity(selected.len());
    for w in selected {
        let remaining_fraction = w
            .remaining_percent
            .filter(|v| v.is_finite() && (0.0..=100.0).contains(v))
            .map(|v| v / 100.0)
            .or_else(|| {
                w.used_percent
                    .filter(|v| v.is_finite() && (0.0..=100.0).contains(v))
                    .map(|v| 1.0 - v / 100.0)
            });
        let Some(remaining_fraction) = remaining_fraction else {
            continue;
        };
        let slot = if provider == ProviderId::Codex {
            if w.id.ends_with(":primary") {
                "primary"
            } else if w.id.ends_with(":secondary") {
                "secondary"
            } else {
                "other"
            }
        } else if w.window_duration_mins == Some(300) || w.id == "five_hour" {
            "primary"
        } else if w.window_duration_mins == Some(10080) || w.id == "seven_day" {
            "secondary"
        } else {
            "other"
        };
        let label = if provider != ProviderId::Codex {
            w.label
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_owned)
        } else {
            None
        }
        .unwrap_or_else(|| {
            if slot == "primary" || w.id == "five_hour" || w.id.ends_with(":primary") || w.window_duration_mins == Some(300) {
                "5h".to_owned()
            } else if slot == "secondary" || w.id == "seven_day" || w.id.ends_with(":secondary") || w.window_duration_mins == Some(10080) {
                "7d".to_owned()
            } else {
                w.id.clone()
            }
        });
        let resets_at_ms = w.resets_at_ms.filter(|&ms| ms > 0);
        let delta_used_percent = w
            .delta_used_percent
            .filter(|v| v.is_finite() && (0.01..=100.0).contains(&v.abs()));
        out.push(CanonicalQuotaWindow {
            id: w.id.clone(),
            label,
            slot: slot.to_owned(),
            remaining_fraction,
            resets_at_ms,
            observed_at_ms: w.observed_at_ms,
            delta_used_percent,
        });
    }
    (!out.is_empty()).then_some(out)
}

fn parse_confirmed_agy_window(raw: &Value, default_window: &str) -> Option<CanonicalAgyQuotaWindow> {
    let obj = raw.as_object()?;
    let remaining_fraction = obj
        .get("remainingFraction")
        .and_then(Value::as_f64)
        .filter(|v| v.is_finite() && (0.0..=1.0).contains(v))?;
    let str_field = |k: &str| obj.get(k).and_then(Value::as_str).unwrap_or_default().to_owned();
    let window = obj
        .get("window")
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
        .unwrap_or(default_window)
        .to_owned();
    let reset_time = obj
        .get("resetTime")
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
        .map(str::to_owned);
    Some(CanonicalAgyQuotaWindow {
        window,
        display_name: str_field("displayName"),
        remaining_fraction,
        remaining_pct: str_field("remainingPct"),
        used_pct: str_field("usedPct"),
        reset_time,
        countdown: str_field("countdown"),
        description: str_field("description"),
    })
}

fn is_claude_shared_bucket_token(group_id: &str, group_name: &str) -> bool {
    let combined = format!("{group_id} {group_name}").to_ascii_lowercase();
    combined
        .split(|c: char| !c.is_ascii_alphanumeric())
        .any(|tok| tok == "claude")
}

fn derive_confirmed_agy_quota_summary(raw: Option<&Value>) -> Option<CanonicalAgyQuotaSummary> {
    let obj = raw?.as_object()?;
    let raw_groups = obj.get("groups")?.as_array()?;
    let mut groups = Vec::with_capacity(raw_groups.len());
    for g in raw_groups {
        let Some(gobj) = g.as_object() else { continue };
        let group_id = gobj.get("groupId").and_then(Value::as_str).unwrap_or_default().to_owned();
        let group_name = gobj.get("groupName").and_then(Value::as_str).unwrap_or_default().to_owned();
        let description = gobj.get("description").and_then(Value::as_str).unwrap_or_default().to_owned();
        let five_hour = gobj.get("fiveHour").and_then(|v| parse_confirmed_agy_window(v, "5h"));
        let weekly = gobj.get("weekly").and_then(|v| parse_confirmed_agy_window(v, "7d"));
        let is_claude_shared_bucket = is_claude_shared_bucket_token(&group_id, &group_name);
        groups.push(CanonicalAgyQuotaGroup {
            group_id,
            group_name,
            description,
            five_hour,
            weekly,
            is_claude_shared_bucket,
        });
    }
    let last_updated = obj
        .get("lastUpdated")
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
        .map(str::to_owned);
    Some(CanonicalAgyQuotaSummary { groups, last_updated })
}

fn derive_normalized_balance(balance: Option<&Value>) -> Option<CanonicalBalanceSummary> {
    let obj = balance?.as_object()?;
    if let (Some(currency), Some(total)) = (
        obj.get("currency").and_then(Value::as_str).map(str::trim).filter(|s| !s.is_empty()),
        obj.get("totalBalance").and_then(Value::as_f64).filter(|v| v.is_finite()),
    ) {
        let low_threshold = obj
            .get("lowThreshold")
            .and_then(Value::as_f64)
            .filter(|v| v.is_finite())
            .unwrap_or(DSH_LOW_BALANCE_THRESHOLD);
        let is_low = obj
            .get("isLow")
            .and_then(Value::as_bool)
            .unwrap_or(total < low_threshold);
        return Some(CanonicalBalanceSummary {
            currency: currency.to_owned(),
            total_balance: total,
            low_threshold,
            is_low,
        });
    }
    let mut normalized = Value::Object(obj.clone());
    normalize_dsh_balance(&mut normalized);
    let nobj = normalized.as_object()?;
    let currency = nobj.get("currency")?.as_str()?.trim();
    if currency.is_empty() { return None; }
    let total = nobj.get("totalBalance")?.as_f64().filter(|v| v.is_finite())?;
    let low_threshold = nobj.get("lowThreshold").and_then(Value::as_f64).filter(|v| v.is_finite()).unwrap_or(DSH_LOW_BALANCE_THRESHOLD);
    let is_low = nobj.get("isLow").and_then(Value::as_bool).unwrap_or(total < low_threshold);
    Some(CanonicalBalanceSummary {
        currency: currency.to_owned(),
        total_balance: total,
        low_threshold,
        is_low,
    })
}

fn derive_account_links(ext: &Value) -> Option<CanonicalAccountLinks> {
    let pick = |key: &str| {
        ext.get(key)
            .or_else(|| ext.get("links").and_then(|l| l.get(key)))
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_owned)
    };
    let top_up_url = pick("topUpUrl");
    let usage_url = pick("usageUrl");
    if top_up_url.is_none() && usage_url.is_none() {
        return None;
    }
    Some(CanonicalAccountLinks { top_up_url, usage_url })
}

fn parse_claude_quota_window(raw: &Value) -> Option<CanonicalClaudeQuotaWindow> {
    let obj = raw.as_object()?;
    let label = obj.get("label").and_then(Value::as_str).map(str::trim).filter(|s| !s.is_empty())?.to_owned();
    let remaining = obj.get("remaining").and_then(Value::as_f64).filter(|v| v.is_finite() && (0.0..=1.0).contains(v))?;
    let used_percent = obj
        .get("usedPercent")
        .and_then(Value::as_f64)
        .filter(|v| v.is_finite() && (0.0..=100.0).contains(v))
        .unwrap_or_else(|| ((1.0 - remaining) * 100.0).clamp(0.0, 100.0));
    let reset_iso = obj
        .get("resetIso")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned);
    Some(CanonicalClaudeQuotaWindow { label, remaining, used_percent, reset_iso })
}

fn derive_claude_quota_groups(
    provider: ProviderId,
    phase: AuthPhase,
    ext: &Value,
    quotas: &[QuotaWindow],
) -> Option<Vec<CanonicalClaudeQuotaGroup>> {
    if provider != ProviderId::Claude || phase != AuthPhase::SignedIn {
        return None;
    }
    if let Some(raw_groups) = ext
        .get("claudeQuotaGroups")
        .or_else(|| ext.get("quotaGroups"))
        .and_then(Value::as_array)
    {
        let mut parsed = Vec::with_capacity(raw_groups.len());
        for g in raw_groups {
            let Some(gobj) = g.as_object() else { continue };
            let Some(id) = gobj.get("id").and_then(Value::as_str).map(str::trim).filter(|s| !s.is_empty()) else { continue };
            let Some(title) = gobj.get("title").and_then(Value::as_str).map(str::trim).filter(|s| !s.is_empty()) else { continue };
            let five_hour = gobj.get("fiveHour").and_then(parse_claude_quota_window);
            let weekly: Vec<CanonicalClaudeQuotaWindow> = gobj
                .get("weekly")
                .and_then(Value::as_array)
                .into_iter()
                .flatten()
                .filter_map(parse_claude_quota_window)
                .collect();
            if five_hour.is_some() || !weekly.is_empty() {
                parsed.push(CanonicalClaudeQuotaGroup {
                    id: id.to_owned(),
                    title: title.to_owned(),
                    five_hour,
                    weekly,
                });
            }
        }
        if !parsed.is_empty() {
            return Some(parsed);
        }
    }
    if quotas.is_empty() {
        return None;
    }
    let to_win = |w: &QuotaWindow, label: &str| -> Option<CanonicalClaudeQuotaWindow> {
        let remaining = w
            .remaining_percent
            .filter(|v| v.is_finite() && (0.0..=100.0).contains(v))
            .map(|v| v / 100.0)
            .or_else(|| {
                w.used_percent
                    .filter(|v| v.is_finite() && (0.0..=100.0).contains(v))
                    .map(|v| 1.0 - v / 100.0)
            })?;
        let used_percent = w
            .used_percent
            .filter(|v| v.is_finite() && (0.0..=100.0).contains(v))
            .unwrap_or_else(|| ((1.0 - remaining) * 100.0).clamp(0.0, 100.0));
        let reset_iso = w
            .resets_at_ms
            .filter(|&ms| ms > 0)
            .and_then(chrono::DateTime::from_timestamp_millis)
            .map(|dt| dt.to_rfc3339_opts(chrono::SecondsFormat::Secs, true));
        Some(CanonicalClaudeQuotaWindow {
            label: label.to_owned(),
            remaining,
            used_percent,
            reset_iso,
        })
    };
    let five = quotas.iter().find(|w| w.id == "five_hour").and_then(|w| to_win(w, "5h"));
    let week = quotas.iter().find(|w| w.id == "seven_day").and_then(|w| to_win(w, "7d"));
    let mut scoped: Vec<(String, CanonicalClaudeQuotaWindow)> = Vec::new();
    let mut seen = std::collections::HashSet::new();
    for w in quotas {
        if matches!(w.id.as_str(), "five_hour" | "seven_day") {
            continue;
        }
        let name = w
            .label
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .unwrap_or(w.id.as_str());
        if seen.insert(name.to_ascii_lowercase()) {
            if let Some(win) = to_win(w, "7d") {
                scoped.push((name.to_owned(), win));
            }
        }
    }
    if five.is_none() && week.is_none() && scoped.is_empty() {
        return None;
    }
    let mut groups = vec![CanonicalClaudeQuotaGroup {
        id: "all".to_owned(),
        title: "All models".to_owned(),
        five_hour: five.clone(),
        weekly: week.iter().cloned().collect(),
    }];
    for (name, scoped_win) in scoped {
        let mut weekly = vec![scoped_win];
        if let Some(mut all_week) = week.clone() {
            all_week.label = "7d all".to_owned();
            weekly.push(all_week);
        }
        groups.push(CanonicalClaudeQuotaGroup {
            id: format!("model:{}", name.to_ascii_lowercase()),
            title: name,
            five_hour: five.clone(),
            weekly,
        });
    }
    Some(groups)
}

/// Unified per-`(profile, provider)` authentication and quota snapshot.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ProviderAuthStatus {
    pub provider: ProviderId,
    pub profile: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub runtime_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    inventory_revision: Option<String>,
    pub phase: AuthPhase,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub account_label: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub email: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub plan: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub balance: Option<Value>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub quotas: Vec<QuotaWindow>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub auth_mode: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub login_url: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
    #[serde(default, skip_serializing_if = "Value::is_null")]
    pub native_ext: Value,
    pub updated_at_ms: i64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub quota_observed_at_ms: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub balance_observed_at_ms: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub canonical_meta: Option<AuthCanonicalMeta>,
}

impl db::Row for ProviderAuthStatus {
    const KIND: &'static str = "at_rest_auth";
    fn profile(&self) -> &str { &self.profile }
    fn provider(&self) -> ProviderId { self.provider }
    fn runtime(&self) -> Option<&str> { self.runtime_id.as_deref() }
    fn scope(&self) -> Option<&str> { None }
    fn legacy_filename(&self) -> String { format!("{}.json", scope_filename(self.provider, self.runtime())) }
    fn scrub(&mut self) {
        self.login_url = None;
        self.native_ext = scrub_native_ext(std::mem::take(&mut self.native_ext));
        self.balance = self.balance.take().map(scrub_native_ext);
    }
}

impl ProviderAuthStatus {
    pub fn unknown(profile: impl Into<String>, provider: ProviderId) -> Self {
        Self {
            provider,
            profile: profile.into(),
            runtime_id: None,
            inventory_revision: None,
            phase: AuthPhase::Unknown,
            account_label: None,
            email: None,
            plan: None,
            balance: None,
            quotas: Vec::new(),
            auth_mode: None,
            login_url: None,
            error: None,
            native_ext: Value::Null,
            updated_at_ms: now_ms(),
            quota_observed_at_ms: None,
            balance_observed_at_ms: None,
            canonical_meta: None,
        }
    }

    pub(crate) fn sync_canonical_meta(&mut self) {
        let ext = &self.native_ext;
        let trimmed = |key: &str| {
            ext.get(key)
                .and_then(Value::as_str)
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_owned)
        };
        let generation = ext.get("generation").and_then(|v| match v {
            Value::String(s) => {
                let t = s.trim();
                (!t.is_empty()).then(|| t.to_owned())
            }
            Value::Number(n) => Some(n.to_string()),
            _ => None,
        });
        let avatar_url = ["avatarUrl", "avatar_url", "picture", "avatar", "photoUrl"]
            .into_iter()
            .find_map(trimmed);
        let codex_default_limit_id = trimmed("codexQuotaDefaultLimitId");
        let agy_quota_summary = ext.get("agyQuotaSummary").filter(|v| !v.is_null()).cloned();
        let display_quota_windows = derive_display_quota_windows(
            self.provider,
            self.phase,
            &self.quotas,
            codex_default_limit_id.as_deref(),
        );
        let confirmed_agy_quota_summary =
            derive_confirmed_agy_quota_summary(agy_quota_summary.as_ref());
        let normalized_balance = derive_normalized_balance(self.balance.as_ref());
        let account_links = derive_account_links(ext);
        let claude_quota_groups = derive_claude_quota_groups(self.provider, self.phase, ext, &self.quotas);
        self.canonical_meta = Some(AuthCanonicalMeta {
            retryable: ext.get("retryable").and_then(Value::as_bool),
            account_id: trimmed("accountId"),
            server_id: trimmed("serverId"),
            generation,
            codex_quota_default_limit_id: codex_default_limit_id,
            avatar_url,
            agy_quota_summary,
            display_quota_windows,
            confirmed_agy_quota_summary,
            normalized_balance,
            account_links,
            claude_quota_groups,
        });
    }
}

/// Native authentication projection update or read-only probe.
#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AuthStatusUpdate {
    #[serde(default)]
    pub profile: Option<String>,
    pub provider: ProviderId,
    #[serde(default)]
    pub phase: Option<AuthPhase>,
    #[serde(default)]
    pub account_label: Option<String>,
    #[serde(default)]
    pub email: Option<String>,
    #[serde(default)]
    pub plan: Option<String>,
    #[serde(default)]
    pub balance: Option<Value>,
    #[serde(default)]
    pub quotas: Option<Vec<QuotaWindow>>,
    #[serde(default)]
    pub auth_mode: Option<String>,
    #[serde(default)]
    pub login_url: Option<String>,
    #[serde(default)]
    pub error: Option<String>,
    #[serde(default)]
    pub native_ext: Option<Value>,
    #[serde(default)]
    pub probe_only: bool,
}

type AuthKey = (String, ProviderId, Option<String>);

/// Profile-isolated persistent catalog of provider auth & quota snapshots.
///
/// Hydrates durable snapshots from per-profile app.sqlite3 (legacy JSON imported once)
/// on startup (zero CLI processes) and atomically persists non-transient updates without ever
/// storing raw credentials.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AcpProviderAuthEntry {
    pub provider_id: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub runtime_id: Option<String>,
    pub phase: AuthPhase,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub state: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub account_label: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub email: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub plan: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
    #[serde(default)]
    pub needs_login: bool,
    #[serde(default)]
    pub generation: u64,
    #[serde(default)]
    pub updated_at_ms: i64,
}

#[derive(Clone)]
pub struct AuthCatalog {
    entries: Arc<RwLock<HashMap<AuthKey, ProviderAuthStatus>>>,
    signing_in_started: Arc<RwLock<HashMap<AuthKey, Instant>>>,
    acp_providers: Arc<RwLock<HashMap<(String, String), AcpProviderAuthEntry>>>,
    home_dir: Option<PathBuf>,
    changes: tokio::sync::watch::Sender<u64>,
    quota_listeners: Arc<RwLock<Vec<Arc<dyn Fn(&ProviderAuthStatus) + Send + Sync>>>>,
}

impl Default for AuthCatalog {
    fn default() -> Self {
        Self {
            entries: Default::default(),
            signing_in_started: Default::default(),
            acp_providers: Default::default(),
            home_dir: None,
            changes: tokio::sync::watch::channel(0).0,
            quota_listeners: Default::default(),
        }
    }
}

impl AuthCatalog {
    pub fn new() -> Self {
        Self::default()
    }

    pub(crate) fn on_quota_update(&self, listener: Arc<dyn Fn(&ProviderAuthStatus) + Send + Sync>) {
        self.quota_listeners
            .write()
            .unwrap_or_else(|e| e.into_inner())
            .push(listener);
    }

    fn notify_quota_listeners(&self, status: &ProviderAuthStatus) {
        if status.quotas.is_empty() {
            return;
        }
        let listeners = self
            .quota_listeners
            .read()
            .unwrap_or_else(|e| e.into_inner())
            .clone();
        for listener in listeners {
            listener(status);
        }
    }

    pub(super) fn signal_change(&self) {
        self.changes.send_modify(|revision| *revision = revision.saturating_add(1));
    }

    fn subscribe_changes(&self) -> tokio::sync::watch::Receiver<u64> {
        self.changes.subscribe()
    }

    // Unlike the legacy HTTP list (one runtime or profile-wide rows), a
    // profile observation owns the complete scoped catalog, not a second cache.
    fn stream_rows(&self, profile: &str, runtime: Option<&str>) -> Vec<ProviderAuthStatus> {
        let timers = self.signing_in_started.read().unwrap_or_else(|e| e.into_inner());
        let entries = self.entries.read().unwrap_or_else(|e| e.into_inner());
        let mut rows: Vec<_> = entries.iter().filter(|((p, _, scope), status)|
            p == profile && runtime.is_none_or(|wanted| scope.as_deref() == Some(wanted)) && self.current_status(status))
            .map(|(key, status)| {
                let mut row = normalize_signing_in_timeout(status.clone(), timers.get(key).copied());
                row.login_url = None; // login transactions use the native auth stream.
                row.native_ext = scrub_native_ext(row.native_ext);
                row.sync_canonical_meta();
                row
            }).collect();
        rows.sort_by(|left,right| (left.provider.as_str(), &left.runtime_id).cmp(&(right.provider.as_str(), &right.runtime_id)));
        rows
    }

    pub fn with_home_dir(home_dir: PathBuf) -> Self {
        let mut loaded = HashMap::new();
        for mut status in db::load_profiles::<ProviderAuthStatus>(&home_dir) {
            if matches!(status.phase, AuthPhase::Unknown | AuthPhase::SigningIn) { continue; }
            status.native_ext = scrub_native_ext(status.native_ext);
            status.login_url = None;
            status.sync_canonical_meta();
            let key = (status.profile.clone(), status.provider, status.runtime_id.clone());
            loaded.insert(key, status);
        }
        Self {
            entries: Arc::new(RwLock::new(loaded)),
            signing_in_started: Arc::new(RwLock::new(HashMap::new())),
            acp_providers: Default::default(),
            home_dir: Some(home_dir),
            changes: tokio::sync::watch::channel(0).0,
            quota_listeners: Default::default(),
        }
    }

    fn persist_status(&self, status: &ProviderAuthStatus) {
        let Some(home) = self.home_dir.as_ref() else {
            return;
        };
        if !valid_profile(&status.profile)
            || status.phase == AuthPhase::SigningIn
        {
            return;
        }
        if let Err(e) = db::upsert(home, status) { eprintln!("at-rest auth persistence failed: {e}"); }
    }

    pub(crate) fn inventory_revision(&self, profile: &str, provider: ProviderId, runtime_id: Option<&str>) -> Revision {
        inventory_receipt::revision(self.home_dir.as_deref(), profile, provider, runtime_id)
    }

    fn current_status(&self, status: &ProviderAuthStatus) -> bool {
        self.inventory_revision(&status.profile, status.provider, status.runtime_id.as_deref()) == Ok(status.inventory_revision.clone())
    }

    pub fn get(&self, profile: &str, provider: ProviderId) -> Option<ProviderAuthStatus> {
        self.get_for_runtime(profile, provider, None)
    }

    pub fn get_for_runtime(&self, profile: &str, provider: ProviderId, runtime_id: Option<&str>) -> Option<ProviderAuthStatus> {
        let key = (profile.to_owned(), provider, runtime_id.map(str::to_owned));
        let started = self
            .signing_in_started
            .read()
            .unwrap_or_else(|e| e.into_inner())
            .get(&key)
            .copied();
        let guard = self.entries.read().unwrap_or_else(|e| e.into_inner());
        guard
            .get(&key)
            .filter(|status| self.current_status(status))
            .cloned()
            .map(|status| normalize_signing_in_timeout(status, started))
    }

    pub fn get_or_unknown(&self, profile: &str, provider: ProviderId) -> ProviderAuthStatus {
        self.get(profile, provider)
            .unwrap_or_else(|| ProviderAuthStatus::unknown(profile, provider))
    }

    pub fn list_for_profile(
        &self,
        profile: &str,
        provider: Option<ProviderId>,
    ) -> Vec<ProviderAuthStatus> {
        self.list_for_runtime(profile, provider, None)
    }

    pub fn list_for_runtime(&self, profile: &str, provider: Option<ProviderId>, runtime_id: Option<&str>) -> Vec<ProviderAuthStatus> {
        if let Some(provider) = provider {
            let status = self.get_for_runtime(profile, provider, runtime_id).unwrap_or_else(|| {
                let mut unknown = ProviderAuthStatus::unknown(profile, provider);
                unknown.runtime_id = runtime_id.map(str::to_owned);
                unknown
            });
            return vec![status];
        }
        let raw_items: Vec<(AuthKey, ProviderAuthStatus)> = {
            let guard = self.entries.read().unwrap_or_else(|e| e.into_inner());
            guard
                .iter()
                .filter(|((p, _, scope), status)| p == profile && scope.as_deref() == runtime_id && self.current_status(status))
                .map(|(k, v)| (k.clone(), v.clone()))
                .collect()
        };
        let timers = self
            .signing_in_started
            .read()
            .unwrap_or_else(|e| e.into_inner());
        let mut items: Vec<ProviderAuthStatus> = raw_items
            .into_iter()
            .map(|(k, v)| normalize_signing_in_timeout(v, timers.get(&k).copied()))
            .collect();
        items.sort_by(|a, b| a.provider.as_str().cmp(b.provider.as_str()));
        items
    }

    pub(crate) fn has_signing_in(&self)->bool{
        let entries=self.entries.read().unwrap_or_else(|e|e.into_inner()).iter().filter(|(_,s)|s.phase==AuthPhase::SigningIn && self.current_status(s)).map(|(k,s)|(k.clone(),s.clone())).collect::<Vec<_>>();
        let timers=self.signing_in_started.read().unwrap_or_else(|e|e.into_inner());
        entries.into_iter().any(|(key,status)|normalize_signing_in_timeout(status,timers.get(&key).copied()).phase==AuthPhase::SigningIn)
    }
    pub(crate) fn acp_providers_map(&self, profile: &str) -> serde_json::Map<String, Value> {
        let guard = self.acp_providers.read().unwrap_or_else(|e| e.into_inner());
        let mut map = serde_json::Map::new();
        for ((p, id), entry) in guard.iter() {
            if p == profile {
                if let Ok(val) = serde_json::to_value(entry) {
                    map.insert(id.clone(), val);
                }
            }
        }
        map
    }

    pub(crate) fn upsert_acp_provider(&self, profile: &str, mut entry: AcpProviderAuthEntry) -> AcpProviderAuthEntry {
        let key = (profile.to_owned(), entry.provider_id.clone());
        let updated = {
            let mut guard = self.acp_providers.write().unwrap_or_else(|e| e.into_inner());
            let next_gen = guard.get(&key).map(|prev| prev.generation.saturating_add(1)).unwrap_or(1);
            entry.generation = next_gen;
            if entry.updated_at_ms <= 0 {
                entry.updated_at_ms = now_ms();
            }
            guard.insert(key, entry.clone());
            entry
        };
        let providers_map = self.acp_providers_map(profile);
        let mut current = self.get(profile, ProviderId::Acp)
            .unwrap_or_else(|| ProviderAuthStatus::unknown(profile, ProviderId::Acp));
        if !current.native_ext.is_object() {
            current.native_ext = Value::Object(serde_json::Map::new());
        }
        if let Some(obj) = current.native_ext.as_object_mut() {
            obj.insert("acpProviders".to_owned(), Value::Object(providers_map));
        }
        let revision = self.inventory_revision(profile, ProviderId::Acp, None);
        let _ = self.upsert_observed(current, revision);
        updated
    }

    pub(crate) fn clear_acp_provider_error(&self, profile: &str, acp_provider_id: &str) {
        let key = (profile.to_owned(), acp_provider_id.to_owned());
        let changed = {
            let mut guard = self.acp_providers.write().unwrap_or_else(|e| e.into_inner());
            if let Some(entry) = guard.get_mut(&key) {
                let had = entry.error.is_some() || entry.needs_login;
                entry.error = None;
                entry.needs_login = false;
                if entry.phase == AuthPhase::Error {
                    entry.phase = AuthPhase::Unknown;
                }
                entry.generation = entry.generation.saturating_add(1);
                entry.updated_at_ms = now_ms();
                had
            } else {
                false
            }
        };
        if changed {
            let providers_map = self.acp_providers_map(profile);
            let mut current = self.get(profile, ProviderId::Acp)
                .unwrap_or_else(|| ProviderAuthStatus::unknown(profile, ProviderId::Acp));
            if !current.native_ext.is_object() {
                current.native_ext = Value::Object(serde_json::Map::new());
            }
            if let Some(obj) = current.native_ext.as_object_mut() {
                obj.insert("acpProviders".to_owned(), Value::Object(providers_map));
                obj.remove("needsLogin");
                obj.remove("acpErrorCode");
            }
            if current.error.is_some() {
                current.error = None;
            }
            let revision = self.inventory_revision(profile, ProviderId::Acp, None);
            let _ = self.upsert_observed(current, revision);
        }
    }

    /// Multiple live ACP engines do not identify a single account. Clear only
    /// the unscoped top-level projection while preserving per-engine `acpProviders`.
    pub(crate) fn clear_ambiguous_acp(&self, profile: &str) {
        let revision = self.inventory_revision(profile, ProviderId::Acp, None);
        let mut status = ProviderAuthStatus::unknown(profile, ProviderId::Acp);
        let providers_map = self.acp_providers_map(profile);
        if !providers_map.is_empty() {
            status.native_ext = json!({ "acpProviders": Value::Object(providers_map) });
        }
        let _ = self.upsert_observed(status, revision);
    }

    #[cfg(test)]
    pub fn upsert(&self, status: ProviderAuthStatus) -> ProviderAuthStatus {
        let observed = self.inventory_revision(&status.profile, status.provider, status.runtime_id.as_deref());
        self.upsert_observed(status, observed).unwrap()
    }

    pub(crate) fn upsert_observed(&self, status: ProviderAuthStatus, observed: Revision) -> Option<ProviderAuthStatus> {
        self.upsert_observed_if(status, observed, None)
    }

    pub(crate) fn upsert_observed_if(&self, mut status: ProviderAuthStatus, observed: Revision, expected: Option<&ProviderAuthStatus>) -> Option<ProviderAuthStatus> {
        let revision = observed.ok()?;
        if self.inventory_revision(&status.profile, status.provider, status.runtime_id.as_deref()) != Ok(revision.clone()) { return None; }
        status.inventory_revision = revision;
        if status.updated_at_ms <= 0 {
            status.updated_at_ms = now_ms();
        }
        status.native_ext = scrub_native_ext(status.native_ext);
        if matches!(status.phase, AuthPhase::Unknown | AuthPhase::SignedOut) {
            status.quotas.clear(); status.balance = None;
            status.quota_observed_at_ms = None; status.balance_observed_at_ms = None;
        } else {
            // New full probes carry fresh windows. CAS updates carry per-window native times.
            if expected.is_none() {
                for window in &mut status.quotas {
                    if window.observed_at_ms.is_none() { window.observed_at_ms = Some(status.updated_at_ms); }
                }
            }
            if !status.quotas.is_empty() {
                status.quota_observed_at_ms = status.quotas.iter().map(|w|w.observed_at_ms)
                    .collect::<Option<Vec<_>>>().and_then(|times| times.into_iter().min());
            }
            if status.balance.as_ref().is_some_and(|v|!v.is_null()) && status.balance_observed_at_ms.is_none() {
                status.balance_observed_at_ms = Some(status.updated_at_ms);
            }
        }
        if status.provider == ProviderId::Dsh {
            if let Some(ref mut v) = status.balance {
                normalize_dsh_balance(v);
            }
        }
        let key = (status.profile.clone(), status.provider, status.runtime_id.clone());
        {
            let mut timers = self.signing_in_started.write().unwrap_or_else(|e| e.into_inner());
            let mut guard = self.entries.write().unwrap_or_else(|e| e.into_inner());
            if !self.current_status(&status) { return None; }
            if expected.is_some_and(|expected| guard.get(&key) != Some(expected)) { return None; }
            if let Some(previous) = guard.get(&key) {
                if observed_quota::codex_observation_older(previous, &status) { return None; }
                let inventory_same = previous.inventory_revision == status.inventory_revision;
                if !inventory_same {
                    timers.remove(&key);
                } else if !matches!(status.phase, AuthPhase::SignedOut | AuthPhase::Unknown) {
                    let account_changed = status
                        .email
                        .as_deref()
                        .is_some_and(|incoming| {
                            previous
                                .email
                                .as_deref()
                                .is_some_and(|prev| !prev.eq_ignore_ascii_case(incoming))
                        })
                        || status
                            .account_label
                            .as_deref()
                            .is_some_and(|incoming| {
                                previous
                                    .account_label
                                    .as_deref()
                                    .is_some_and(|prev| !prev.eq_ignore_ascii_case(incoming))
                            });
                    if !account_changed && !observed_quota::codex_owner_changed(previous, &status) {
                        if status.quotas.is_empty() && !previous.quotas.is_empty() {
                            status.quotas = previous.quotas.clone();
                            status.quota_observed_at_ms = previous.quota_observed_at_ms;
                            if status.provider == ProviderId::Agy && status.email.as_deref().zip(previous.email.as_deref())
                                .is_some_and(|(a,b)|a.eq_ignore_ascii_case(b)) &&
                                !status.native_ext["generation"].is_null() &&
                                status.native_ext["generation"] == previous.native_ext["generation"] &&
                                status.native_ext["agyQuotaSummary"].is_null() {
                                status.native_ext["agyQuotaSummary"] = previous.native_ext["agyQuotaSummary"].clone();
                            }
                        } else if !status.quotas.is_empty() {
                            status.quotas = merge_quota_deltas(&previous.quotas, status.quotas);
                        }
                        if status.balance.as_ref().is_none_or(Value::is_null)
                            && previous.balance.is_some()
                        {
                            status.balance = previous.balance.clone();
                            status.balance_observed_at_ms = previous.balance_observed_at_ms;
                        }
                        if status.provider == ProviderId::Codex && status.native_ext.is_object()
                            && status.native_ext["codexQuotaGeneration"].as_u64().zip(previous.native_ext["codexQuotaGeneration"].as_u64()).is_some_and(|(a,b)|a==b)
                            && status.native_ext["codexQuotaEpoch"].as_u64().zip(previous.native_ext["codexQuotaEpoch"].as_u64()).is_some_and(|(a,b)|a==b) {
                            for field in ["codexQuotaDefaultLimitId","codexQuotaOwner"] {
                                if status.native_ext[field].is_null() {
                                    if let Some(value)=previous.native_ext[field].as_str() {status.native_ext[field]=json!(value);}
                                }
                            }
                        }
                    }
                }
            }
            if status.phase == AuthPhase::SigningIn {
                timers.entry(key.clone()).or_insert_with(Instant::now);
            } else {
                timers.remove(&key);
            }
            status.sync_canonical_meta();
            guard.insert(key, status.clone());
            self.persist_status(&status);
        }
        self.signal_change();
        let valid = self.current_status(&status);
        if valid {
            self.notify_quota_listeners(&status);
        }
        valid.then_some(status)
    }

    pub fn apply_update(&self, profile: &str, update: AuthStatusUpdate) -> ProviderAuthStatus {
        self.apply_update_for_runtime(profile, None, update)
    }

    pub fn apply_update_for_runtime(&self, profile: &str, runtime_id: Option<&str>, update: AuthStatusUpdate) -> ProviderAuthStatus {
        if update.probe_only {
            return self.list_for_runtime(profile, Some(update.provider), runtime_id).remove(0);
        }
        let revision = match self.inventory_revision(profile, update.provider, runtime_id) {
            Ok(revision) => revision,
            Err(()) => { let mut unknown = ProviderAuthStatus::unknown(profile,update.provider); unknown.runtime_id=runtime_id.map(str::to_owned); return unknown; }
        };
        // Keep the catalog's existing timer→entry lock order so persistence
        // and the native evidence revision cannot be overtaken by another update.
        let mut timers = self.signing_in_started.write().unwrap_or_else(|e| e.into_inner());
        let mut guard = self.entries.write().unwrap_or_else(|e| e.into_inner());
        let entry = guard.entry((profile.to_owned(), update.provider, runtime_id.map(str::to_owned)))
            .or_insert_with(|| {
                let mut unknown = ProviderAuthStatus::unknown(profile, update.provider);
                unknown.runtime_id = runtime_id.map(str::to_owned);
                unknown
            });

        let inventory_changed = entry.inventory_revision != revision;
        if inventory_changed {
            *entry = ProviderAuthStatus::unknown(profile, update.provider);
            entry.runtime_id = runtime_id.map(str::to_owned);
            entry.inventory_revision = revision;
        }
        if let Some(phase) = update.phase {
            entry.phase = phase;
            match phase {
                AuthPhase::SignedIn => {
                    if update.login_url.is_none() { entry.login_url = None; }
                    if update.error.is_none() { entry.error = None; }
                }
                AuthPhase::SignedOut => {
                    entry.account_label = None;
                    entry.email = None;
                    entry.plan = None;
                    entry.balance = None;
                    entry.quotas.clear();
                    entry.quota_observed_at_ms = None;
                    entry.balance_observed_at_ms = None;
                    entry.auth_mode = None;
                    entry.login_url = None;
                    entry.error = None;
                    entry.native_ext = Value::Null;
                }
                _ => {}
            }
        }
        let next_account_label = update.account_label.map(non_empty);
        let next_email = update.email.map(non_empty);
        let account_changed = next_email
            .as_ref()
            .and_then(|v| v.as_deref())
            .is_some_and(|incoming| {
                entry
                    .email
                    .as_deref()
                    .is_some_and(|prev| !prev.eq_ignore_ascii_case(incoming))
            })
            || next_account_label
                .as_ref()
                .and_then(|v| v.as_deref())
                .is_some_and(|incoming| {
                    entry
                        .account_label
                        .as_deref()
                        .is_some_and(|prev| !prev.eq_ignore_ascii_case(incoming))
                });
        if account_changed {
            entry.balance = None; entry.quotas.clear();
            entry.balance_observed_at_ms = None; entry.quota_observed_at_ms = None;
            if let Some(ext) = entry.native_ext.as_object_mut() { ext.remove("agyQuotaSummary"); }
        }
        if let Some(v) = next_account_label { entry.account_label = v; }
        if let Some(v) = next_email { entry.email = v; }
        if let Some(v) = update.plan { entry.plan = non_empty(v); }
        if let Some(mut v) = update.balance {
            if !v.is_null() {
                if update.provider == ProviderId::Dsh {
                    normalize_dsh_balance(&mut v);
                }
                entry.balance = Some(v);
                entry.balance_observed_at_ms = Some(now_ms());
            } else if entry.phase == AuthPhase::SignedOut || inventory_changed || account_changed {
                entry.balance = None;
                entry.balance_observed_at_ms = None;
            }
        }
        if let Some(mut v) = update.quotas {
            if !v.is_empty() {
                let observed = now_ms();
                for window in &mut v { window.observed_at_ms = Some(observed); }
                entry.quota_observed_at_ms = Some(observed);
                entry.quotas = merge_quota_deltas(&entry.quotas, v);
            } else if update.phase.is_none()
                || entry.phase == AuthPhase::SignedOut
                || inventory_changed
                || account_changed
            {
                entry.quotas.clear();
                entry.quota_observed_at_ms = None;
            }
        }
        if matches!(entry.phase, AuthPhase::Unknown | AuthPhase::SignedOut) {
            entry.quotas.clear(); entry.balance = None;
            entry.quota_observed_at_ms = None; entry.balance_observed_at_ms = None;
        }
        if let Some(v) = update.auth_mode { entry.auth_mode = non_empty(v); }
        if let Some(v) = update.login_url { entry.login_url = non_empty(v); }
        if let Some(v) = update.error { entry.error = non_empty(v); }
        if let Some(ext) = update.native_ext { merge_native_ext(&mut entry.native_ext, ext); }
        if let Some(err_msg) = entry.error.as_deref() {
            if is_revoked_auth_error(err_msg) {
                let already_set = entry
                    .native_ext
                    .as_object()
                    .and_then(|m| m.get("retryable"))
                    .is_some();
                if !already_set {
                    merge_native_ext(&mut entry.native_ext, json!({ "retryable": false }));
                }
            }
        }
        entry.updated_at_ms = now_ms();
        entry.sync_canonical_meta();
        let result = entry.clone();
        let key = (profile.to_owned(), update.provider, runtime_id.map(str::to_owned));
        if inventory_changed { timers.remove(&key); }
        if result.phase == AuthPhase::SigningIn {
            timers.entry(key).or_insert_with(Instant::now);
        } else {
            timers.remove(&key);
        }
        self.persist_status(&result);
        drop(guard);
        drop(timers);
        self.signal_change();
        self.notify_quota_listeners(&result);
        result
    }

    pub fn routes<S: Clone + Send + Sync + 'static>(&self) -> Router<S> {
        Router::new()
            .route(
                "/api/v2/auth/status",
                get(get_auth_status),
            )
            .with_state(self.clone())
    }
}

fn non_empty(raw: String) -> Option<String> {
    let trimmed = raw.trim();
    (!trimmed.is_empty()).then(|| trimmed.to_owned())
}

const DSH_LOW_BALANCE_THRESHOLD: f64 = 5.0;

fn merge_quota_deltas(previous: &[QuotaWindow], mut next: Vec<QuotaWindow>) -> Vec<QuotaWindow> {
    for window in &mut next {
        if window.delta_used_percent.is_some() {
            continue;
        }
        let Some(new_used) = window.used_percent.filter(|v| v.is_finite()) else {
            continue;
        };
        let Some(prev) = previous.iter().find(|p| p.id == window.id) else {
            continue;
        };
        // Only compute delta within the same quota window (ignore reset rollovers).
        if let (Some(prev_reset), Some(next_reset)) = (prev.resets_at_ms, window.resets_at_ms) {
            if next_reset > prev_reset + 60_000 {
                continue;
            }
        }
        if let Some(old_used) = prev.used_percent.filter(|v| v.is_finite()) {
            let delta = ((new_used - old_used) * 100.0).round() / 100.0;
            if delta >= 0.01 {
                window.delta_used_percent = Some(delta);
            }
        }
    }
    next
}

fn normalize_dsh_balance(balance: &mut Value) {
    let Some(obj) = balance.as_object_mut() else {
        return;
    };
    let mut totals_by_currency: BTreeMap<String, f64> = BTreeMap::new();
    for key in ["recharge", "bonus"] {
        if let Some(wallets) = obj.get(key).and_then(Value::as_array) {
            for wallet in wallets {
                let Some(currency) = wallet
                    .get("currency")
                    .and_then(Value::as_str)
                    .map(|s| s.trim().to_ascii_uppercase())
                    .filter(|s| !s.is_empty()) else { continue; };
                let amount = wallet
                    .get("balance")
                    .and_then(|v| {
                        v.as_f64()
                            .or_else(|| v.as_str().and_then(|s| s.trim().parse::<f64>().ok()))
                    })
                    .filter(|v| v.is_finite() && *v >= 0.0);
                if let Some(amount) = amount {
                    *totals_by_currency.entry(currency).or_insert(0.0) += amount;
                }
            }
        }
    }
    let primary = totals_by_currency
        .get("CNY")
        .map(|v| ("CNY".to_owned(), *v))
        .or_else(|| totals_by_currency.into_iter().next());
    if let Some((currency, total)) = primary {
        let rounded = (total * 100.0).round() / 100.0;
        if !rounded.is_finite() { return; }
        obj.insert("currency".to_owned(), json!(currency));
        obj.insert("totalBalance".to_owned(), json!(rounded));
        obj.insert("lowThreshold".to_owned(), json!(DSH_LOW_BALANCE_THRESHOLD));
        obj.insert("isLow".to_owned(), json!(rounded < DSH_LOW_BALANCE_THRESHOLD));
    }
}

fn is_revoked_auth_error(message: &str) -> bool {
    let lower = message.to_ascii_lowercase();
    [
        "invalid_grant",
        "token_revoked",
        "revoked",
        "unauthorized_client",
        "access_denied",
        "account_suspended",
    ]
    .iter()
    .any(|needle| lower.contains(needle))
}

fn normalize_signing_in_timeout(
    mut status: ProviderAuthStatus,
    monotonic_started: Option<Instant>,
) -> ProviderAuthStatus {
    if status.phase == AuthPhase::SigningIn {
        let timed_out = match monotonic_started {
            Some(started) => started.elapsed() > SIGNING_IN_TTL,
            None => now_ms().saturating_sub(status.updated_at_ms) > SIGNING_IN_TTL_MS,
        };
        if timed_out {
            status.phase = AuthPhase::Error;
            status.login_url = None;
            status.error = Some("Sign-in timed out".to_owned());
        }
    }
    status
}

fn is_sensitive_ext_key(key: &str) -> bool {
    let lower = key.to_ascii_lowercase();
    [
        "token",
        "secret",
        "password",
        "api_key",
        "apikey",
        "authorization",
        "cookie",
        "credential",
        "private_key",
    ]
    .iter()
    .any(|needle| lower.contains(needle))
}

pub(super) fn scrub_native_ext(value: Value) -> Value {
    match value {
        Value::Object(map) => Value::Object(
            map.into_iter()
                .filter(|(k, _)| !is_sensitive_ext_key(k))
                .map(|(k, v)| (k, scrub_native_ext(v)))
                .collect(),
        ),
        Value::Array(items) => Value::Array(items.into_iter().map(scrub_native_ext).collect()),
        other => other,
    }
}

fn merge_native_ext(target: &mut Value, patch: Value) {
    let sanitized = scrub_native_ext(patch);
    match (target, sanitized) {
        (slot, Value::Null) => *slot = Value::Null,
        (Value::Object(dst), Value::Object(src)) => {
            for (k, v) in src {
                if v.is_null() {
                    dst.remove(&k);
                } else {
                    dst.insert(k, v);
                }
            }
        }
        (slot, Value::Object(src)) => {
            let filtered = src.into_iter().filter(|(_, v)| !v.is_null()).collect();
            *slot = Value::Object(filtered);
        }
        (slot, other) => *slot = other,
    }
}

pub(super) fn no_store_response(body: Value) -> Response {
    (
        StatusCode::OK,
        [(header::CACHE_CONTROL, "no-store, private")],
        Json(body),
    )
        .into_response()
}

fn resolve_request_profile(
    headers: &HeaderMap,
    profile_override: Option<&str>,
) -> Result<String, Response> {
    match profile_override {
        Some(raw) if valid_profile(raw.trim()) => Ok(raw.trim().to_owned()),
        Some(_) => Err(bad_request("Invalid profile")),
        None => resolve_profile(headers).map_err(|err| bad_request(&err.to_string())),
    }
}

fn bad_request(message: &str) -> Response {
    (
        StatusCode::BAD_REQUEST,
        Json(json!({ "success": false, "error": message })),
    )
        .into_response()
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct StatusQuery {
    profile: Option<String>,
    provider: Option<String>,
    runtime_id: Option<String>,
}

async fn get_auth_status(
    State(catalog): State<AuthCatalog>,
    headers: HeaderMap,
    Query(query): Query<StatusQuery>,
) -> Response {
    let profile = match resolve_request_profile(&headers, query.profile.as_deref()) {
        Ok(p) => p,
        Err(resp) => return resp,
    };
    let provider = match query.provider.as_deref() {
        Some(raw) => match ProviderId::parse(raw) {
            Some(p) => Some(p),
            None => return bad_request("Unsupported provider"),
        },
        None => None,
    };
    if query.runtime_id.as_deref().is_some_and(|id| id.trim().is_empty() || id.trim()!=id || id.chars().any(char::is_control)) { return bad_request("Invalid runtimeId"); }
    let statuses = catalog.list_for_runtime(&profile, provider, query.runtime_id.as_deref());
    catalog.signal_change();
    let body = if provider.is_some() {
        json!({ "success": true, "profile": profile, "status": statuses.first(), "statuses": statuses })
    } else {
        json!({ "success": true, "profile": profile, "statuses": statuses })
    };
    no_store_response(body)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::services::storage::ENV_HEADER;

    fn update_from(value: Value) -> AuthStatusUpdate {
        serde_json::from_value(value).unwrap()
    }

    #[test]
    fn isolates_auth_state_strictly_across_profiles() {
        let catalog = AuthCatalog::new();
        catalog.apply_update("work", update_from(json!({
            "provider": "codex", "phase": "signedIn", "accountLabel": "Work Codex",
            "email": "dev@work.example", "plan": "pro", "authMode": "chatgpt",
            "nativeExt": { "workspace": "corp" }
        })));
        catalog.apply_update("personal", update_from(json!({ "provider": "codex", "phase": "signedOut" })));

        let work = catalog.get_or_unknown("work", ProviderId::Codex);
        let personal = catalog.get_or_unknown("personal", ProviderId::Codex);
        let default_status = catalog.get_or_unknown("default", ProviderId::Codex);

        assert_eq!(work.phase, AuthPhase::SignedIn);
        assert_eq!(work.email.as_deref(), Some("dev@work.example"));
        assert_eq!(personal.phase, AuthPhase::SignedOut);
        assert!(personal.email.is_none());
        assert_eq!(default_status.phase, AuthPhase::Unknown);
        assert!(catalog.list_for_profile("default", None).is_empty());
        assert_eq!(catalog.list_for_profile("work", None).len(), 1);
    }

    #[test]
    fn login_and_logout_state_transitions_clear_stale_fields() {
        let catalog = AuthCatalog::new();
        let signing_in = catalog.apply_update("default", update_from(json!({
            "provider": "claude", "phase": "signingIn", "authMode": "claudeai",
            "loginUrl": "https://claude.ai/oauth/authorize?state=abc",
            "nativeExt": { "loginId": "lg-1" }
        })));
        assert_eq!(signing_in.phase, AuthPhase::SigningIn);
        assert_eq!(signing_in.login_url.as_deref(), Some("https://claude.ai/oauth/authorize?state=abc"));

        let signed_in = catalog.apply_update("default", update_from(json!({
            "provider": "claude", "phase": "signedIn", "accountLabel": "Claude Max",
            "email": "alice@example.com", "plan": "max",
            "quotas": [{ "id": "5h", "label": "5-hour window", "usedPercent": 42.5, "remainingPercent": 57.5, "windowDurationMins": 300, "resetsAtMs": 1760000000000_i64 }],
            "nativeExt": { "orgId": "org-9" }
        })));
        assert_eq!(signed_in.phase, AuthPhase::SignedIn);
        assert!(signed_in.login_url.is_none());
        assert_eq!(signed_in.auth_mode.as_deref(), Some("claudeai"));
        assert_eq!(signed_in.native_ext["loginId"], "lg-1");
        assert_eq!(signed_in.native_ext["orgId"], "org-9");

        let expired = catalog.apply_update("default", update_from(json!({
            "provider": "claude", "phase": "expired", "error": "OAuth token expired"
        })));
        assert_eq!(expired.phase, AuthPhase::Expired);
        assert_eq!(expired.error.as_deref(), Some("OAuth token expired"));

        let signed_out = catalog.apply_update("default", update_from(json!({
            "provider": "claude", "phase": "signedOut"
        })));
        assert_eq!(signed_out.phase, AuthPhase::SignedOut);
        assert!(signed_out.account_label.is_none() && signed_out.email.is_none() && signed_out.plan.is_none());
        assert!(signed_out.quotas.is_empty() && signed_out.login_url.is_none() && signed_out.error.is_none());
        assert!(signed_out.native_ext.is_null());
    }

    #[test]
    fn preserves_multi_provider_quotas_balance_and_native_ext() {
        let catalog = AuthCatalog::new();
        catalog.apply_update("default", update_from(json!({
            "provider": "codex", "phase": "signedIn", "accountLabel": "Codex Plus",
            "email": "codex@example.com", "plan": "plus", "authMode": "chatgptDeviceCode",
            "quotas": [
                { "id": "primary", "label": "5h", "usedPercent": 18.0, "remainingPercent": 82.0, "windowDurationMins": 300, "resetsAtMs": 1760000123000_i64 },
                { "id": "secondary", "label": "7d", "usedPercent": 35.0, "remainingPercent": 65.0, "windowDurationMins": 10080, "resetsAtMs": 1760500000000_i64 }
            ],
            "nativeExt": { "userCode": "ABCD-1234" }
        })));
        catalog.apply_update("default", update_from(json!({
            "provider": "dsh", "phase": "signedIn", "accountLabel": "DeepSeek Official",
            "balance": { "currency": "CNY", "totalBalance": "48.50" },
            "authMode": "oauth",
            "nativeExt": { "stage": "finishing", "topUpUrl": "https://platform.deepseek.com" }
        })));

        let list = catalog.list_for_profile("default", None);
        assert_eq!(list.len(), 2);
        assert_eq!(list[0].provider, ProviderId::Codex);
        assert_eq!(list[0].quotas.len(), 2);
        assert_eq!(list[0].native_ext["userCode"], "ABCD-1234");
        assert_eq!(list[1].provider, ProviderId::Dsh);
        assert_eq!(list[1].balance.as_ref().unwrap()["totalBalance"], "48.50");
        assert_eq!(list[1].native_ext["topUpUrl"], "https://platform.deepseek.com");
    }

    #[tokio::test]
    async fn http_routes_enforce_profile_isolation_and_retire_fake_auth_writes() {
        let catalog = AuthCatalog::new();
        catalog.apply_update_for_runtime("team-a", Some("runtime-a"), update_from(json!({
            "provider": "opencode", "phase": "signedIn", "accountLabel": "Native scoped account"
        })));
        let app: Router = catalog.routes();
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        let server = tokio::spawn(async move { let _ = axum::serve(listener, app).await; });
        let client = reqwest::Client::new();

        let probe_other: Value = client
            .get(format!("{base}/api/v2/auth/status?provider=opencode"))
            .header(ENV_HEADER, "shared:team-b")
            .send().await.unwrap().json().await.unwrap();
        assert_eq!(probe_other["profile"], "team-b");
        assert_eq!(probe_other["status"]["phase"], "unknown");

        for action in ["login", "logout"] {
            let response = client
                .post(format!("{base}/api/v2/auth/{action}"))
                .header(ENV_HEADER, "shared:team-a")
                .json(&json!({ "provider": "opencode" }))
                .send().await.unwrap();
            assert_eq!(response.status(), reqwest::StatusCode::NOT_FOUND);
        }
        let scoped = catalog.get_for_runtime("team-a", ProviderId::Opencode, Some("runtime-a")).unwrap();
        assert_eq!(scoped.phase, AuthPhase::SignedIn);
        assert_eq!(scoped.account_label.as_deref(), Some("Native scoped account"));

        server.abort();
    }

    #[test]
    fn transient_error_preserves_account_and_revoked_error_disables_retry() {
        let catalog = AuthCatalog::new();
        catalog.apply_update(
            "default",
            AuthStatusUpdate {
                profile: None,
                provider: ProviderId::Codex,
                phase: Some(AuthPhase::SignedIn),
                account_label: Some("Alice".to_owned()),
                email: Some("alice@example.com".to_owned()),
                plan: Some("Pro".to_owned()),
                balance: None,
                quotas: None,
                auth_mode: Some("oauth".to_owned()),
                login_url: None,
                error: None,
                native_ext: None,
                probe_only: false,
            },
        );
        // Transient network error preserves existing account metadata
        let transient = catalog.apply_update(
            "default",
            AuthStatusUpdate {
                profile: None,
                provider: ProviderId::Codex,
                phase: Some(AuthPhase::Error),
                account_label: None,
                email: None,
                plan: None,
                balance: None,
                quotas: None,
                auth_mode: None,
                login_url: None,
                error: Some("Network offline".to_owned()),
                native_ext: None,
                probe_only: false,
            },
        );
        assert_eq!(transient.account_label.as_deref(), Some("Alice"));
        assert_eq!(transient.email.as_deref(), Some("alice@example.com"));
        assert!(transient.native_ext.get("retryable").is_none());

        // Revoked credential error marks retryable=false
        let revoked = catalog.apply_update(
            "default",
            AuthStatusUpdate {
                profile: None,
                provider: ProviderId::Codex,
                phase: Some(AuthPhase::Expired),
                account_label: None,
                email: None,
                plan: None,
                balance: None,
                quotas: None,
                auth_mode: None,
                login_url: None,
                error: Some("OAuth error: invalid_grant (token revoked)".to_owned()),
                native_ext: None,
                probe_only: false,
            },
        );
        assert_eq!(revoked.native_ext["retryable"], json!(false));
    }
}

#[cfg(test)]
mod inventory_auth_tests {
    use super::*;
    #[test]
    fn scoped_receipts_clear_old_auth_metadata_without_cross_profile_or_runtime_bleed() {
        let dir = tempfile::tempdir().unwrap();
        let catalog = AuthCatalog::with_home_dir(dir.path().to_path_buf());
        let a = Some("app:linux:debian");
        let b = Some("app:linux:ubuntu");
        for (profile,runtime) in [("default",a),("work",a),("default",b),("default",None)] {
            let mut status=ProviderAuthStatus::unknown(profile,ProviderId::Acp); status.runtime_id=runtime.map(str::to_owned); status.phase=AuthPhase::SignedIn;
            status.account_label=Some("Original".into()); catalog.upsert(status);
        }
        let old=catalog.inventory_revision("default",ProviderId::Acp,a);
        let mut late=catalog.get_for_runtime("default",ProviderId::Acp,a).unwrap();
        inventory_receipt::publish_fixture(dir.path(),ProviderId::Acp,Some("default"),a,&"b".repeat(32));
        assert!(catalog.get_for_runtime("default",ProviderId::Acp,a).is_none());
        assert!(catalog.get_for_runtime("work",ProviderId::Acp,a).is_some());
        assert!(catalog.get_for_runtime("default",ProviderId::Acp,b).is_some());
        assert!(catalog.upsert_observed(late.clone(),old).is_none());
        let cold=AuthCatalog::with_home_dir(dir.path().to_path_buf());
        assert!(cold.get_for_runtime("default",ProviderId::Acp,a).is_none());
        late.account_label=Some("Fresh".into()); cold.upsert(late);
        assert_eq!(AuthCatalog::with_home_dir(dir.path().to_path_buf()).get_for_runtime("default",ProviderId::Acp,a).unwrap().account_label.as_deref(),Some("Fresh"));
        assert_eq!(cold.get("default",ProviderId::Acp).unwrap().phase, AuthPhase::SignedIn);
        cold.clear_ambiguous_acp("default");
        assert_eq!(cold.get("default",ProviderId::Acp).unwrap().phase, AuthPhase::Unknown);
        let mut refreshed=ProviderAuthStatus::unknown("default",ProviderId::Acp);
        refreshed.phase=AuthPhase::SignedIn; cold.upsert(refreshed);
        inventory_receipt::publish_fixture(dir.path(),ProviderId::Acp,None,None,&"c".repeat(32));
        assert!(cold.get("default",ProviderId::Acp).is_none());
        assert!(cold.get_for_runtime("default",ProviderId::Acp,a).is_none());
        assert!(cold.get_for_runtime("work",ProviderId::Acp,a).is_none());
        assert!(cold.get_for_runtime("default",ProviderId::Acp,b).is_none());
    }

    #[test]
    fn dsh_wallets_without_currency_never_fabricate_cny() {
        let mut balance = json!({"recharge":[{"balance":"100"},{"currency":" ","balance":"50"},{"currency":"USD","balance":"4.20"}]});
        normalize_dsh_balance(&mut balance);
        assert_eq!(balance["currency"], "USD");
        assert_eq!(balance["totalBalance"], 4.2);
        let mut empty = json!({"recharge":[{"balance":"100"}]});
        normalize_dsh_balance(&mut empty);
        assert!(empty.get("totalBalance").is_none());
    }

    #[test]
    fn preserves_quotas_and_balance_on_empty_refresh_computes_deltas_and_normalizes_dsh_balance() {
        let dir = tempfile::tempdir().unwrap();
        let catalog = AuthCatalog::with_home_dir(dir.path().to_path_buf());
        let first = catalog.apply_update(
            "default",
            AuthStatusUpdate {
                profile: Some("default".into()),
                provider: ProviderId::Codex,
                phase: Some(AuthPhase::SignedIn),
                account_label: Some("Alice".into()),
                email: Some("alice@example.com".into()),
                plan: Some("pro".into()),
                balance: None,
                quotas: Some(vec![QuotaWindow {
                    id: "codex:primary".into(),
                    label: Some("5h".into()),
                    used_percent: Some(20.0),
                    remaining_percent: Some(80.0),
                    window_duration_mins: Some(300),
                    resets_at_ms: Some(1_700_000_000_000),
                    delta_used_percent:None,observed_at_ms:None,
                }]),
                auth_mode: None,
                login_url: None,
                error: None,
                native_ext: None,
                probe_only: false,
            },
        );
        assert_eq!(first.quotas.len(), 1);
        assert_eq!(first.quotas[0].delta_used_percent, None);

        // Empty quotas refresh preserves previous quotas.
        let empty_refresh = catalog.apply_update(
            "default",
            AuthStatusUpdate {
                profile: Some("default".into()),
                provider: ProviderId::Codex,
                phase: Some(AuthPhase::SignedIn),
                account_label: None,
                email: None,
                plan: None,
                balance: Some(Value::Null),
                quotas: Some(vec![]),
                auth_mode: None,
                login_url: None,
                error: None,
                native_ext: None,
                probe_only: false,
            },
        );
        assert_eq!(empty_refresh.quotas.len(), 1);
        assert_eq!(empty_refresh.quotas[0].used_percent, Some(20.0));

        // Subsequent update in the same reset window records deltaUsedPercent.
        let second = catalog.apply_update(
            "default",
            AuthStatusUpdate {
                profile: Some("default".into()),
                provider: ProviderId::Codex,
                phase: Some(AuthPhase::SignedIn),
                account_label: None,
                email: None,
                plan: None,
                balance: None,
                quotas: Some(vec![QuotaWindow {
                    id: "codex:primary".into(),
                    label: Some("5h".into()),
                    used_percent: Some(27.5),
                    remaining_percent: Some(72.5),
                    window_duration_mins: Some(300),
                    resets_at_ms: Some(1_700_000_000_000),
                    delta_used_percent:None,observed_at_ms:None,
                }]),
                auth_mode: None,
                login_url: None,
                error: None,
                native_ext: None,
                probe_only: false,
            },
        );
        assert_eq!(second.quotas[0].delta_used_percent, Some(7.5));

        // SignedOut clears quotas cleanly.
        let signed_out = catalog.apply_update(
            "default",
            AuthStatusUpdate {
                profile: Some("default".into()),
                provider: ProviderId::Codex,
                phase: Some(AuthPhase::SignedOut),
                account_label: None,
                email: None,
                plan: None,
                balance: None,
                quotas: Some(vec![]),
                auth_mode: None,
                login_url: None,
                error: None,
                native_ext: None,
                probe_only: false,
            },
        );
        assert!(signed_out.quotas.is_empty());

        // DSH balance normalizes recharge + bonus into totalBalance & isLow.
        let dsh = catalog.apply_update(
            "default",
            AuthStatusUpdate {
                profile: Some("default".into()),
                provider: ProviderId::Dsh,
                phase: Some(AuthPhase::SignedIn),
                account_label: None,
                email: None,
                plan: None,
                balance: Some(json!({
                    "recharge": [{"currency": "CNY", "balance": "3.20"}],
                    "bonus": [{"currency": "CNY", "balance": "1.10"}]
                })),
                quotas: None,
                auth_mode: None,
                login_url: None,
                error: None,
                native_ext: None,
                probe_only: false,
            },
        );
        let bal = dsh.balance.unwrap();
        assert_eq!(bal["currency"], "CNY");
        assert_eq!(bal["totalBalance"], 4.3);
        assert_eq!(bal["lowThreshold"], 5.0);
        assert_eq!(bal["isLow"], true);

        // Observed probe refresh (upsert_observed path) also retains quotas & computes deltas.
        let mut probed = ProviderAuthStatus::unknown("default", ProviderId::Claude);
        probed.phase = AuthPhase::SignedIn;
        probed.email = Some("bob@example.com".into());
        probed.quotas = vec![QuotaWindow {
            id: "claude:5h".into(),
            label: Some("5h".into()),
            used_percent: Some(30.0),
            remaining_percent: Some(70.0),
            window_duration_mins: Some(300),
            resets_at_ms: Some(1_700_000_000_000),
            delta_used_percent:None,observed_at_ms:None,
        }];
        catalog.upsert(probed);

        let mut empty_probe = ProviderAuthStatus::unknown("default", ProviderId::Claude);
        empty_probe.phase = AuthPhase::SignedIn;
        empty_probe.email = Some("bob@example.com".into());
        let retained = catalog.upsert(empty_probe);
        assert_eq!(retained.quotas.len(), 1);
        assert_eq!(retained.quotas[0].used_percent, Some(30.0));

        let mut next_probe = ProviderAuthStatus::unknown("default", ProviderId::Claude);
        next_probe.phase = AuthPhase::SignedIn;
        next_probe.email = Some("bob@example.com".into());
        next_probe.quotas = vec![QuotaWindow {
            id: "claude:5h".into(),
            label: Some("5h".into()),
            used_percent: Some(42.5),
            remaining_percent: Some(57.5),
            window_duration_mins: Some(300),
            resets_at_ms: Some(1_700_000_000_000),
            delta_used_percent:None,observed_at_ms:None,
        }];
        let with_delta = catalog.upsert(next_probe);
        assert_eq!(with_delta.quotas[0].delta_used_percent, Some(12.5));
    }
    #[test]
    fn auth_refresh_does_not_renew_measurements_and_unknown_survives_restart() {
        let dir=tempfile::tempdir().unwrap();
        let catalog=AuthCatalog::with_home_dir(dir.path().to_path_buf());
        let mut first=ProviderAuthStatus::unknown("default",ProviderId::Acp);
        first.phase=AuthPhase::SignedIn; first.updated_at_ms=10;
        first.email=Some("owner@example.invalid".into());
        first.quotas=vec![QuotaWindow{id:"a".into(),label:None,used_percent:Some(10.0),
            remaining_percent:Some(90.0),window_duration_mins:None,resets_at_ms:None,delta_used_percent:None,observed_at_ms:None}];
        first.balance=Some(json!({"currency":"USD","totalBalance":1}));
        let saved=catalog.upsert(first);
        let mut refresh=ProviderAuthStatus::unknown("default",ProviderId::Acp);
        refresh.phase=AuthPhase::SignedIn; refresh.email=saved.email.clone(); refresh.updated_at_ms=100;
        let saved=catalog.upsert(refresh);
        assert_eq!(saved.updated_at_ms,100);
        assert_eq!(saved.quota_observed_at_ms,Some(10));
        assert_eq!(saved.balance_observed_at_ms,Some(10));
        assert_eq!(saved.quotas[0].observed_at_ms,Some(10));
        let cold=AuthCatalog::with_home_dir(dir.path().to_path_buf());
        assert_eq!(cold.get("default",ProviderId::Acp).unwrap().quota_observed_at_ms,Some(10));
        cold.clear_ambiguous_acp("default");
        assert!(AuthCatalog::with_home_dir(dir.path().to_path_buf()).get("default",ProviderId::Acp).is_none());
    }

    #[test]
    fn auth_canonical_meta_derives_from_native_ext_and_ignores_forged_input() {
        let catalog = AuthCatalog::new();
        let mut status = ProviderAuthStatus::unknown("default", ProviderId::Codex);
        status.phase = AuthPhase::SignedIn;
        status.native_ext = json!({
            "retryable": false,
            "accountId": "acct-9",
            "serverId": "srv-1",
            "generation": 42,
            "codexQuotaDefaultLimitId": "codex_primary",
            "avatar_url": "https://example.com/a.png",
            "agyQuotaSummary": {"groups": [{"groupId": "gemini"}]}
        });
        status.canonical_meta = Some(AuthCanonicalMeta {
            retryable: Some(true),
            account_id: Some("forged".into()),
            server_id: None,
            generation: None,
            codex_quota_default_limit_id: Some("forged".into()),
            avatar_url: Some("https://evil.example/forged.png".into()),
            agy_quota_summary: Some(json!({"groups": [{"groupId": "forged"}]})),
            ..Default::default()
        });
        let saved = catalog.upsert(status);
        let meta = saved.canonical_meta.expect("canonical_meta projected");
        assert_eq!(meta.retryable, Some(false));
        assert_eq!(meta.account_id.as_deref(), Some("acct-9"));
        assert_eq!(meta.server_id.as_deref(), Some("srv-1"));
        assert_eq!(meta.generation.as_deref(), Some("42"));
        assert_eq!(meta.codex_quota_default_limit_id.as_deref(), Some("codex_primary"));
        assert_eq!(meta.avatar_url.as_deref(), Some("https://example.com/a.png"));
        assert_eq!(meta.agy_quota_summary, Some(json!({"groups": [{"groupId": "gemini"}]})));
    }

    #[test]
    fn sync_canonical_meta_projects_display_quota_windows_and_confirmed_agy_summary() {
        let mut codex = ProviderAuthStatus::unknown("work", ProviderId::Codex);
        codex.phase = AuthPhase::SignedIn;
        codex.native_ext = json!({ "codexQuotaDefaultLimitId": "codex_pro" });
        codex.quotas = vec![
            QuotaWindow {
                id: "other_bucket:primary".into(),
                label: Some("ignored".into()),
                used_percent: Some(10.0),
                remaining_percent: None,
                window_duration_mins: Some(300),
                resets_at_ms: Some(1_700_000_000_000),
                delta_used_percent: None,
                observed_at_ms: Some(100),
            },
            QuotaWindow {
                id: "codex_pro:primary".into(),
                label: Some("ignored-codex-label".into()),
                used_percent: Some(25.0),
                remaining_percent: None,
                window_duration_mins: Some(300),
                resets_at_ms: Some(1_700_000_000_000),
                delta_used_percent: Some(5.0),
                observed_at_ms: Some(200),
            },
            QuotaWindow {
                id: "codex_pro:secondary".into(),
                label: None,
                used_percent: None,
                remaining_percent: Some(60.0),
                window_duration_mins: Some(10080),
                resets_at_ms: Some(1_700_500_000_000),
                delta_used_percent: Some(0.001),
                observed_at_ms: Some(200),
            },
        ];
        codex.sync_canonical_meta();
        let windows = codex
            .canonical_meta
            .as_ref()
            .and_then(|m| m.display_quota_windows.as_ref())
            .expect("codex display windows");
        assert_eq!(windows.len(), 2);
        assert_eq!(windows[0].label, "5h");
        assert_eq!(windows[0].slot, "primary");
        assert!((windows[0].remaining_fraction - 0.75).abs() < 1e-6);
        assert_eq!(windows[0].delta_used_percent, Some(5.0));
        assert_eq!(windows[1].label, "7d");
        assert_eq!(windows[1].slot, "secondary");
        assert!((windows[1].remaining_fraction - 0.60).abs() < 1e-6);
        assert_eq!(windows[1].delta_used_percent, None);

        codex.phase = AuthPhase::SignedOut;
        codex.sync_canonical_meta();
        assert!(codex.canonical_meta.as_ref().unwrap().display_quota_windows.is_none());

        let mut agy = ProviderAuthStatus::unknown("work", ProviderId::Agy);
        agy.phase = AuthPhase::SignedIn;
        agy.native_ext = json!({
            "agyQuotaSummary": {
                "lastUpdated": "2027-01-01T00:00:00Z",
                "groups": [
                    {
                        "groupId": "gemini_pro",
                        "groupName": "Gemini Pro",
                        "fiveHour": { "remainingFraction": 0.488, "resetTime": "2027-01-01T05:00:00Z" },
                        "weekly": { "window": "7d" }
                    },
                    {
                        "groupId": "claude_gpt_shared",
                        "groupName": "Claude / GPT",
                        "fiveHour": { "remainingFraction": 1.5 },
                        "weekly": { "remainingFraction": 0.8 }
                    }
                ]
            }
        });
        agy.sync_canonical_meta();
        let confirmed = agy
            .canonical_meta
            .as_ref()
            .and_then(|m| m.confirmed_agy_quota_summary.as_ref())
            .expect("confirmed agy summary");
        assert_eq!(confirmed.last_updated.as_deref(), Some("2027-01-01T00:00:00Z"));
        assert_eq!(confirmed.groups.len(), 2);
        assert!(!confirmed.groups[0].is_claude_shared_bucket);
        assert!((confirmed.groups[0].five_hour.as_ref().unwrap().remaining_fraction - 0.488).abs() < 1e-6);
        assert!(confirmed.groups[0].weekly.is_none());
        assert!(confirmed.groups[1].is_claude_shared_bucket);
        assert!(confirmed.groups[1].five_hour.is_none());
        assert!((confirmed.groups[1].weekly.as_ref().unwrap().remaining_fraction - 0.8).abs() < 1e-6);
    }


    #[test]
    fn sync_canonical_meta_projects_dsh_balance_links_and_claude_quota_groups() {
        let mut dsh = ProviderAuthStatus::unknown("work", ProviderId::Dsh);
        dsh.phase = AuthPhase::SignedIn;
        dsh.balance = Some(json!({
            "recharge": [{ "currency": "CNY", "balance": "4.999" }],
            "bonus": []
        }));
        dsh.native_ext = json!({
            "accountId": "dsh-acct-1",
            "topUpUrl": "https://dsh.example/topup",
            "usageUrl": "https://dsh.example/usage"
        });
        dsh.sync_canonical_meta();
        let dsh_meta = dsh.canonical_meta.as_ref().expect("dsh meta");
        assert_eq!(dsh_meta.account_id.as_deref(), Some("dsh-acct-1"));
        let bal = dsh_meta.normalized_balance.as_ref().expect("normalized balance");
        assert_eq!(bal.currency, "CNY");
        assert!((bal.total_balance - 5.0).abs() < 1e-6);
        assert!(!bal.is_low);
        let links = dsh_meta.account_links.as_ref().expect("account links");
        assert_eq!(links.top_up_url.as_deref(), Some("https://dsh.example/topup"));
        assert_eq!(links.usage_url.as_deref(), Some("https://dsh.example/usage"));

        let mut claude = ProviderAuthStatus::unknown("work", ProviderId::Claude);
        claude.phase = AuthPhase::SignedIn;
        claude.quotas = vec![
            QuotaWindow {
                id: "five_hour".into(),
                label: Some("5h".into()),
                used_percent: Some(30.0),
                remaining_percent: Some(70.0),
                window_duration_mins: Some(300),
                resets_at_ms: Some(1_765_300_000_000),
                delta_used_percent: None,
                observed_at_ms: Some(1_765_200_000_000),
            },
            QuotaWindow {
                id: "seven_day".into(),
                label: Some("7d".into()),
                used_percent: Some(20.0),
                remaining_percent: Some(80.0),
                window_duration_mins: Some(10080),
                resets_at_ms: None,
                delta_used_percent: None,
                observed_at_ms: Some(1_765_200_000_000),
            },
            QuotaWindow {
                id: "seven_day_sonnet".into(),
                label: Some("Sonnet".into()),
                used_percent: Some(10.0),
                remaining_percent: Some(90.0),
                window_duration_mins: Some(10080),
                resets_at_ms: None,
                delta_used_percent: None,
                observed_at_ms: Some(1_765_200_000_000),
            },
        ];
        claude.sync_canonical_meta();
        let groups = claude
            .canonical_meta
            .as_ref()
            .and_then(|m| m.claude_quota_groups.as_ref())
            .expect("claude quota groups");
        assert_eq!(groups.len(), 2);
        assert_eq!(groups[0].id, "all");
        assert_eq!(groups[0].five_hour.as_ref().unwrap().label, "5h");
        assert!((groups[0].five_hour.as_ref().unwrap().remaining - 0.7).abs() < 1e-6);
        assert_eq!(groups[1].id, "model:sonnet");
        assert_eq!(groups[1].weekly.len(), 2);
        assert_eq!(groups[1].weekly[1].label, "7d all");

        claude.phase = AuthPhase::SignedOut;
        claude.sync_canonical_meta();
        assert!(claude.canonical_meta.as_ref().unwrap().claude_quota_groups.is_none());
    }
}
