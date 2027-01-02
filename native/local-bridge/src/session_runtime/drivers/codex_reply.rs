//! One action footer per native Codex turn. Completing an item only seals its text.
use super::*;
use crate::{
    services::pricing_catalog::PricingService,
    session_runtime::turn_telemetry::{
        active_model_from_snapshot, build_turn_usage_json, merge_turn_usage_into_meta,
        TurnUsageInput,
    },
};
use std::collections::BTreeMap;

pub(super) fn text_meta(item: &Value) -> Value {
    let mut meta = json!({
        "itemType": item["type"],
        "phase": item["phase"],
        "replyFinal": false,
    });
    if let Some(questions) = async_questions::questions(item) {
        meta["delivery"] = json!("async");
        meta["codexAsyncQuestions"] = questions;
    }
    meta
}

fn duration_ms(turn: &Value) -> Option<i64> {
    turn["durationMs"]
        .as_i64()
        .filter(|ms| *ms > 0)
        .or_else(|| {
            let start = turn["startedAt"].as_i64().filter(|s| *s > 0)?;
            turn["completedAt"]
                .as_i64()?
                .checked_sub(start)?
                .checked_mul(1000)
                .filter(|ms| *ms > 0)
        })
}

fn reply_index(messages: &[SessionMessage], turn_id: Option<&str>) -> Option<usize> {
    let mut fallback = None;
    for (i, msg) in messages.iter().enumerate().rev() {
        if msg.turn_id.as_deref() != turn_id {
            continue;
        }
        if msg.role != "assistant" || msg.text.trim().is_empty() {
            continue;
        }
        match msg.meta["phase"].as_str() {
            Some("final_answer") => return Some(i),
            Some("commentary") => continue,
            _ => {
                fallback.get_or_insert(i);
            }
        }
    }
    fallback
}

/// Index the first-seen turn order and its preferred reply once for cold
/// rollout hydration. Keep the same selection as `reply_index`: the last
/// nonempty final answer wins over any fallback, and commentary never wins.
fn rollout_reply_targets(messages: &[SessionMessage]) -> Vec<(String, Option<usize>)> {
    let mut positions = std::collections::HashMap::<&str, usize>::new();
    let mut turns = Vec::<(String, Option<usize>, bool)>::new();
    for (index, message) in messages.iter().enumerate() {
        let Some(turn_id) = message.turn_id.as_deref() else { continue };
        let position = *positions.entry(turn_id).or_insert_with(|| {
            turns.push((turn_id.to_owned(), None, false));
            turns.len() - 1
        });
        if message.role != "assistant" || message.text.trim().is_empty() {
            continue;
        }
        let (_, reply, has_final) = &mut turns[position];
        match message.meta["phase"].as_str() {
            Some("final_answer") => {
                *reply = Some(index);
                *has_final = true;
            }
            Some("commentary") => {}
            _ if !*has_final => *reply = Some(index),
            _ => {}
        }
    }
    turns.into_iter().map(|(turn, reply, _)| (turn, reply)).collect()
}

#[derive(Debug, Clone, Copy, Default)]
pub(super) struct CodexCounters {
    pub uncached_input: u64,
    pub visible_output: u64,
    pub cached_input: u64,
    pub cache_write_input: u64,
    pub reasoning_output: u64,
    pub total_tokens: u64,
}

