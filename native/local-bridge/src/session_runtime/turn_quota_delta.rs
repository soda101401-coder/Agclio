//! Per-turn and cumulative session account-quota delta tracking without polling or fabrication.

use crate::session_runtime::{
    auth_catalog::{AuthCatalog, AuthPhase, ProviderAuthStatus, QuotaWindow},
    store::SessionStore,
    types::{now_ms, SessionDelta, SessionKey, SessionMessage},
};
use serde_json::json;
use std::{collections::HashMap, sync::Mutex};

const DELAYED_QUOTA_ATTRIBUTION_MS: i64 = 90_000;

fn format_window_tag(window: &QuotaWindow, default_limit_id: Option<&str>, multi_bucket: bool) -> String {
    let duration_tag = match window.window_duration_mins {
        Some(300) => Some("5h".to_owned()),
        Some(10080) => Some("7d".to_owned()),
        Some(m) if m > 0 && m % 1440 == 0 => Some(format!("{}d", m / 1440)),
        Some(m) if m > 0 && m % 60 == 0 => Some(format!("{}h", m / 60)),
        Some(m) if m > 0 => Some(format!("{m}m")),
        _ => None,
    };
    let bucket = window.id.rsplit_once(':').map(|(b, _)| b).unwrap_or("");
    let is_default_bucket = bucket.is_empty()
        || bucket == "default"
        || default_limit_id.is_some_and(|def| def == bucket);
    let label = window.label.as_deref().map(str::trim).filter(|s| !s.is_empty());

    match (duration_tag, label) {
        (Some(dur), Some(lbl)) if multi_bucket && !is_default_bucket => format!("{lbl} {dur}"),
        (Some(dur), _) => dur,
        (None, Some(lbl)) => lbl.to_owned(),
        (None, None) => window.id.clone(),
    }
}

fn format_percent_delta(delta: f64) -> String {
    let rounded_1 = (delta * 10.0).round() / 10.0;
    if (rounded_1 - rounded_1.round()).abs() < 0.05 {
        format!("-{}%", rounded_1.round() as i64)
    } else {
        format!("-{rounded_1:.1}%")
    }
}

/// Computes human-readable observed quota consumption (e.g. `"5h -1.2% · 7d -0.3%"`)
/// between two real account quota snapshots of the same account.
pub(crate) fn format_quota_deltas(
    before: &[QuotaWindow],
    after: &[QuotaWindow],
    default_limit_id: Option<&str>,
) -> Option<String> {
    if before.is_empty() || after.is_empty() {
        return None;
    }
    let mut changed: Vec<(&QuotaWindow, f64)> = Vec::new();
    for cur in after {
        let Some(new_used) = cur.used_percent.filter(|v| v.is_finite()) else {
            continue;
        };
        let Some(prev) = before.iter().find(|p| p.id == cur.id) else {
            continue;
        };
        let Some(old_used) = prev.used_percent.filter(|v| v.is_finite()) else {
            continue;
        };
        if let (Some(prev_reset), Some(next_reset)) = (prev.resets_at_ms, cur.resets_at_ms) {
            if next_reset > prev_reset + 60_000 {
                continue;
            }
        }
        let delta = new_used - old_used;
        if delta >= 0.05 {
            changed.push((cur, delta));
        }
    }
    if changed.is_empty() {
        return None;
    }
    let distinct_buckets: std::collections::HashSet<&str> = changed
        .iter()
        .map(|(w, _)| w.id.rsplit_once(':').map(|(b, _)| b).unwrap_or(""))
        .collect();
    let multi_bucket = distinct_buckets.len() > 1
        || changed.iter().any(|(w, _)| {
            let b = w.id.rsplit_once(':').map(|(b, _)| b).unwrap_or("");
            !b.is_empty() && b != "default" && default_limit_id.is_some_and(|d| d != b)
        });
    let parts: Vec<String> = changed
        .into_iter()
        .take(3)
        .map(|(w, delta)| {
            let tag = format_window_tag(w, default_limit_id, multi_bucket);
            format!("{tag} {}", format_percent_delta(delta))
        })
        .collect();
    (!parts.is_empty()).then(|| parts.join(" · "))
}

