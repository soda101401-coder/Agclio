//! ACP authentication and account quota synchronization into `AuthCatalog`.

use super::{Host, Value, json};
use crate::session_runtime::{
    auth_catalog::{AcpProviderAuthEntry, AuthPhase, AuthStatusUpdate, QuotaWindow},
    types::ProviderId,
};

impl Host {
    pub(crate) fn acp_auth_generation(&self, profile: &str, execution_id: &str) -> Option<u64> {
        let channels = self.channels.lock().unwrap_or_else(|e| e.into_inner());
        channels
            .get(execution_id)
            .filter(|ch| ch.profile == profile)
            .and_then(|ch| ch.native.as_ref())
            .map(|owner| owner.auth_generation())
    }

    pub(crate) fn clear_acp_provider_auth_error(&self, profile: &str, provider_id: &str) {
        if let Some(catalog) = self.auth_catalog.read().unwrap_or_else(|e| e.into_inner()).clone() {
            catalog.clear_acp_provider_error(profile, provider_id);
        }
    }

    pub(crate) fn record_acp_cli_probe_status(
        &self,
        profile: &str,
        runtime_id: Option<&str>,
        provider_id: &str,
        state: &str,
        account_label: Option<String>,
    ) {
        let Some(catalog) = self.auth_catalog.read().unwrap_or_else(|e| e.into_inner()).clone() else {
            return;
        };
        let phase = match state {
            "authenticated" | "not_required" => AuthPhase::SignedIn,
            "unauthenticated" => AuthPhase::SignedOut,
            _ => AuthPhase::Unknown,
        };
        catalog.upsert_acp_provider(
            profile,
            AcpProviderAuthEntry {
                provider_id: provider_id.to_owned(),
                runtime_id: runtime_id.map(str::to_owned),
                phase,
                state: Some(state.to_owned()),
                account_label,
                email: None,
                plan: None,
                error: None,
                needs_login: phase == AuthPhase::SignedOut,
                generation: 0,
                updated_at_ms: 0,
            },
        );
    }

    fn publish_acp_auth_status(&self, profile: &str, execution_id: &str, update: Option<AuthStatusUpdate>) {
        let Some(catalog) = self.auth_catalog.read().unwrap_or_else(|e| e.into_inner()).clone() else { return };
        let (owner_meta, multi_engine) = {
            let channels = self.channels.lock().unwrap_or_else(|e| e.into_inner());
            let Some(channel) = channels.get(execution_id).filter(|ch| ch.profile == profile) else { return; };
            let meta = channel.native.as_ref().map(|o| (o.provider_id().to_owned(), o.runtime_id().to_owned()));
            let multi = channels.values().filter(|ch| ch.profile == profile).take(2).count() > 1;
            (meta, multi)
        };
        let acp_entry = if let (Some((acp_provider_id, runtime_id)), Some(u)) = (owner_meta, update.as_ref()) {
            if u.phase.is_some() || u.error.is_some() {
                let state = u.auth_mode.clone();
                let needs_login = u.native_ext.as_ref()
                    .and_then(|ext| ext.get("needsLogin"))
                    .and_then(Value::as_bool)
                    .unwrap_or(u.phase == Some(AuthPhase::SignedOut));
                Some(AcpProviderAuthEntry {
                    provider_id: acp_provider_id,
                    runtime_id: Some(runtime_id),
                    phase: u.phase.unwrap_or(AuthPhase::Unknown),
                    state,
                    account_label: u.account_label.clone(),
                    email: u.email.clone(),
                    plan: u.plan.clone(),
                    error: u.error.clone(),
                    needs_login,
                    generation: 0,
                    updated_at_ms: 0,
                })
            } else {
                None
            }
        } else {
            None
        };
        // Keep top-level unscoped ACP phase Unknown when multiple ACP engines are live,
        // while preserving per-engine status under `nativeExt.acpProviders`.
        if multi_engine {
            if let Some(entry) = acp_entry {
                catalog.upsert_acp_provider(profile, entry);
            }
            catalog.clear_ambiguous_acp(profile);
        } else {
            if let Some(update) = update {
                catalog.apply_update(profile, update);
            }
            if let Some(entry) = acp_entry {
                catalog.upsert_acp_provider(profile, entry);
            }
        }
    }