impl CodexCounters {
    pub(super) fn from_wire(value: &Value) -> Option<Self> {
        let gross_in = value["inputTokens"]
            .as_u64()
            .or_else(|| value["input_tokens"].as_u64());
        let gross_out = value["outputTokens"]
            .as_u64()
            .or_else(|| value["output_tokens"].as_u64());
        let cached = value["cachedInputTokens"]
            .as_u64()
            .or_else(|| value["cached_input_tokens"].as_u64())
            .unwrap_or(0);
        let cache_write = value["cacheWriteInputTokens"]
            .as_u64()
            .or_else(|| value["cache_write_input_tokens"].as_u64())
            .unwrap_or(0);
        let reasoning = value["reasoningOutputTokens"]
            .as_u64()
            .or_else(|| value["reasoning_output_tokens"].as_u64())
            .unwrap_or(0);
        let supplied_total = value["totalTokens"]
            .as_u64()
            .or_else(|| value["total_tokens"].as_u64());
        if gross_in.is_none() && gross_out.is_none() && supplied_total.is_none() {
            return None;
        }
        let gi = gross_in.unwrap_or(0);
        let go = gross_out.unwrap_or(0);
        let uncached_input = gi.saturating_sub(cached.saturating_add(cache_write));
        let visible_output = go.saturating_sub(reasoning);
        let total_tokens = supplied_total.unwrap_or_else(|| gi.saturating_add(go));
        if total_tokens == 0 && gi == 0 && go == 0 && cached == 0 && reasoning == 0 {
            return None;
        }
        Some(Self {
            uncached_input,
            visible_output,
            cached_input: cached,
            cache_write_input: cache_write,
            reasoning_output: reasoning,
            total_tokens,
        })
    }

    pub(super) fn checked_sub(self, base: Self) -> Option<Self> {
        if self.total_tokens < base.total_tokens {
            return None;
        }
        Some(Self {
            uncached_input: self.uncached_input.saturating_sub(base.uncached_input),
            visible_output: self.visible_output.saturating_sub(base.visible_output),
            cached_input: self.cached_input.saturating_sub(base.cached_input),
            cache_write_input: self.cache_write_input.saturating_sub(base.cache_write_input),
            reasoning_output: self.reasoning_output.saturating_sub(base.reasoning_output),
            total_tokens: self.total_tokens.saturating_sub(base.total_tokens),
        })
    }

    pub(super) fn to_json(self) -> Value {
        json!({
            "uncachedInput": self.uncached_input,
            "visibleOutput": self.visible_output,
            "cachedInput": self.cached_input,
            "cacheWriteInput": self.cache_write_input,
            "reasoningOutput": self.reasoning_output,
            "totalTokens": self.total_tokens,
        })
    }

    pub(super) fn from_baseline_json(value: &Value) -> Option<Self> {
        Some(Self {
            uncached_input: value["uncachedInput"].as_u64()?,
            visible_output: value["visibleOutput"].as_u64()?,
            cached_input: value["cachedInput"].as_u64().unwrap_or(0),
            cache_write_input: value["cacheWriteInput"].as_u64().unwrap_or(0),
            reasoning_output: value["reasoningOutput"].as_u64().unwrap_or(0),
            total_tokens: value["totalTokens"].as_u64()?,
        })
    }

    pub(super) fn to_turn_usage_input(
        self,
        model: Option<String>,
        duration_ms: Option<u64>,
        updated_at_ms: i64,
    ) -> TurnUsageInput {
        TurnUsageInput {
            input_tokens: self.uncached_input,
            output_tokens: self.visible_output,
            reasoning_tokens: self.reasoning_output,
            cached_tokens: self.cached_input,
            cache_creation_tokens: self.cache_write_input,
            total_tokens: self.total_tokens,
            model,
            duration_ms,
            request_count: 0,
            updated_at_ms,
            ..TurnUsageInput::default()
        }
    }
}

pub(super) fn attach_live_turn_usage(
    snapshot: &SessionSnapshot,
    turn_id: &str,
    turn_usage: Value,
) -> Option<SessionMessage> {
    let idx = reply_index(&snapshot.messages, Some(turn_id)).or_else(|| {
        snapshot
            .messages
            .iter()
            .enumerate()
            .rev()
            .find(|(_, m)| m.role == "assistant" && m.turn_id.as_deref() == Some(turn_id))
            .map(|(i, _)| i)
    })?;
    let mut message = snapshot.messages[idx].clone();
    merge_turn_usage_into_meta(&mut message.meta, turn_usage);
    (message != snapshot.messages[idx]).then_some(message)
}

