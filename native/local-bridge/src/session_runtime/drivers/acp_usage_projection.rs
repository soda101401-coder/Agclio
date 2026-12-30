//! ACP native usage and cost projection. Context percentages use `0.0..=100.0` on the shared wire.

use crate::session_runtime::{store::SessionStore, types::{SessionDelta, SessionKey, UsageSummary}};
use serde_json::{Value, json};

/// Projects ACP `usage_update` with partial-merge semantics (omitted = keep,
/// explicit `null` = clear, numeric = update) matching Zed / ACP v2 clients.
pub(super) fn project_usage(store: &SessionStore, key: &SessionKey, update: &Value) {
    let used_field = update.get("used");
    let size_field = update.get("size");
    if used_field.is_some() || size_field.is_some() {
        let existing = store
            .inspect_snapshot(key, |snap| snap.context_state.clone())
            .unwrap_or_default();
        let used = match used_field {
            Some(Value::Null) => 0,
            Some(v) => v.as_u64().unwrap_or(existing.used_tokens),
            None => existing.used_tokens,
        };
        let size = match size_field {
            Some(Value::Null) => 0,
            Some(v) => v.as_u64().unwrap_or(existing.max_tokens),
            None => existing.max_tokens,
        };
        let percent = (size > 0).then(|| ((used as f64 / size as f64) * 100.0).min(100.0) as f32);
        store.apply_delta(
            key,
            SessionDelta::ContextUpdated {
                context_state: crate::session_runtime::types::ContextWindowState {
                    used_tokens: used,
                    max_tokens: size,
                    percent,
                    ..Default::default()
                },
            },
        );
    }
    if let Some(cost) = update.get("cost") {
        if cost.is_object() {
            store.apply_delta(key, SessionDelta::NativeExtPatched { patch: json!({ "cost": cost }) });
        } else if cost.is_null() {
            store.apply_delta(key, SessionDelta::NativeExtPatched { patch: json!({ "cost": Value::Null }) });
        }
    }
    if let Some(cumulative) = update.get("cumulativeUsage").and_then(Value::as_object) {
        let mut next = store
            .inspect_snapshot(key, |snap| snap.usage.clone())
            .unwrap_or_default();
        if let Some(v) = cumulative.get("inputTokens") {
            next.input_tokens = if v.is_null() { 0 } else { v.as_u64().unwrap_or(next.input_tokens) };
        }
        if let Some(v) = cumulative.get("outputTokens") {
            next.output_tokens = if v.is_null() { 0 } else { v.as_u64().unwrap_or(next.output_tokens) };
        }
        if let Some(v) = cumulative.get("cachedReadTokens") {
            next.cached_input_tokens = if v.is_null() { 0 } else { v.as_u64().unwrap_or(next.cached_input_tokens) };
        }
        if let Some(v) = cumulative.get("totalTokens") {
            next.total_tokens = if v.is_null() {
                next.input_tokens.saturating_add(next.output_tokens)
            } else {
                v.as_u64().unwrap_or(next.total_tokens)
            };
        } else {
            next.total_tokens = next.input_tokens.saturating_add(next.output_tokens);
        }
        store.apply_delta(key, SessionDelta::UsageUpdated { usage: next });
    }
}