#[derive(Debug, Clone)]
struct TrackedSessionQuota {
    runtime_id: Option<String>,
    account: String,
    session_baseline: Vec<QuotaWindow>,
    turn_id: Option<String>,
    turn_baseline: Vec<QuotaWindow>,
    settled_at_ms: Option<i64>,
}

/// Tracks per-turn and per-session account quota baselines to compute observed
/// quota percentage consumed per turn without polling or fabricating values.
#[derive(Default)]
pub(crate) struct TurnQuotaTracker {
    sessions: Mutex<HashMap<SessionKey, TrackedSessionQuota>>,
}

fn account_identity(status: &ProviderAuthStatus) -> Option<String> {
    status.native_ext["codexQuotaOwner"].as_str().filter(|s|!s.is_empty())
        .map(|s|format!("codex:{s}"))
        .or_else(||status.native_ext["accountId"].as_str().filter(|s|!s.is_empty())
        .map(|s|format!("id:{s}")))
        .or_else(||status.email.as_deref().filter(|s|!s.is_empty()).map(|s|format!("email:{s}")))
}

impl TurnQuotaTracker {
    pub(crate) fn on_turn_started(
        &self,
        key: &SessionKey,
        turn_id: Option<String>,
        runtime_id: Option<String>,
        auth: &AuthCatalog,
    ) {
        let Some(status) = auth.get_for_runtime(&key.profile, key.provider, runtime_id.as_deref())
        else {
            return;
        };
        if status.phase != AuthPhase::SignedIn || status.quotas.is_empty() {
            return;
        }
        if status.runtime_id != runtime_id { return; }
        let Some(account) = account_identity(&status) else { return; };
        let mut map = self.sessions.lock().unwrap_or_else(|e| e.into_inner());
        if map.get(key).is_some_and(|entry| entry.account != account || entry.runtime_id != runtime_id) {
            map.remove(key);
        }
        let entry = map.entry(key.clone()).or_insert_with(|| TrackedSessionQuota {
            runtime_id: runtime_id.clone(),
            account,
            session_baseline: status.quotas.clone(),
            turn_id: turn_id.clone(),
            turn_baseline: status.quotas.clone(),
            settled_at_ms: None,
        });
        let same_running_turn = entry.settled_at_ms.is_none()
            && entry.turn_id.is_some()
            && entry.turn_id == turn_id;
        if !same_running_turn {
            entry.runtime_id = runtime_id;
            entry.turn_id = turn_id;
            entry.turn_baseline = status.quotas.clone();
            entry.settled_at_ms = None;
            if entry.session_baseline.is_empty() {
                entry.session_baseline = status.quotas;
            }
        }
    }

    pub(crate) fn on_turn_settled(
        &self,
        store: &SessionStore,
        key: &SessionKey,
        runtime_id: Option<String>,
        auth: &AuthCatalog,
    ) {
        let now = now_ms();
        let snapshot_info = {
            let mut map = self.sessions.lock().unwrap_or_else(|e| e.into_inner());
            let Some(entry) = map.get_mut(key) else {
                return;
            };
            entry.settled_at_ms = Some(now);
            if runtime_id.is_some() && runtime_id != entry.runtime_id { return; }
            (
                entry.runtime_id.clone(),
                entry.account.clone(),
                entry.turn_id.clone(),
                entry.turn_baseline.clone(),
                entry.session_baseline.clone(),
            )
        };
        let (rt, account, turn_id, turn_base, session_base) = snapshot_info;
        let Some(status) = auth.get_for_runtime(&key.profile, key.provider, rt.as_deref()) else {
            return;
        };
        if status.phase != AuthPhase::SignedIn || status.quotas.is_empty() {
            return;
        }
        if account_identity(&status).as_deref()!=Some(account.as_str()) || status.runtime_id != rt { return; }
        let default_limit = status.native_ext["codexQuotaDefaultLimitId"].as_str();
        let turn_delta = format_quota_deltas(&turn_base, &status.quotas, default_limit);
        let session_delta = format_quota_deltas(&session_base, &status.quotas, default_limit);
        apply_quota_deltas_to_session(store, key, turn_id.as_deref(), turn_delta, session_delta);
    }