    /// Projects an ACP `auth/status` result or `auth/status_update` notification into `AuthCatalog`.
    /// Follows ACP v1/v2 Authentication spec: `phase` derives strictly from `state`, never from `accounts`.
    /// Records an `auth/status` query result only if no newer notification superseded `expected_gen`.
    pub(crate) fn record_acp_auth_status_if_generation(
        &self,
        profile: &str,
        execution_id: &str,
        expected_gen: Option<u64>,
        payload: &Value,
        auth_methods: Option<&Value>,
    ) {
        if let Some(expected) = expected_gen {
            if self.acp_auth_generation(profile, execution_id) != Some(expected) {
                return;
            }
        }
        self.record_acp_auth_status(profile, execution_id, payload, auth_methods);
    }

    pub(crate) fn record_acp_auth_status(&self, profile: &str, execution_id: &str, payload: &Value, auth_methods: Option<&Value>) {
        {
            let channels = self.channels.lock().unwrap_or_else(|e| e.into_inner());
            if let Some(owner) = channels.get(execution_id).filter(|ch| ch.profile == profile).and_then(|ch| ch.native.as_ref()) {
                owner.bump_auth_generation();
            }
        }
        let raw_state = payload["state"].as_str().map(str::trim).filter(|s| !s.is_empty());
        let phase = raw_state.map(|state| match state {
            "authenticated" | "not_required" => AuthPhase::SignedIn,
            "unauthenticated" => AuthPhase::SignedOut,
            _ => AuthPhase::Unknown,
        });
        let accounts = payload["accounts"].as_array();
        let active_account = if phase == Some(AuthPhase::SignedIn) {
            accounts.and_then(|list| {
                list.iter()
                    .find(|a| a["active"].as_bool() == Some(true))
                    .or_else(|| list.first())
            })
        } else {
            None
        };
        let account_label = active_account
            .and_then(|a| a["label"].as_str().or_else(|| a["name"].as_str()))
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_owned);
        let email = active_account
            .and_then(|a| a["email"].as_str())
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_owned);
        let plan = active_account
            .and_then(|a| {
                a["_meta"]["claudeCode"]["plan"]
                    .as_str()
                    .or_else(|| a["description"].as_str())
                    .or_else(|| a["organization"].as_str())
            })
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_owned);
        let mut ext = serde_json::Map::new();
        if let Some(state) = raw_state {
            ext.insert("acpState".to_owned(), Value::String(state.to_owned()));
            ext.insert("acpAuthState".to_owned(), Value::String(state.to_owned()));
            ext.insert("needsLogin".to_owned(), Value::Bool(state == "unauthenticated"));
        }
        if phase == Some(AuthPhase::SignedOut) {
            ext.insert("quotaPools".to_owned(), Value::Null);
        }
        if let Some(list) = accounts {
            ext.insert("accounts".to_owned(), Value::Array(list.clone()));
        } else if phase == Some(AuthPhase::SignedOut) {
            ext.insert("accounts".to_owned(), Value::Null);
        }
        if let Some(methods) = auth_methods.filter(|v| v.is_array()) {
            ext.insert("authMethods".to_owned(), methods.clone());
        }
        let update = if phase.is_none() && ext.is_empty() { None } else {
            Some(AuthStatusUpdate {
                profile: Some(profile.to_owned()),
                provider: ProviderId::Acp,
                phase,
                account_label,
                email,
                plan,
                balance: None,
                quotas: None,
                auth_mode: raw_state.map(str::to_owned),
                login_url: None,
                error: None,
                native_ext: (!ext.is_empty()).then_some(Value::Object(ext)),
                probe_only: false,
            })
        };
        self.publish_acp_auth_status(profile, execution_id, update);
    }

    pub(crate) fn record_acp_auth_required(&self, profile: &str, execution_id: &str, message: &str) {
        {
            let channels = self.channels.lock().unwrap_or_else(|e| e.into_inner());
            if let Some(owner) = channels.get(execution_id).filter(|ch| ch.profile == profile).and_then(|ch| ch.native.as_ref()) {
                owner.bump_auth_generation();
            }
        }
        self.publish_acp_auth_status(
            profile, execution_id,
            Some(AuthStatusUpdate {
                profile: Some(profile.to_owned()),
                provider: ProviderId::Acp,
                phase: Some(AuthPhase::SignedOut),
                account_label: None,
                email: None,
                plan: None,
                balance: None,
                quotas: None,
                auth_mode: Some("unauthenticated".to_owned()),
                login_url: None,
                error: Some(if message.trim().is_empty() { "Authentication required".to_owned() } else { message.trim().to_owned() }),
                native_ext: Some(json!({ "acpState": "unauthenticated", "acpAuthState": "unauthenticated", "acpErrorCode": crate::protocols::acp::ERR_AUTH_REQUIRED, "needsLogin": true, "accounts": null, "quotaPools": null })),
                probe_only: false,
            }),
        );
    }

    pub(crate) fn record_acp_quota_exceeded(
        &self,
        profile: &str,
        execution_id: &str,
        message: &str,
        data: Option<&Value>,
    ) {
        let trimmed = message.trim();
        let err_msg = if trimmed.is_empty() {
            "Quota exceeded".to_owned()
        } else {
            trimmed.to_owned()
        };
        let mut details = serde_json::Map::new();
        details.insert("message".to_owned(), Value::String(err_msg.clone()));
        if let Some(obj) = data.and_then(Value::as_object) {
            if let Some(pool_id) = obj.get("poolId").and_then(Value::as_str).map(str::trim).filter(|s| !s.is_empty()) {
                details.insert("poolId".to_owned(), Value::String(pool_id.to_owned()));
            }
            if let Some(meter_id) = obj.get("meterId").and_then(Value::as_str).map(str::trim).filter(|s| !s.is_empty()) {
                details.insert("meterId".to_owned(), Value::String(meter_id.to_owned()));
            }
            if let Some(resets_at) = obj.get("resetsAt").and_then(Value::as_str).map(str::trim).filter(|s| !s.is_empty()) {
                details.insert("resetsAt".to_owned(), Value::String(resets_at.to_owned()));
                if let Ok(dt) = chrono::DateTime::parse_from_rfc3339(resets_at) {
                    details.insert("resetsAtMs".to_owned(), json!(dt.timestamp_millis()));
                }
            }
        }
        self.publish_acp_auth_status(
            profile,
            execution_id,
            Some(AuthStatusUpdate {
                profile: Some(profile.to_owned()),
                provider: ProviderId::Acp,
                phase: None,
                account_label: None,
                email: None,
                plan: None,
                balance: None,
                quotas: None,
                auth_mode: None,
                login_url: None,
                error: Some(err_msg),
                native_ext: Some(json!({
                    "acpErrorCode": crate::protocols::acp::ERR_QUOTA_EXCEEDED,
                    "quotaExceeded": Value::Object(details),
                })),
                probe_only: false,
            }),
        );
    }

    pub(crate) fn record_acp_overloaded(
        &self,
        profile: &str,
        execution_id: &str,
        message: &str,
        data: Option<&Value>,
    ) {
        let trimmed = message.trim();
        let err_msg = if trimmed.is_empty() {
            "Agent overloaded".to_owned()
        } else {
            trimmed.to_owned()
        };
        let mut details = serde_json::Map::new();
        details.insert("message".to_owned(), Value::String(err_msg.clone()));
        details.insert("retryable".to_owned(), Value::Bool(true));
        if let Some(obj) = data.and_then(Value::as_object) {
            if let Some(retry_after_ms) = obj.get("retryAfterMs").and_then(Value::as_u64) {
                details.insert("retryAfterMs".to_owned(), json!(retry_after_ms));
            }
        }
        // Per ACP spec, overload must never be misreported as authentication-required;
        // leave `phase: None` so existing auth state is preserved.
        self.publish_acp_auth_status(
            profile,
            execution_id,
            Some(AuthStatusUpdate {
                profile: Some(profile.to_owned()),
                provider: ProviderId::Acp,
                phase: None,
                account_label: None,
                email: None,
                plan: None,
                balance: None,
                quotas: None,
                auth_mode: None,
                login_url: None,
                error: Some(err_msg),
                native_ext: Some(json!({
                    "acpErrorCode": crate::protocols::acp::ERR_OVERLOADED,
                    "overloaded": Value::Object(details),
                })),
                probe_only: false,
            }),
        );
    }

    pub(crate) async fn probe_provider_auth(&self,profile:&str,runtime_id:Option<&str>,execution_id:Option<&str>)->std::io::Result<crate::session_runtime::auth_catalog::ProviderAuthStatus>{
        let execution=self.native_auth_execution(profile,runtime_id,execution_id)?;let (_,payload)=self.rpc_request(profile,None,Some(&execution),"auth/status",json!({}),std::time::Duration::from_secs(5)).await?;let mut out=crate::session_runtime::auth_catalog::ProviderAuthStatus::unknown(profile,ProviderId::Acp);out.runtime_id=runtime_id.map(str::to_owned);out.phase=match payload["state"].as_str(){Some("authenticated"|"not_required")=>AuthPhase::SignedIn,Some("unauthenticated")=>AuthPhase::SignedOut,_=>AuthPhase::Unknown};if out.phase==AuthPhase::SignedIn{if let Some(account)=payload["accounts"].as_array().and_then(|a|a.iter().find(|v|v["active"]==true).or_else(||a.first())){out.account_label=account["label"].as_str().or_else(||account["name"].as_str()).map(str::to_owned);out.email=account["email"].as_str().map(str::to_owned);out.plan=account["_meta"]["claudeCode"]["plan"].as_str().or_else(||account["description"].as_str()).map(str::to_owned);}}
        if let Ok((_,quota))=self.rpc_request(profile,None,Some(&execution),"quota/status",json!({}),std::time::Duration::from_secs(5)).await{if let Some(pools)=quota["pools"].as_array(){out.quotas=parse_quota_windows(pools)}}out.native_ext=json!({"acpState":payload["state"]});Ok(out)
    }

    pub(crate) fn record_acp_quota_status(&self, profile: &str, execution_id: &str, payload: &Value) {
        let Some(pools) = payload.get("pools").and_then(Value::as_array) else {
            return;
        };
        // Passing `Some(windows)` (including empty `vec![]` when `pools: []`) replaces
        // stale quota windows without altering the current authentication phase.
        let windows = parse_quota_windows(pools);
        self.publish_acp_auth_status(
            profile,
            execution_id,
            Some(AuthStatusUpdate {
                profile: Some(profile.to_owned()),
                provider: ProviderId::Acp,
                phase: None,
                account_label: None,
                email: None,
                plan: None,
                balance: None,
                quotas: Some(windows),
                auth_mode: None,
                login_url: None,
                error: None,
                native_ext: Some(json!({ "quotaPools": pools })),
                probe_only: false,
            }),
        );
    }
}