fn settle(
    message: &mut SessionMessage,
    turn: &Value,
    cached_turn_usage: Option<&Value>,
    model: Option<String>,
    pricing: Option<&PricingService>,
) {
    if !message.meta.is_object() && !message.meta.is_null() {
        return;
    }
    if message.meta.is_null() {
        message.meta = json!({});
    }
    message.meta["replyFinal"] = json!(true);
    let dur_ms = duration_ms(turn);
    if let Some(ms) = dur_ms {
        message.meta["responseDurationMs"] = json!(ms);
    }
    let source_usage = if message.meta["turnUsage"].is_object() {
        Some(message.meta["turnUsage"].clone())
    } else {
        cached_turn_usage.filter(|v| v.is_object()).cloned()
    };
    if let Some(existing) = source_usage {
        let input = TurnUsageInput {
            input_tokens: existing["inputTokens"].as_u64().unwrap_or(0),
            output_tokens: existing["outputTokens"].as_u64().unwrap_or(0),
            reasoning_tokens: existing["reasoningTokens"].as_u64().unwrap_or(0),
            cached_tokens: existing["cachedTokens"].as_u64().unwrap_or(0),
            cache_creation_tokens: existing["cacheCreationTokens"].as_u64().unwrap_or(0),
            total_tokens: existing["totalTokens"].as_u64().unwrap_or(0),
            model: existing["model"]
                .as_str()
                .map(str::to_owned)
                .or(model),
            duration_ms: dur_ms
                .map(|v| v as u64)
                .or_else(|| existing["durationMs"].as_u64()),
            request_count: existing["requestCount"].as_u64().unwrap_or(0) as u32,
            native_cost_usd: existing["costUsd"]
                .as_f64()
                .filter(|_| existing["costEstimated"].as_bool() != Some(true)),
            cost_currency: existing["costCurrency"].as_str().map(str::to_owned),
            cost_detail: existing["costDetail"]
                .as_str()
                .filter(|_| existing["costEstimated"].as_bool() != Some(true))
                .map(str::to_owned),
            quota_delta_label: existing["quotaDeltaLabel"].as_str().map(str::to_owned),
            updated_at_ms: existing["updatedAtMs"].as_i64().unwrap_or_else(now_ms),
        };
        if input.has_tokens() {
            let built = build_turn_usage_json(pricing, ProviderId::Codex, &input);
            merge_turn_usage_into_meta(&mut message.meta, built);
        }
    }
}

pub(super) fn settle_history(messages: &mut [SessionMessage], turn: &Value) {
    if !turn["status"].as_str().is_some_and(crate::codex_stdio::terminal_turn_status) {
        return;
    }
    if let Some(i) = reply_index(messages, turn["id"].as_str()) {
        settle(&mut messages[i], turn, None, None, None);
    }
}

pub(super) fn completed_reply(
    snapshot: &SessionSnapshot,
    id: &str,
    turn: &Value,
    pricing: Option<&PricingService>,
) -> Option<SessionMessage> {
    let i = reply_index(&snapshot.messages, Some(id))?;
    let mut message = snapshot.messages[i].clone();
    let cached = snapshot.native_ext["_codexTurnUsage"].get(id);
    let model = active_model_from_snapshot(snapshot);
    settle(&mut message, turn, cached, model, pricing);
    (message != snapshot.messages[i]).then_some(message)
}