    pub(crate) fn on_auth_status_updated(
        &self,
        store: &SessionStore,
        status: &ProviderAuthStatus,
    ) {
        if status.phase != AuthPhase::SignedIn || status.quotas.is_empty() {
            return;
        }
        let Some(account)=account_identity(status) else{return;};
        let now = now_ms();
        let default_limit = status.native_ext["codexQuotaDefaultLimitId"].as_str();
        let matching: Vec<(SessionKey, Option<String>, Option<String>, Option<String>)> = {
            let map = self.sessions.lock().unwrap_or_else(|e| e.into_inner());
            map.iter()
                .filter(|(key, entry)| {
                    key.profile == status.profile
                        && key.provider == status.provider
                        && entry.runtime_id == status.runtime_id
                        && entry.account == account
                        && entry
                            .settled_at_ms
                            .is_none_or(|t| now.saturating_sub(t) <= DELAYED_QUOTA_ATTRIBUTION_MS)
                })
                .map(|(key, entry)| {
                    let turn_delta =
                        format_quota_deltas(&entry.turn_baseline, &status.quotas, default_limit);
                    let session_delta =
                        format_quota_deltas(&entry.session_baseline, &status.quotas, default_limit);
                    (key.clone(), entry.turn_id.clone(), turn_delta, session_delta)
                })
                .filter(|(_, _, td, sd)| td.is_some() || sd.is_some())
                .collect()
        };
        for (key, turn_id, turn_delta, session_delta) in matching {
            apply_quota_deltas_to_session(store, &key, turn_id.as_deref(), turn_delta, session_delta);
        }
    }
}

fn find_target_assistant_message(
    messages: &[SessionMessage],
    turn_id: Option<&str>,
) -> Option<SessionMessage> {
    if let Some(tid) = turn_id.filter(|s| !s.is_empty()) {
        if let Some(msg) = messages
            .iter()
            .rev()
            .find(|m| m.role == "assistant" && m.turn_id.as_deref() == Some(tid) && m.meta["replyFinal"] == true)
        {
            return Some(msg.clone());
        }
        if let Some(msg) = messages
            .iter()
            .rev()
            .find(|m| m.role == "assistant" && m.turn_id.as_deref() == Some(tid))
        {
            return Some(msg.clone());
        }
        return None;
    }
    messages
        .iter()
        .rev()
        .find(|m| m.role == "assistant")
        .cloned()
}