fn parse_quota_windows(pools: &[Value]) -> Vec<QuotaWindow> {
    let mut windows = Vec::new();
    for (p_idx, pool) in pools.iter().enumerate() {
        let pool_id = pool["poolId"].as_str().map(str::trim).unwrap_or("");
        let pool_label = pool["label"].as_str().map(str::trim).filter(|s| !s.is_empty());
        let Some(meters) = pool["meters"].as_array() else {
            continue;
        };
        for (m_idx, meter) in meters.iter().enumerate() {
            let meter_id = meter["meterId"].as_str().map(str::trim).unwrap_or("");
            let id = match (pool_id.is_empty(), meter_id.is_empty()) {
                (false, false) => format!("{pool_id}:{meter_id}"),
                (false, true) => format!("{pool_id}:meter-{m_idx}"),
                (true, false) => meter_id.to_owned(),
                (true, true) => format!("pool-{p_idx}:meter-{m_idx}"),
            };
            let meter_label = meter["label"].as_str().map(str::trim).filter(|s| !s.is_empty());
            let label = match (pool_label, meter_label) {
                (Some(pl), Some(ml)) if ml != pl && !ml.contains(pl) => Some(format!("{pl} · {ml}")),
                (_, Some(ml)) => Some(ml.to_owned()),
                (Some(pl), None) => Some(pl.to_owned()),
                (None, None) if !meter_id.is_empty() => Some(meter_id.to_owned()),
                (None, None) => None,
            };
            let limit = meter["limit"].as_f64().filter(|v| v.is_finite() && *v > 0.0);
            let used_percent = meter["usedPercent"]
                .as_f64()
                .filter(|v| v.is_finite())
                .or_else(|| {
                    let used = meter["used"].as_f64().filter(|v| v.is_finite())?;
                    limit.map(|l| (used / l) * 100.0)
                });
            let remaining_percent = used_percent
                .map(|u| (100.0 - u).clamp(0.0, 100.0))
                .or_else(|| {
                    let rem = meter["remaining"].as_f64().filter(|v| v.is_finite())?;
                    limit.map(|l| ((rem / l) * 100.0).clamp(0.0, 100.0))
                });
            let window_duration_mins = meter["window"]
                .as_str()
                .and_then(parse_iso8601_duration_mins);
            let resets_at_ms = meter["resetsAt"]
                .as_str()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .and_then(|s| chrono::DateTime::parse_from_rfc3339(s).ok())
                .map(|dt| dt.timestamp_millis());
            windows.push(QuotaWindow {
                id,
                label,
                used_percent,
                remaining_percent,
                window_duration_mins,
                resets_at_ms,
                delta_used_percent:None,observed_at_ms:None,
            });
        }
    }
    windows
}