pub(super) fn project_token_usage(store: &SessionStore, key: &SessionKey, update: &Value) {
    let Some(usage) = update.get("usage").and_then(Value::as_object) else {
        return;
    };
    let input_tokens = usage.get("inputTokens").and_then(Value::as_u64).unwrap_or(0);
    let output_tokens = usage.get("outputTokens").and_then(Value::as_u64).unwrap_or(0);
    let cached_input_tokens = usage
        .get("cachedReadTokens")
        .and_then(Value::as_u64)
        .unwrap_or(0);
    let total_tokens = usage
        .get("totalTokens")
        .and_then(Value::as_u64)
        .unwrap_or_else(|| input_tokens.saturating_add(output_tokens));
    if total_tokens == 0 && input_tokens == 0 && output_tokens == 0 && cached_input_tokens == 0
        && !usage.contains_key("totalTokens")
    {
        return;
    }
    let cache_write_input_tokens = usage
        .get("cachedWriteTokens")
        .and_then(Value::as_u64)
        .unwrap_or(0);
    let reasoning_tokens = usage
        .get("thoughtTokens")
        .and_then(Value::as_u64)
        .unwrap_or(0);
    let model = update
        .get("model")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned);
    if let Some(mut msg) = store
        .inspect_snapshot(key, |s| s.messages.iter().rev().find(|m| m.role == "assistant").cloned())
        .flatten()
    {
        let input = crate::session_runtime::turn_telemetry::TurnUsageInput {
            input_tokens,
            output_tokens,
            reasoning_tokens,
            cached_tokens: cached_input_tokens,
            cache_creation_tokens: cache_write_input_tokens,
            total_tokens,
            model: model.clone().or_else(|| {
                store
                    .inspect_snapshot(key, crate::session_runtime::turn_telemetry::active_model_from_snapshot)
                    .flatten()
            }),
            request_count: 1,
            updated_at_ms: crate::session_runtime::types::now_ms(),
            ..Default::default()
        };
        let tu = crate::session_runtime::turn_telemetry::build_turn_usage_json(
            store.pricing_service(),
            key.provider,
            &input,
        );
        crate::session_runtime::turn_telemetry::merge_turn_usage_into_meta(&mut msg.meta, tu);
        store.apply_delta(key, SessionDelta::MessageUpsert { message: msg });
    }
    store.apply_delta(
        key,
        SessionDelta::UsageUpdated {
            usage: UsageSummary {
                input_tokens,
                output_tokens,
                cached_input_tokens,
                total_tokens,
                cache_write_input_tokens,
                reasoning_tokens,
                ..UsageSummary::default()
            },
        },
    );
    let mut meta = serde_json::Map::new();
    meta.insert("usage".to_owned(), Value::Object(usage.clone()));
    if let Some(model) = update.get("model").and_then(Value::as_str).map(str::trim).filter(|s| !s.is_empty()) {
        meta.insert("model".to_owned(), Value::String(model.to_owned()));
    }
    store.apply_delta(
        key,
        SessionDelta::NativeExtPatched {
            patch: json!({ "lastTokenUsage": Value::Object(meta) }),
        },
    );
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::session_runtime::types::ProviderId;

    #[test]
    fn partial_usage_update_preserves_omitted_fields_and_clears_explicit_null_cost() {
        let store = SessionStore::new();
        let key = SessionKey::validated("default", ProviderId::Acp, "acp-u1").unwrap();
        project_usage(&store, &key, &json!({
            "used": 1000,
            "size": 10000,
            "cost": { "amount": 0.12, "currency": "USD" }
        }));
        let snap1 = store.snapshot(&key).unwrap();
        assert_eq!(snap1.context_state.used_tokens, 1000);
        assert_eq!(snap1.context_state.max_tokens, 10000);
        assert_eq!(snap1.native_ext["cost"]["amount"], 0.12);

        // Partial update with only `used` keeps existing `size` and `cost`.
        project_usage(&store, &key, &json!({ "used": 2500 }));
        let snap2 = store.snapshot(&key).unwrap();
        assert_eq!(snap2.context_state.used_tokens, 2500);
        assert_eq!(snap2.context_state.max_tokens, 10000);
        assert_eq!(snap2.native_ext["cost"]["amount"], 0.12);

        // Explicit `cost: null` clears stale cost.
        project_usage(&store, &key, &json!({ "cost": null }));
        let snap3 = store.snapshot(&key).unwrap();
        assert!(snap3.native_ext.get("cost").is_none());

        // ACP PR #3129 cumulativeUsage patch & nullable inputTokens/outputTokens.
        project_usage(&store, &key, &json!({
            "cumulativeUsage": { "totalTokens": 4200, "inputTokens": null, "outputTokens": 900 }
        }));
        let snap4 = store.snapshot(&key).unwrap();
        assert_eq!(snap4.usage.total_tokens, 4200);
        assert_eq!(snap4.usage.input_tokens, 0);
        assert_eq!(snap4.usage.output_tokens, 900);
    }
}