fn apply_quota_deltas_to_session(
    store: &SessionStore,
    key: &SessionKey,
    turn_id: Option<&str>,
    turn_delta: Option<String>,
    session_delta: Option<String>,
) {
    if let Some(ref td) = turn_delta {
        if let Some(mut msg) = store
            .inspect_snapshot(key, |s| find_target_assistant_message(&s.messages, turn_id))
            .flatten()
        {
            let existing = msg.meta["turnUsage"]["quotaDeltaLabel"].as_str();
            if existing != Some(td.as_str()) {
                if !msg.meta.is_object() {
                    msg.meta = json!({});
                }
                if !msg.meta["turnUsage"].is_object() {
                    msg.meta["turnUsage"] = json!({});
                }
                msg.meta["turnUsage"]["quotaDeltaLabel"] = json!(td);
                store.apply_delta(key, SessionDelta::MessageUpsert { message: msg });
            }
        }
    }
    if let Some(sd) = session_delta {
        if let Some(mut usage) = store.inspect_snapshot(key, |s| s.usage.clone()) {
            if usage.quota_delta_label.as_deref() != Some(sd.as_str()) {
                usage.quota_delta_label = Some(sd);
                store.apply_delta(key, SessionDelta::UsageUpdated { usage });
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::session_runtime::types::{ProviderId, RunPhase, RunState};

    fn window(id: &str, label: Option<&str>, used: f64, mins: Option<i64>, reset: Option<i64>) -> QuotaWindow {
        QuotaWindow {
            id: id.to_owned(),
            label: label.map(str::to_owned),
            used_percent: Some(used),
            remaining_percent: Some(100.0 - used),
            window_duration_mins: mins,
            resets_at_ms: reset,
            delta_used_percent:None,observed_at_ms:None,
        }
    }

    #[test]
    fn formats_observed_quota_deltas_and_ignores_resets() {
        let before = vec![
            window("codex:primary", Some("Codex"), 10.0, Some(300), Some(1_000_000)),
            window("codex:secondary", Some("Codex"), 20.0, Some(10080), Some(5_000_000)),
            window("spark:primary", Some("Spark"), 5.0, Some(300), Some(1_000_000)),
        ];
        let after = vec![
            window("codex:primary", Some("Codex"), 11.2, Some(300), Some(1_000_000)),
            window("codex:secondary", Some("Codex"), 20.3, Some(10080), Some(5_000_000)),
            window("spark:primary", Some("Spark"), 10.0, Some(300), Some(2_000_000)),
        ];
        assert_eq!(
            format_quota_deltas(&before, &after, Some("codex")).as_deref(),
            Some("5h -1.2% · 7d -0.3%")
        );
    }

    #[test]
    fn delayed_quota_update_attributes_to_completed_turn() {
        let auth = AuthCatalog::new();
        let store = SessionStore::new();
        let tracker = TurnQuotaTracker::default();
        let key = SessionKey::validated("default", ProviderId::Codex, "c-quota").unwrap();

        let mut initial = ProviderAuthStatus::unknown("default", ProviderId::Codex);
        initial.phase = AuthPhase::SignedIn;
        initial.email = Some("user@example.invalid".into());
        initial.quotas = vec![window("default:primary", None, 12.0, Some(300), Some(9_000_000))];
        auth.upsert(initial.clone());

        tracker.on_turn_started(&key, Some("turn-1".into()), None, &auth);
        store.apply_delta(
            &key,
            SessionDelta::MessageUpsert {
                message: SessionMessage {
                    id: "m1".into(),
                    role: "assistant".into(),
                    text: "done".into(),
                    thought: None,
                    tool_calls: Vec::new(),
                    blocks: Vec::new(),
                    content_rev: 1,
                    turn_id: Some("turn-1".into()),
                    streaming: false,
                    meta: json!({"replyFinal": true, "turnUsage": {"inputTokens": 100, "outputTokens": 50}}),
                    updated_at_ms: now_ms(),
                },
            },
        );
        store.apply_delta(
            &key,
            SessionDelta::RunStateChanged {
                run_state: RunState {
                    phase: RunPhase::Idle,
                    active_turn_id: None,
                    status_text: None,
                    error: None,
                },
            },
        );
        tracker.on_turn_settled(&store, &key, None, &auth);

        let mut different = initial.clone();
        different.email = Some("another@example.invalid".into());
        different.quotas = vec![window("default:primary", None, 30.0, Some(300), Some(9_000_000))];
        tracker.on_auth_status_updated(&store, &different);
        assert!(store.snapshot(&key).unwrap().usage.quota_delta_label.is_none());

        let mut updated = initial;
        updated.quotas = vec![window("default:primary", None, 13.5, Some(300), Some(9_000_000))];
        tracker.on_auth_status_updated(&store, &updated);

        let snap = store.snapshot(&key).unwrap();
        assert_eq!(snap.messages[0].meta["turnUsage"]["quotaDeltaLabel"], "5h -1.5%");
        assert_eq!(snap.usage.quota_delta_label.as_deref(), Some("5h -1.5%"));
    }
}