/// Parses an ISO 8601 duration (e.g. `PT5H`, `P7D`, `P1W`, `P1M`, `P1DT12H`) into minutes.
pub(crate) fn parse_iso8601_duration_mins(raw: &str) -> Option<i64> {
    let s = raw.trim();
    let rest = s.strip_prefix('P')?;
    if rest.is_empty() {
        return None;
    }
    let mut in_time = false;
    let mut num_buf = String::new();
    let mut total_secs: f64 = 0.0;
    let mut matched_any = false;

    for ch in rest.chars() {
        if ch == 'T' {
            if in_time || !num_buf.is_empty() {
                return None;
            }
            in_time = true;
            continue;
        }
        if ch.is_ascii_digit() || ch == '.' {
            num_buf.push(ch);
            continue;
        }
        if num_buf.is_empty() {
            return None;
        }
        let val: f64 = num_buf.parse().ok()?;
        if !val.is_finite() || val < 0.0 {
            return None;
        }
        num_buf.clear();
        matched_any = true;
        let mult = match (in_time, ch) {
            (false, 'Y') => 365.0 * 86_400.0,
            (false, 'M') => 30.0 * 86_400.0,
            (false, 'W') => 7.0 * 86_400.0,
            (false, 'D') => 86_400.0,
            (true, 'H') => 3_600.0,
            (true, 'M') => 60.0,
            (true, 'S') => 1.0,
            _ => return None,
        };
        total_secs += val * mult;
    }
    if !num_buf.is_empty() || !matched_any {
        return None;
    }
    Some((total_secs / 60.0).round() as i64)
}
