use crate::services::usage_ledger::period_meter::{NativeSample, TokenCounters};
use serde_json::Value;

/// Reads a turn-scoped usage result from Claude stream-json input mode. The
/// caller must already prove this is newly observed stdout of the admitted
/// native session, not the initial watch_events replay or transcript hydration.
pub(crate) fn claude_result_usage(
    event: &Value,
    native_thread: &str,
) -> Option<(String, Option<String>, Option<i64>, NativeSample)> {
    if event["type"].as_str()? != "result" || event["session_id"].as_str()? != native_thread {
        return None;
    }
    let subtype = event["subtype"].as_str()?;
    if subtype != "success" && !subtype.starts_with("error_") {
        return None;
    }
    let uuid = native_uuid(event["uuid"].as_str()?)?;
    let usage = event.get("usage")?.as_object()?;
    let count = |name| usage.get(name).and_then(Value::as_u64);
    let uncached_input = count("input_tokens");
    let cache_read_input = count("cache_read_input_tokens");
    let cache_write_input = count("cache_creation_input_tokens");
    let gross_output = count("output_tokens");
    let observed = [
        uncached_input,
        cache_read_input,
        cache_write_input,
        gross_output,
    ];
    if !observed.iter().any(Option::is_some)
        || ((subtype == "error_during_execution" || event["is_error"].as_bool() == Some(true))
            && !observed.into_iter().flatten().any(|n| n > 0))
    {
        // A CLI crash can produce a zero-filled result. It is not evidence of
        // zero usage; nonzero counters on a real error are still usage.
        return None;
    }
    let gross_input = match (uncached_input, cache_read_input, cache_write_input) {
        (Some(a), Some(b), Some(c)) => Some(a.checked_add(b)?.checked_add(c)?),
        _ => None,
    };
    let gross_total = match (gross_input, gross_output) {
        (Some(a), Some(b)) => Some(a.checked_add(b)?),
        _ => None,
    };
    Some((
        format!("claude:result:{uuid}"),
        None, // A result's modelUsage keys are cumulative; not this turn's model.
        None, // The documented result has no occurrence time: tag at stdout.
        NativeSample::Transaction {
            tokens: TokenCounters {
                uncached_input,
                cache_read_input,
                cache_write_input,
                gross_input,
                gross_output,
                gross_total,
                ..TokenCounters::default()
            },
            requests: None, // num_turns is not a native API request count.
            money: None,    // total_cost_usd spans this stream and resumed spend.
        },
    ))
}

fn native_uuid(id: &str) -> Option<String> {
    (id.len() == 36
        && id.bytes().enumerate().all(|(i, b)| {
            if matches!(i, 8 | 13 | 18 | 23) {
                b == b'-'
            } else {
                b.is_ascii_hexdigit()
            }
        }))
    .then(|| id.to_ascii_lowercase())
}

