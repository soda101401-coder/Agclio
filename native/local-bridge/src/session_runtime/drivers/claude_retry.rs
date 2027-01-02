//! Visible progress from the native SDK. This does not perform or schedule a retry.
use super::{ClaudeEventStore, RunPhase, SessionDelta, SessionKey};
use serde_json::{json, Value};

fn retry_notice(ev: &Value) -> Option<Value> {
    let attempt = ev["attempt"].as_u64()?;
    let max = ev["max_retries"].as_u64();
    let delay = ev["retry_delay_ms"].as_u64();
    let status = ev["error_status"].as_u64();
    let raw_reason = ev["error"].as_str();
    let usage_limit = ev["usage_limit"].as_object().map(|u| json!({
        "rate_limit_type":u.get("rate_limit_type"),
        "resets_at":u.get("resets_at"),
    }));
    let attempts = max.map_or_else(|| attempt.to_string(), |m| format!("{attempt}/{m}"));
    let mut label = format!("API 重试 {attempts}");
    if let Some(delay) = delay {
        label.push_str(&format!(" · {}秒", delay.div_ceil(1000)));
    }
    if let Some(status) = status {
        label.push_str(&format!(" · HTTP {status}"));
    } else if let Some(reason) = raw_reason.filter(|s| !s.is_empty()) {
        label.push_str(&format!(" · {reason}"));
    }
    if let Some(limit) = &usage_limit {
        label.push_str(" · 等待额度重置");
        if let Some(kind) = limit["rate_limit_type"].as_str() {
            label.push_str(&format!(" ({kind})"));
        }
    }
    Some(json!({
        "attempt":attempt,"maxRetries":max,"retryDelayMs":delay,"errorStatus":status,
        "error":raw_reason,"usageLimit":usage_limit,"label":label,
        "parentToolUseId":ev["parent_tool_use_id"],
    }))
}

pub(super) fn project_retry(store: &ClaudeEventStore<'_>, key: &SessionKey, ev: &Value) {
    let Some(notice) = retry_notice(ev) else { return; };
    let Some(observed_state) = store.inspect_snapshot(key, |snapshot| {
        matches!(snapshot.run_state.phase, RunPhase::Running | RunPhase::Starting)
            .then(|| snapshot.run_state.clone())
    }).flatten() else { return; };
    let mut run_state = observed_state.clone();
    run_state.status_text = notice["label"].as_str().map(str::to_owned);
    // Do not replace a cancellation, approval, or new turn racing the native retry.
    let observed = store.store.apply_delta_if(key, SessionDelta::RunStateChanged {run_state},
        |current| current.is_some_and(|s| store.accepts(s) && s.run_state == observed_state));
    if observed.is_some() {
        store.apply_delta(key, SessionDelta::NativeExtPatched {patch:json!({"claudeApiRetry":notice})});
    }
}

pub(super) fn clear_retry_on_progress(store: &ClaudeEventStore<'_>, key: &SessionKey, ev: &Value) {
    if !matches!(ev["type"].as_str(), Some("assistant" | "stream_event" | "result")) { return; }
    let Some((observed_state, notice)) = store.inspect_snapshot(key, |snapshot| {
        let notice = snapshot.native_ext.get("claudeApiRetry").filter(|v| v.is_object())?;
        // Progress from another subagent is not evidence that this retry ended.
        if ev["type"] != "result" && notice["parentToolUseId"] != ev["parent_tool_use_id"] {
            return None;
        }
        Some((snapshot.run_state.clone(), notice.clone()))
    }).flatten() else { return; };
    let mut run_state = observed_state.clone();
    if run_state.status_text.as_deref() == notice["label"].as_str() {
        run_state.status_text = None;
        let _ = store.store.apply_delta_if(key, SessionDelta::RunStateChanged {run_state},
            |current| current.is_some_and(|s|store.accepts(s) && s.run_state == observed_state));
    }
    let _ = store.store.apply_delta_if(key, SessionDelta::NativeExtPatched {patch:json!({"claudeApiRetry":Value::Null})},
        |current| current.is_some_and(|s|store.accepts(s) && s.native_ext["claudeApiRetry"] == notice));
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn retry_receipt_uses_native_attempt_delay_status_and_limit() {
        let notice=retry_notice(&json!({"attempt":2,"max_retries":5,"retry_delay_ms":1500,"error_status":529,
            "usage_limit":{"rate_limit_type":"weekly","resets_at":1893456000}})).unwrap();
        assert_eq!(notice["retryDelayMs"],1500);
        assert_eq!(notice["usageLimit"]["resets_at"],1893456000);
        assert_eq!(notice["label"],"API 重试 2/5 · 2秒 · HTTP 529 · 等待额度重置 (weekly)");
        assert!(retry_notice(&json!({"retry_delay_ms":1000})).is_none());
    }
}