/// Reconcile completed turn timing independently of provider API request count.
/// Native completion follows the tokenUsage event, so the cumulative summary
/// cannot rely on a later tokenUsage event to acquire its final duration.
pub(super) fn completed_usage(snapshot: &SessionSnapshot) -> Option<UsageSummary> {
    let mut by_turn = BTreeMap::<&str, u64>::new();
    for message in &snapshot.messages {
        if message.role != "assistant" || message.meta["replyFinal"] != true {
            continue;
        }
        let Some(turn_id) = message.turn_id.as_deref() else { continue; };
        let Some(duration) = message.meta["responseDurationMs"].as_u64()
            .or_else(|| message.meta["turnUsage"]["durationMs"].as_u64()) else { continue; };
        let previous = by_turn.entry(turn_id).or_default();
        *previous = (*previous).max(duration);
    }
    // History may have only a partial set of rendered replies. Do not reduce
    // a more complete cumulative duration recovered from native rollout data.
    let known = by_turn.values().copied().fold(0u64, u64::saturating_add);
    if known <= snapshot.usage.total_duration_ms {
        return None;
    }
    let mut usage = snapshot.usage.clone();
    usage.total_duration_ms = known;
    Some(usage)
}

/// Hydrates per-turn usage, duration, model, and cumulative session usage on a resumed
/// Codex snapshot from its local rollout telemetry (`codex_turn_meta.rs`).
pub(crate) fn hydrate_rollout_telemetry(
    snapshot: &mut SessionSnapshot,
    rollout: &BTreeMap<String, Value>,
    pricing: Option<&PricingService>,
) {
    if rollout.is_empty() {
        return;
    }
    realtime::hydrate(snapshot,rollout);
    let fallback_model = active_model_from_snapshot(snapshot);
    let mut total_in: u64 = 0;
    let mut total_out: u64 = 0;
    let mut total_cached: u64 = 0;
    let mut total_cache_write: u64 = 0;
    let mut total_reasoning: u64 = 0;
    let mut total_tokens: u64 = 0;
    let mut total_duration_ms: u64 = 0;
    let mut latest_model: Option<String> = None;

    for (tid, reply) in rollout_reply_targets(&snapshot.messages) {
        let Some(meta_row) = rollout.get(&tid) else {
            continue;
        };
        let model = meta_row["model"]
            .as_str()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_owned)
            .or_else(|| fallback_model.clone());
        if let Some(ref m) = model {
            latest_model = Some(m.clone());
        }
        let dur_ms = meta_row["duration_ms"].as_u64().filter(|&v| v > 0);
        if let Some(ms) = dur_ms {
            total_duration_ms = total_duration_ms.saturating_add(ms);
        }
        let counters = CodexCounters::from_wire(&meta_row["usage"]);
        if let Some(c) = counters {
            total_in = total_in.saturating_add(c.uncached_input);
            total_out = total_out.saturating_add(c.visible_output);
            total_cached = total_cached.saturating_add(c.cached_input);
            total_cache_write = total_cache_write.saturating_add(c.cache_write_input);
            total_reasoning = total_reasoning.saturating_add(c.reasoning_output);
            total_tokens = total_tokens.saturating_add(c.total_tokens);
        }
        if let Some(idx) = reply {
            let msg = &mut snapshot.messages[idx];
            if !msg.meta.is_object() {
                msg.meta = json!({});
            }
            if let Some(ms) = dur_ms {
                if msg.meta["responseDurationMs"].as_u64().unwrap_or(0) == 0 {
                    msg.meta["responseDurationMs"] = json!(ms);
                }
            }
            if let Some(c) = counters {
                let input = c.to_turn_usage_input(
                    model,
                    dur_ms.or_else(|| msg.meta["responseDurationMs"].as_u64()),
                    msg.updated_at_ms,
                );
                let tu = build_turn_usage_json(pricing, ProviderId::Codex, &input);
                merge_turn_usage_into_meta(&mut msg.meta, tu);
            }
        }
    }

    if total_tokens > 0 || total_in > 0 || total_out > 0 {
        snapshot.usage = UsageSummary {
            input_tokens: total_in,
            output_tokens: total_out,
            cached_input_tokens: total_cached,
            total_tokens,
            cache_write_input_tokens: total_cache_write,
            reasoning_tokens: total_reasoning,
            total_duration_ms,
            ..UsageSummary::default()
        };
    }
    if snapshot.context_state.model_id.is_none() {
        snapshot.context_state.model_id = latest_model;
    }
}

