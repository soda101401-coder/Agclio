//! ACP native usage and cost projection. Context percentages use `0.0..=100.0` on the shared wire.

use crate::session_runtime::{store::SessionStore, types::{SessionDelta, SessionKey, UsageSummary}};
use serde_json::{Value, json};

pub(super) fn project_usage(store: &SessionStore, key: &SessionKey, update: &Value) {
        if let (Some(used), Some(size)) = (update["used"].as_u64(), update["size"].as_u64()) {
            let percent = (size > 0).then(|| ((used as f64 / size as f64) * 100.0).min(100.0) as f32);
            store.apply_delta(
                key,
                SessionDelta::ContextUpdated {
                    context_state: crate::session_runtime::types::ContextWindowState {
                        used_tokens: used,
                        max_tokens: size,
                        percent,
                    },
                },
            );
        }
        if let Some(cost) = update.get("cost").filter(|v| v.is_object()) {
            store.apply_delta(key, SessionDelta::NativeExtPatched { patch: json!({ "cost": cost }) });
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
    store.apply_delta(
        key,
        SessionDelta::UsageUpdated {
            usage: UsageSummary {
                input_tokens,
                output_tokens,
                cached_input_tokens,
                total_tokens,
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
