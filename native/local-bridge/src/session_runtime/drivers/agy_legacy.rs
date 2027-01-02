use crate::session_runtime::{
    store::SessionStore,
    types::{
        ApprovalItem, ContextWindowState, SessionDelta, SessionKey, SessionMessage, ToolRecord,
        UsageSummary, now_ms,
    },
};
use serde_json::Value;

pub(super) fn project_legacy_event(store: &SessionStore, key: &SessionKey, ev: &Value) {
    match ev["type"].as_str() {
        Some("message_delta") => {
            if let Some(delta) = ev["delta"].as_str() {
                store.apply_delta(
                    key,
                    SessionDelta::MessageAppend {
                        message_id: ev["id"].as_str().unwrap_or("agy-live").to_owned(),
                        role: ev["role"].as_str().unwrap_or("assistant").to_owned(),
                        turn_id: ev["turnId"].as_str().map(str::to_owned),
                        delta: delta.to_owned(),
                    },
                );
            }
        }
        Some("thinking_delta") => {
            if let Some(delta) = ev["delta"].as_str() {
                store.apply_delta(
                    key,
                    SessionDelta::ThoughtAppend {
                        message_id: ev["id"].as_str().unwrap_or("agy-live").to_owned(),
                        turn_id: ev["turnId"].as_str().map(str::to_owned),
                        delta: delta.to_owned(),
                    },
                );
            }
        }
        Some("tool_call") => {
            if let Some(tool_id) = ev["toolId"].as_str().or_else(|| ev["id"].as_str()) {
                store.apply_delta(
                    key,
                    SessionDelta::ToolRecordUpsert {
                        message_id: ev["messageId"].as_str().unwrap_or("agy-live").to_owned(),
                        turn_id: ev["turnId"].as_str().map(str::to_owned),
                        tool: ToolRecord {
                            id: tool_id.to_owned(),
                            kind: ev["kind"].as_str().unwrap_or("mcp").to_owned(),
                            name: ev["name"].as_str().unwrap_or("tool").to_owned(),
                            status: ev["status"].as_str().unwrap_or("RUNNING").to_owned(),
                            command: ev["command"].as_str().map(str::to_owned),
                            output: ev["output"].as_str().unwrap_or("").to_owned(),
                            exit_code: ev["exitCode"].as_i64().map(|v| v as i32),
                            meta: ev["meta"].clone(),
                        },
                    },
                );
            }
        }
        Some("message") => {
            let id = ev["id"].as_str().unwrap_or("agy-msg").to_owned();
            let role = ev["role"].as_str().unwrap_or("assistant").to_owned();
            let text = ev["text"].as_str().unwrap_or("").to_owned();
            store.apply_delta(
                key,
                SessionDelta::MessageUpsert {
                    message: SessionMessage {
                        id,
                        role,
                        text,
                        thought: ev["thought"].as_str().map(str::to_owned),
                        tool_calls: Vec::new(),
                        turn_id: ev["turnId"].as_str().map(str::to_owned),
                        streaming: ev["streaming"].as_bool().unwrap_or(false),
                        meta: ev["meta"].clone(),
                        updated_at_ms: now_ms(),
                        blocks: Vec::new(),
                        content_rev: 0,
                    },
                },
            );
        }
        Some("approval") => {
            if let Some(request_id) = ev["requestId"].as_str().filter(|s| !s.is_empty()) {
                store.apply_delta(
                    key,
                    SessionDelta::ApprovalAdded {
                        approval: ApprovalItem {
                            request_id: request_id.to_owned(),
                            kind: ev["kind"].as_str().unwrap_or("agy_interaction").to_owned(),
                            title: ev["title"].as_str().unwrap_or("Approval").to_owned(),
                            preview: ev["preview"].as_str().map(str::to_owned),
                            options: Vec::new(),
                            payload: ev["payload"].clone(),
                        },
                    },
                );
            }
        }
        Some("approval_resolved") => {
            if let Some(request_id) = ev["requestId"].as_str().filter(|s| !s.is_empty()) {
                store.apply_delta(
                    key,
                    SessionDelta::ApprovalResolved {
                        request_id: request_id.to_owned(),
                    },
                );
            }
        }
        Some("usage") => {
            let input = ev["inputTokens"].as_u64().unwrap_or(0);
            let output = ev["outputTokens"].as_u64().unwrap_or(0);
            let cached = ev["cachedInputTokens"].as_u64().unwrap_or(0);
            let reasoning = ev["reasoningTokens"].as_u64().unwrap_or(0);
            let total = ev["totalTokens"].as_u64().unwrap_or(input + output + reasoning);
            // An unscoped synthetic event cannot replace a proven native
            // generation receipt or its cumulative projection. Keep native
            // context window processing below, independently of billing.
            let native_metered=store.inspect_snapshot(key,|s|s.messages.iter().any(|m|
                m.meta["turnUsage"]["agyNativeGenerations"].as_array().is_some_and(|rows|!rows.is_empty())))==Some(true);
            if !native_metered {
            if let Some(mut msg) = store
                .inspect_snapshot(key, |s| s.messages.iter().rev().find(|m| m.role == "assistant").cloned())
                .flatten()
            {
                let turn_in = crate::session_runtime::turn_telemetry::TurnUsageInput {
                    input_tokens: input,
                    output_tokens: output,
                    reasoning_tokens: reasoning,
                    cached_tokens: cached,
                    total_tokens: total,
                    model: ev["model"].as_str().map(str::to_owned).or_else(|| {
                        store
                            .inspect_snapshot(key, crate::session_runtime::turn_telemetry::active_model_from_snapshot)
                            .flatten()
                    }),
                    request_count: 0,
                    updated_at_ms: now_ms(),
                    ..Default::default()
                };
                let tu = crate::session_runtime::turn_telemetry::build_turn_usage_json(
                    store.pricing_service(),
                    key.provider,
                    &turn_in,
                );
                crate::session_runtime::turn_telemetry::merge_turn_usage_into_meta(&mut msg.meta, tu);
                store.apply_delta(key, SessionDelta::MessageUpsert { message: msg });
            }
            store.apply_delta(
                key,
                SessionDelta::UsageUpdated {
                    usage: UsageSummary {
                        input_tokens: input,
                        output_tokens: output,
                        cached_input_tokens: cached,
                        total_tokens: total,
                        reasoning_tokens: reasoning,
                        ..UsageSummary::default()
                    },
                },
            );
            }
            if let Some(max_tokens) = ev["maxTokens"].as_u64().filter(|&m| m > 0) {
                store.apply_delta(
                    key,
                    SessionDelta::ContextUpdated {
                        context_state: ContextWindowState {
                            used_tokens: total,
                            max_tokens,
                            percent: Some(((total as f64 / max_tokens as f64) * 100.0) as f32),
                            ..Default::default()
                        },
                    },
                );
            }
        }
        _ => {}
    }
}