/// Projects Claude Code `result` telemetry into cumulative `UsageSummary`, per-turn
/// `SessionMessage.meta["turnUsage"]`, and per-model `ContextWindowState` when reported.
pub(crate) fn project_result_telemetry(
    snapshot: Option<&crate::session_runtime::types::SessionSnapshot>,
    ev: &Value,
    pricing: Option<&crate::services::pricing_catalog::PricingService>,
) -> (
    Option<crate::session_runtime::types::UsageSummary>,
    Option<crate::session_runtime::types::SessionMessage>,
    Option<crate::session_runtime::types::ContextWindowState>,
) {
    use crate::session_runtime::{
        turn_telemetry::{
            active_model_from_snapshot, build_turn_usage_json, merge_turn_usage_into_meta,
            TurnUsageInput,
        },
        types::{now_ms, ContextWindowState, ProviderId, UsageSummary},
    };

    let usage_obj = ev["usage"].as_object();
    let input = usage_obj
        .and_then(|u| u.get("input_tokens"))
        .and_then(Value::as_u64)
        .unwrap_or(0);
    let output = usage_obj
        .and_then(|u| u.get("output_tokens"))
        .and_then(Value::as_u64)
        .unwrap_or(0);
    let cached = usage_obj
        .and_then(|u| u.get("cache_read_input_tokens"))
        .and_then(Value::as_u64)
        .unwrap_or(0);
    let cache_write = usage_obj
        .and_then(|u| u.get("cache_creation_input_tokens"))
        .and_then(Value::as_u64)
        .unwrap_or(0);
    let duration_ms = ev["duration_ms"].as_u64().filter(|&v| v > 0);
    let total_cost_usd = ev["total_cost_usd"]
        .as_f64()
        .filter(|v| v.is_finite() && *v >= 0.0);

    // modelUsage may include several distinct models across the stream.
    // Choose only the current exact native model (or a sole unambiguous model).
    let entries = ev["modelUsage"].as_object();
    let model = snapshot.and_then(active_model_from_snapshot).or_else(|| {
        entries.filter(|m|m.len()==1).and_then(|m|m.keys().next()).cloned()
    });
    let context_window = model.as_deref().and_then(|id|entries?.get(id))
        .and_then(|entry|entry["contextWindow"].as_u64()).filter(|&v|v>0);

    let turn_total = input
        .saturating_add(output)
        .saturating_add(cached)
        .saturating_add(cache_write);
    let has_tokens = turn_total > 0;

    let next_usage = if has_tokens || total_cost_usd.is_some() {
        let prev = snapshot.map(|s| &s.usage);
        let prev_in = prev.map_or(0, |u| u.input_tokens);
        let prev_out = prev.map_or(0, |u| u.output_tokens);
        let prev_cached = prev.map_or(0, |u| u.cached_input_tokens);
        let prev_cw = prev.map_or(0, |u| u.cache_write_input_tokens);
        let prev_dur = prev.map_or(0, |u| u.total_duration_ms);
        let prev_req = prev.map_or(0, |u| u.total_requests);
        let cum_in = prev_in.saturating_add(input);
        let cum_out = prev_out.saturating_add(output);
        let cum_cached = prev_cached.saturating_add(cached);
        let cum_cw = prev_cw.saturating_add(cache_write);
        let cum_total = cum_in
            .saturating_add(cum_out)
            .saturating_add(cum_cached)
            .saturating_add(cum_cw);
        Some(UsageSummary {
            input_tokens: cum_in,
            output_tokens: cum_out,
            cached_input_tokens: cum_cached,
            total_tokens: cum_total,
            cache_write_input_tokens: cum_cw,
            reasoning_tokens: prev.map_or(0, |u| u.reasoning_tokens),
            total_duration_ms: prev_dur.saturating_add(duration_ms.unwrap_or(0)),
            total_requests: prev_req,
            cost_usd: total_cost_usd.or_else(|| prev.and_then(|u| u.cost_usd)),
            cost_currency: total_cost_usd
                .map(|_| "USD".to_owned())
                .or_else(|| prev.and_then(|u| u.cost_currency.clone())),
            cost_estimated: total_cost_usd.is_none() && prev.is_some_and(|u| u.cost_estimated),
            quota_delta_label: prev.and_then(|u| u.quota_delta_label.clone()),
                ..UsageSummary::default()
        })
    } else {
        None
    };

    let updated_msg = if has_tokens || duration_ms.is_some() {
        snapshot
            .and_then(|s| s.messages.iter().rev().find(|m| m.role == "assistant").cloned())
            .map(|mut msg| {
                // Claude's `total_cost_usd` is cumulative for the stream; compute single-turn
                // delta against previous session cost when available, else let PricingService estimate.
                let prev_cost = snapshot.and_then(|s|s.usage.cost_usd.filter(|_|!s.usage.cost_estimated));
                let turn_native_cost = match (total_cost_usd, prev_cost) {
                    (Some(cur), Some(prev)) if cur >= prev => Some(cur - prev).filter(|&d| d > 0.0),
                    (Some(cur), None) => Some(cur),
                    _ => None,
                };
                let input_stats = TurnUsageInput {
                    input_tokens: input,
                    output_tokens: output,
                    reasoning_tokens: 0,
                    cached_tokens: cached,
                    cache_creation_tokens: cache_write,
                    total_tokens: turn_total,
                    model: model.clone(),
                    duration_ms,
                    request_count: 0,
                    native_cost_usd: turn_native_cost,
                    cost_currency: turn_native_cost.map(|_| "USD".to_owned()),
                    updated_at_ms: now_ms(),
                    ..TurnUsageInput::default()
                };
                let tu = build_turn_usage_json(pricing, ProviderId::Claude, &input_stats);
                merge_turn_usage_into_meta(&mut msg.meta, tu);
                if let Some(ms) = duration_ms {
                    msg.meta["responseDurationMs"] = serde_json::json!(ms);
                }
                msg
            })
    } else {
        None
    };

    let next_ctx = context_window.map(|cw| {
        let existing = snapshot.map(|s| &s.context_state);
        let used = existing
            .map(|c| c.used_tokens)
            .filter(|&u| u > 0)
            .unwrap_or(0);
        ContextWindowState {
            used_tokens: used,
            max_tokens: cw,
            percent: (used > 0).then(|| ((used as f64 / cw as f64) * 100.0).clamp(0.0, 100.0) as f32),
            model_id: model,
            max_tokens_estimated: false,
        }
    });

    (next_usage, updated_msg, next_ctx)
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    const THREAD: &str = "123e4567-e89b-12d3-a456-426614174000";
    const EVENT: &str = "123E4567-E89B-12D3-A456-426614174001";

    fn result() -> Value {
        json!({
            "type":"result","subtype":"success","is_error":false,"session_id":THREAD,"uuid":EVENT,
            "num_turns":3,"total_cost_usd":18.5,
            "modelUsage":{"claude-one":{"inputTokens":324},"claude-two":{"outputTokens":820}},
            "usage":{
                "input_tokens":20,"cache_read_input_tokens":90,"cache_creation_input_tokens":15,
                "output_tokens":36,"cache_creation":{"ephemeral_5m_input_tokens":15},
                "server_tool_use":{"web_search_requests":2}
            }
        })
    }

    #[test]
    fn result_does_not_count_turns_as_api_requests_or_choose_other_model_capacity() {
        let key=crate::session_runtime::types::SessionKey::validated("default",crate::session_runtime::types::ProviderId::Claude,THREAD).unwrap();
        let mut snapshot=crate::session_runtime::types::SessionSnapshot::empty(key);
        snapshot.context_state.model_id=Some("claude-one".to_owned());
        let mut ev=result();
        ev["modelUsage"]["claude-one"]["contextWindow"]=json!(100_000);
        ev["modelUsage"]["claude-two"]["contextWindow"]=json!(500_000);
        let (usage,_,ctx)=project_result_telemetry(Some(&snapshot),&ev,None);
        assert_eq!(usage.unwrap().total_requests,0);
        let ctx=ctx.unwrap();
        assert_eq!(ctx.max_tokens,100_000);
        assert_eq!(ctx.used_tokens,0);
        let (_,_,unknown)=project_result_telemetry(None,&ev,None);
        assert!(unknown.is_none());
    }

    #[test]
    fn takes_turn_usage_only_and_preserves_disjoint_input() {
        let (id, model, occurred, sample) = claude_result_usage(&result(), THREAD).unwrap();
        assert_eq!(id, "claude:result:123e4567-e89b-12d3-a456-426614174001");
        assert_eq!((model, occurred), (None, None));
        let NativeSample::Transaction {
            tokens,
            requests,
            money,
        } = sample
        else {
            panic!()
        };
        assert_eq!(tokens.uncached_input, Some(20));
        assert_eq!(tokens.cache_read_input, Some(90));
        assert_eq!(tokens.cache_write_input, Some(15));
        assert_eq!(tokens.gross_input, Some(125));
        assert_eq!(tokens.gross_output, Some(36));
        assert_eq!(tokens.gross_total, Some(161));
        assert_eq!(
            (tokens.visible_output, tokens.reasoning_output),
            (None, None)
        );
        assert_eq!((requests, money), (None, None));
    }

    #[test]
    fn missing_and_invalid_values_do_not_become_zero_or_guess_totals() {
        let mut event = result();
        event["usage"] = json!({"input_tokens":4,"cache_read_input_tokens":-1,"output_tokens":0});
        let NativeSample::Transaction { tokens, .. } =
            claude_result_usage(&event, THREAD).unwrap().3
        else {
            panic!()
        };
        assert_eq!(
            (tokens.uncached_input, tokens.gross_output),
            (Some(4), Some(0))
        );
        assert_eq!(
            (
                tokens.cache_read_input,
                tokens.gross_input,
                tokens.gross_total
            ),
            (None, None, None)
        );
        event["usage"] = json!({"input_tokens":u64::MAX,"cache_read_input_tokens":1,"cache_creation_input_tokens":0});
        assert!(claude_result_usage(&event, THREAD).is_none());
    }

    #[test]
    fn rejects_unowned_or_malformed_packet_and_zero_filled_failure_but_retains_measured_error() {
        let mut event = result();
        assert!(claude_result_usage(&event, "another thread").is_none());
        event["type"] = json!("assistant");
        assert!(claude_result_usage(&event, THREAD).is_none());
        event["type"] = json!("result");
        event["uuid"] = Value::Null;
        assert!(claude_result_usage(&event, THREAD).is_none());
        event["uuid"] = json!(EVENT);
        event["subtype"] = json!("error_during_execution");
        assert!(claude_result_usage(&event, THREAD).is_some());
        event["usage"] = json!({"input_tokens":0,"output_tokens":0});
        assert!(claude_result_usage(&event, THREAD).is_none());
    }
}