pub(super) fn project_turn_baseline(
    store: &SessionStore,
    key: &SessionKey,
    turn_id: &str,
    apply: &dyn Fn(&SessionKey, SessionDelta),
) {
    let baseline = store
        .inspect_snapshot(key, |s| {
            CodexCounters {
                uncached_input: s.usage.input_tokens,
                visible_output: s.usage.output_tokens,
                cached_input: s.usage.cached_input_tokens,
                cache_write_input: s.usage.cache_write_input_tokens,
                reasoning_output: s.usage.reasoning_tokens,
                total_tokens: s.usage.total_tokens,
            }
            .to_json()
        })
        .unwrap_or_else(|| CodexCounters::default().to_json());
    apply(
        key,
        SessionDelta::NativeExtPatched {
            patch: json!({
                "_codexTurnBaseline": {
                    "turnId": turn_id,
                    "counters": baseline,
                }
            }),
        },
    );
}

pub(super) fn project_token_usage_updated(
    store: &SessionStore,
    key: &SessionKey,
    params: &Value,
    apply: &dyn Fn(&SessionKey, SessionDelta),
) {
    let info = &params["tokenUsage"];
    let total = CodexCounters::from_wire(&info["total"]);
    let last = CodexCounters::from_wire(&info["last"]);
    let cumulative = total.or(last).unwrap_or_default();
    let prev_usage = store.inspect_snapshot(key, |s| s.usage.clone()).unwrap_or_default();
    apply(
        key,
        SessionDelta::UsageUpdated {
            usage: UsageSummary {
                input_tokens: cumulative.uncached_input,
                output_tokens: cumulative.visible_output,
                cached_input_tokens: cumulative.cached_input,
                total_tokens: cumulative.total_tokens,
                cache_write_input_tokens: cumulative.cache_write_input,
                reasoning_tokens: cumulative.reasoning_output,
                total_duration_ms: prev_usage.total_duration_ms,
                total_requests: prev_usage.total_requests,
                cost_usd: None,
                cost_currency: None,
                cost_estimated: false,
                quota_delta_label: prev_usage.quota_delta_label,
                ..UsageSummary::default()
            },
        },
    );

    let turn_id = params["turnId"]
        .as_str()
        .filter(|s| !s.is_empty())
        .map(str::to_owned)
        .or_else(|| store.inspect_snapshot(key, |s| s.run_state.active_turn_id.clone()).flatten());

    if let Some(ref tid) = turn_id {
        let (baseline, model, existing_msg) = store
            .inspect_snapshot(key, |s| {
                let base = (s.native_ext["_codexTurnBaseline"]["turnId"].as_str() == Some(tid.as_str()))
                    .then(|| CodexCounters::from_baseline_json(&s.native_ext["_codexTurnBaseline"]["counters"]))
                    .flatten();
                let model = active_model_from_snapshot(s);
                let msg = s
                    .messages
                    .iter()
                    .rev()
                    .find(|m| m.role == "assistant" && m.turn_id.as_deref() == Some(tid.as_str()))
                    .cloned();
                (base, model, msg)
            })
            .unwrap_or((None, None, None));

        let turn_counters = total
            .and_then(|t| baseline.and_then(|b| t.checked_sub(b)))
            .filter(|c| c.total_tokens > 0 || c.uncached_input > 0 || c.visible_output > 0)
            .or(last)
            .or(total);

        if let Some(tc) = turn_counters {
            let dur_ms = existing_msg
                .as_ref()
                .and_then(|m| m.meta["responseDurationMs"].as_u64())
                .filter(|&v| v > 0);
            let input = tc.to_turn_usage_input(model, dur_ms, now_ms());
            let turn_usage = build_turn_usage_json(store.pricing_service(), ProviderId::Codex, &input);
            apply(
                key,
                SessionDelta::NativeExtPatched {
                    patch: json!({
                        "_codexTurnUsage": {
                            tid.clone(): turn_usage.clone()
                        }
                    }),
                },
            );
            if let Some(updated_msg) = store
                .inspect_snapshot(key, |s| attach_live_turn_usage(s, tid, turn_usage.clone()))
                .flatten()
            {
                apply(key, SessionDelta::MessageUpsert { message: updated_msg });
            }
        }
    }

    let used = last
        .map(|c| c.total_tokens)
        .unwrap_or(cumulative.total_tokens);
    let max_tokens = info["modelContextWindow"].as_u64().unwrap_or(0);
    if max_tokens > 0 || used > 0 {
        let percent = (max_tokens > 0)
            .then(|| ((used as f64 / max_tokens as f64) * 100.0).clamp(0.0, 100.0) as f32);
            apply(
            key,
            SessionDelta::ContextUpdated {
                context_state: ContextWindowState {
                    used_tokens: used,
                    max_tokens,
                    percent,
                    model_id: None,
                    max_tokens_estimated: false,
                },
            },
        );
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::session_runtime::drivers::codex_projection::project_codex_bridge_frame;

    #[test]
    fn codex_live_turn_projects_per_turn_and_cumulative_usage_separately() {
        let store = SessionStore::new();
        let key = SessionKey::validated("default", ProviderId::Codex, "th-telemetry").unwrap();
        let frame = |method: &str, params: Value| {
            json!({
                "type": "bridge_line",
                "data": { "method": method, "params": params }
            })
        };

        project_codex_bridge_frame(
            &store,
            "default",
            &frame("thread/settings/updated", json!({"threadId": "th-telemetry", "model": "gpt-5.4"})),
        );
        project_codex_bridge_frame(
            &store,
            "default",
            &frame("turn/started", json!({"threadId": "th-telemetry", "turn": {"id": "turn-1"}})),
        );
        project_codex_bridge_frame(
            &store,
            "default",
            &frame("item/completed", json!({
                "threadId": "th-telemetry",
                "turnId": "turn-1",
                "item": {"id": "msg-1", "type": "agentMessage", "phase": "final_answer", "text": "Done"}
            })),
        );
        project_codex_bridge_frame(
            &store,
            "default",
            &frame("thread/tokenUsage/updated", json!({
                "threadId": "th-telemetry",
                "turnId": "turn-1",
                "tokenUsage": {
                    "modelContextWindow": 272000,
                    "last": {"inputTokens": 1000, "outputTokens": 250, "cachedInputTokens": 600, "reasoningOutputTokens": 50, "totalTokens": 1250},
                    "total": {"inputTokens": 3000, "outputTokens": 600, "cachedInputTokens": 1800, "cacheWriteInputTokens": 200, "reasoningOutputTokens": 150, "totalTokens": 3600}
                }
            })),
        );
        project_codex_bridge_frame(
            &store,
            "default",
            &frame("turn/completed", json!({
                "threadId": "th-telemetry",
                "turn": {"id": "turn-1", "status": "completed", "durationMs": 5000}
            })),
        );

        let snap = store.snapshot(&key).unwrap();
        // Cumulative usage tracks total (disjoint counters), NOT last!
        assert_eq!(snap.usage.input_tokens, 1000);
        assert_eq!(snap.usage.cached_input_tokens, 1800);
        assert_eq!(snap.usage.cache_write_input_tokens, 200);
        assert_eq!(snap.usage.output_tokens, 450);
        assert_eq!(snap.usage.reasoning_tokens, 150);
        assert_eq!(snap.usage.total_tokens, 3600);
        assert_eq!(snap.usage.total_duration_ms, 5000);
        assert_eq!(snap.usage.total_requests, 0);
        // Context state tracks last.totalTokens against modelContextWindow + active model
        assert_eq!(snap.context_state.used_tokens, 1250);
        assert_eq!(snap.context_state.max_tokens, 272000);
        assert_eq!(snap.context_state.model_id.as_deref(), Some("gpt-5.4"));
        // Final assistant reply carries full per-turn meta.turnUsage
        let reply_msg = snap.messages.iter().find(|m| m.id == "msg-1").unwrap();
        let tu = &reply_msg.meta["turnUsage"];
        assert_eq!(tu["inputTokens"], 1000);
        assert_eq!(tu["outputTokens"], 450);
        assert_eq!(tu["reasoningTokens"], 150);
        assert_eq!(tu["cachedTokens"], 1800);
        assert_eq!(tu["cacheCreationTokens"], 200);
        assert_eq!(tu["durationMs"], 5000);
        assert_eq!(tu["model"], "gpt-5.4");
        assert!(tu.get("tokensPerSecond").is_none(), "whole-turn wall time is not generation duration");
        assert!(tu.get("requestCount").is_none());

        // Terminal replay must not add the duration twice.
        let terminal = frame("turn/completed", json!({
            "threadId": "th-telemetry",
            "turn": {"id": "turn-1", "status": "completed", "durationMs": 5000}
        }));
        project_codex_bridge_frame(&store, "default", &terminal);
        assert_eq!(store.snapshot(&key).unwrap().usage.total_duration_ms, 5000);

        // A second terminal receipt updates the summary even when there is no
        // tokenUsage event after terminal completion.
        project_codex_bridge_frame(&store, "default", &frame("turn/started", json!({
            "threadId": "th-telemetry", "turn": {"id": "turn-2"}
        })));
        project_codex_bridge_frame(&store, "default", &frame("item/completed", json!({
            "threadId": "th-telemetry", "turnId": "turn-2",
            "item": {"id": "msg-2", "type": "agentMessage", "phase": "final_answer", "text": "Done again"}
        })));
        project_codex_bridge_frame(&store, "default", &frame("turn/completed", json!({
            "threadId": "th-telemetry",
            "turn": {"id": "turn-2", "status": "completed", "durationMs": 1200}
        })));
        let latest = store.snapshot(&key).unwrap();
        assert_eq!(latest.usage.total_duration_ms, 6200);
        assert_eq!(latest.usage.total_tokens, 3600);
        assert_eq!(latest.usage.total_requests, 0);
    }

    #[test]
    fn rollout_reply_targets_match_reverse_search_and_first_turn_order() {
        let make = |id: &str, turn: Option<&str>, role: &str, text: &str, phase: Value| SessionMessage {
            id: id.into(),
            role: role.into(),
            text: text.into(),
            thought: None,
            tool_calls: Vec::new(),
            blocks: Vec::new(),
            content_rev: 1,
            turn_id: turn.map(str::to_owned),
            streaming: false,
            meta: json!({"phase": phase}),
            updated_at_ms: 1000,
        };
        let messages = vec![
            make("a-user", Some("a"), "user", "hello", json!(null)),
            make("b-tool", Some("b"), "assistant", "", json!(null)),
            make("a-final-first", Some("a"), "assistant", "first", json!("final_answer")),
            make("c-comment", Some("c"), "assistant", "comment", json!("commentary")),
            make("b-fallback-first", Some("b"), "assistant", "one", json!(null)),
            make("d-no-answer", Some("d"), "user", "pending", json!(null)),
            make("a-final-last", Some("a"), "assistant", "last final", json!("final_answer")),
            make("a-fallback", Some("a"), "assistant", "not preferred", json!(null)),
            make("b-fallback-last", Some("b"), "assistant", "two", json!("unknown")),
            make("b-comment", Some("b"), "assistant", "not a reply", json!("commentary")),
            make("a-empty", Some("a"), "assistant", "  ", json!("final_answer")),
            make("no-turn", None, "assistant", "unattributed", json!("final_answer")),
            make("d-tool", Some("d"), "tool", "tool result", json!("final_answer")),
        ];
        let ordered = ["a", "b", "c", "d"];
        let expected: Vec<_> = ordered.iter()
            .map(|id| (id.to_string(), reply_index(&messages, Some(*id))))
            .collect();
        assert_eq!(rollout_reply_targets(&messages), expected);

        let key = SessionKey::validated("default", ProviderId::Codex, "th-resume-index").unwrap();
        let mut snap = SessionSnapshot::empty(key);
        snap.messages = messages;
        let rollout = BTreeMap::from([
            ("a".to_string(), json!({"model": "gpt-5.4", "duration_ms": 10, "usage": {"input_tokens": 20,"output_tokens": 5,"total_tokens": 25}})),
            ("b".to_string(), json!({"model": "gpt-5.4", "duration_ms": 20, "usage": {"input_tokens": 40,"output_tokens": 10,"total_tokens": 50}})),
            ("c".to_string(), json!({"duration_ms": 30, "usage": {"input_tokens": 60,"output_tokens": 15,"total_tokens": 75}})),
            ("foreign".to_string(), json!({"duration_ms": 99, "usage": {"total_tokens": 9999}})),
        ]);
        hydrate_rollout_telemetry(&mut snap, &rollout, None);
        assert_eq!(snap.usage.total_tokens, 150);
        assert_eq!(snap.usage.total_duration_ms, 60);
        assert_eq!(snap.messages[6].meta["responseDurationMs"], 10);
        assert_eq!(snap.messages[8].meta["responseDurationMs"], 20);
        for i in [2, 3, 4, 7, 9, 10, 11, 12] {
            assert!(snap.messages[i].meta["responseDurationMs"].is_null());
            assert!(snap.messages[i].meta["turnUsage"].is_null());
        }
    }

    #[test]
    fn rollout_hydration_restores_codex_turn_and_cumulative_usage() {
        let key = SessionKey::validated("default", ProviderId::Codex, "th-resume").unwrap();
        let mut snap = SessionSnapshot::empty(key);
        snap.messages.push(SessionMessage {
            id: "m1".into(),
            role: "assistant".into(),
            text: "Restored reply".into(),
            thought: None,
            tool_calls: Vec::new(),
            blocks: Vec::new(),
            content_rev: 1,
            turn_id: Some("t-1".into()),
            streaming: false,
            meta: json!({"phase": "final_answer", "replyFinal": true}),
            updated_at_ms: 1000,
        });
        let mut rollout = BTreeMap::new();
        rollout.insert(
            "t-1".into(),
            json!({
                "model": "gpt-5.4",
                "duration_ms": 8400,
                "usage": {
                    "input_tokens": 5000,
                    "cached_input_tokens": 3500,
                    "output_tokens": 900,
                    "reasoning_output_tokens": 200,
                    "total_tokens": 5900
                }
            }),
        );
        hydrate_rollout_telemetry(&mut snap, &rollout, None);
        assert_eq!(snap.usage.input_tokens, 1500);
        assert_eq!(snap.usage.cached_input_tokens, 3500);
        assert_eq!(snap.usage.output_tokens, 700);
        assert_eq!(snap.usage.reasoning_tokens, 200);
        assert_eq!(snap.usage.total_tokens, 5900);
        assert_eq!(snap.usage.total_duration_ms, 8400);
        assert_eq!(snap.usage.total_requests, 0);
        assert_eq!(snap.messages[0].meta["responseDurationMs"], 8400);
        assert_eq!(snap.messages[0].meta["turnUsage"]["model"], "gpt-5.4");
        assert_eq!(snap.messages[0].meta["turnUsage"]["cachedTokens"], 3500);
    }
}
