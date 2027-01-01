//! Antigravity ACP advertises _meta.antigravity.turnUsage. Its usage receipt is
//! absolute within one prompt, echoed by the final prompt response. Unlike
//! standard ACP TokenUsage, Antigravity input is already exclusive of cache.
use crate::session_runtime::{
    store::SessionStore,
    turn_telemetry::{TurnUsageInput, build_turn_usage_json, merge_turn_usage_into_meta},
    types::{ProviderId, SessionKey, UsageSummary, now_ms},
};
use serde_json::{Value, json};

pub(crate) fn measurement(raw: &Value) -> Option<UsageSummary> {
    let input = raw["inputTokens"].as_u64()?;
    let output = raw["outputTokens"].as_u64()?;
    let cached = raw["cachedReadTokens"].as_u64()?;
    let write = raw["cachedWriteTokens"].as_u64()?;
    let thought = raw["thoughtTokens"].as_u64()?;
    let total = raw["totalTokens"].as_u64()?;
    // Observed native 1.6.7: output includes thought, input excludes cache.
    // An inconsistent/partial counter cannot be converted to a priced partition.
    let visible = output.checked_sub(thought)?;
    if input
        .checked_add(output)?
        .checked_add(cached)?
        .checked_add(write)?
        != total
    {
        return None;
    }
    Some(UsageSummary {
        input_tokens: input,
        output_tokens: visible,
        reasoning_tokens: thought,
        cached_input_tokens: cached,
        cache_write_input_tokens: write,
        total_tokens: total,
        ..Default::default()
    })
}

fn replace_part(total: &mut u64, previous: u64, next: u64) {
    *total = total.saturating_sub(previous).saturating_add(next);
}

/// A live notification and the terminal response carry the same absolute turn
/// measurement. Replace that one turn's contribution atomically; equal values
/// across two distinct turns remain two distinct observations.
pub(super) fn project(
    store: &SessionStore,
    key: &SessionKey,
    turn: &str,
    expected_execution: Option<&str>,
    raw: &Value,
    duration_ms: Option<u64>,
) {
    let Some(measured) = measurement(raw) else {
        return;
    };
    // This is emitted at a turn boundary, not per streaming chunk. Use the
    // existing revision-CAS replacement so the receipt, totals and message
    // metadata persist together (including across host restart).
    for _ in 0..3 {
        let Some(mut snap) = store.snapshot(key) else {
            return;
        };
        if snap.run_state.active_turn_id.as_deref() != Some(turn)
            || expected_execution
                .is_some_and(|id| snap.native_ext["executionId"].as_str() != Some(id))
        {
            return;
        }
        let execution = snap.native_ext["executionId"].as_str();
        let previous = &snap.native_ext["acpAgyTurnUsageReceipt"];
        let same_turn = previous["turnId"] == turn && previous["executionId"].as_str() == execution;
        let old = if same_turn {
            serde_json::from_value::<UsageSummary>(previous["usage"].clone()).unwrap_or_default()
        } else {
            UsageSummary::default()
        };
        let mut next = measured.clone();
        next.total_duration_ms = duration_ms.unwrap_or(old.total_duration_ms);
        if snap.native_ext["acpAbsoluteUsage"] != true {
            replace_part(
                &mut snap.usage.input_tokens,
                old.input_tokens,
                next.input_tokens,
            );
            replace_part(
                &mut snap.usage.output_tokens,
                old.output_tokens,
                next.output_tokens,
            );
            replace_part(
                &mut snap.usage.reasoning_tokens,
                old.reasoning_tokens,
                next.reasoning_tokens,
            );
            replace_part(
                &mut snap.usage.cached_input_tokens,
                old.cached_input_tokens,
                next.cached_input_tokens,
            );
            replace_part(
                &mut snap.usage.cache_write_input_tokens,
                old.cache_write_input_tokens,
                next.cache_write_input_tokens,
            );
            replace_part(
                &mut snap.usage.total_tokens,
                old.total_tokens,
                next.total_tokens,
            );
        }
        replace_part(
            &mut snap.usage.total_duration_ms,
            old.total_duration_ms,
            next.total_duration_ms,
        );
        // Do not assign an aggregate to the currently selected model, fabricate
        // request counts, estimate account debit or borrow Hub quota. The
        // native receipt does not report those facts.
        // The extension reports cumulative counts across model calls, not a
        // model split. Identity can survive an identical echo, or growth with
        // matching explicit labels, but cannot be recovered after an unlabeled
        // contribution or conflicting model. Do not borrow the current selection.
        let raw_model = raw["model"].as_str().map(str::trim).filter(|s| !s.is_empty());
        let previous_model = previous["model"].as_str().map(str::trim).filter(|s| !s.is_empty());
        let mut prior = old.clone();
        prior.total_duration_ms = 0;
        let identical = prior == measured;
        let ambiguous = same_turn && (
            previous["modelAmbiguous"] == true
                || matches!((previous_model, raw_model), (Some(a), Some(b)) if a != b)
                || (!identical && (previous_model.is_none() || raw_model.is_none()))
        );
        let observed_model = if ambiguous { None } else if same_turn && identical {
            raw_model.or(previous_model).map(str::to_owned)
        } else {
            raw_model.map(str::to_owned)
        };
        let receipt_model = observed_model.clone();
        if snap.native_ext["acpAbsoluteUsage"] != true {
            // These are fallback aggregate projections, not absolute native
            // model-partitioned totals. Recompute from the replaced receipts
            // instead of retaining an estimate for a previous set of counters.
            snap.usage.equivalent_cost_usd = None;
            snap.usage.equivalent_cost_cny = None;
            if snap.usage.cost_estimated {
                snap.usage.cost_usd = None;
                snap.usage.cost_currency = None;
                snap.usage.cost_estimated = false;
            }
        }
        let usage = TurnUsageInput {
            input_tokens: next.input_tokens,
            output_tokens: next.output_tokens,
            reasoning_tokens: next.reasoning_tokens,
            cached_tokens: next.cached_input_tokens,
            cache_creation_tokens: next.cache_write_input_tokens,
            total_tokens: next.total_tokens,
            duration_ms: (next.total_duration_ms > 0).then_some(next.total_duration_ms),
            model: observed_model,
            updated_at_ms: now_ms(),
            ..Default::default()
        };
        if let Some(index) = snap
            .messages
            .iter()
            .rposition(|m| m.role == "assistant" && m.turn_id.as_deref() == Some(turn))
        {
            // Native AGY sends cumulative usage after each model call in a
            // multi-step turn. Move the single receipt to the newest actual
            // assistant row, rather than leaving one copy on each step.
            for (i, message) in snap.messages.iter_mut().enumerate() {
                if i != index
                    && message.role == "assistant"
                    && message.turn_id.as_deref() == Some(turn)
                    && message.meta["acpAgyUsageTurn"] == turn
                {
                    // Explicit null prevents history-recovery from restoring the
                    // obsolete receipt to an otherwise unchanged assistant row.
                    message.meta["turnUsage"] = Value::Null;
                    message.meta["acpAgyUsageTurn"] = Value::Null;
                }
            }
            let message = &mut snap.messages[index];
            let mut wire = build_turn_usage_json(store.pricing_service(), ProviderId::Agy, &usage);
            // Android's generic historical fallback must not reprice based on
            // the current UI model when this aggregate has no native model split.
            wire["acpPartitionedPricing"] = json!(true);
            merge_turn_usage_into_meta(&mut message.meta, wire);
            message.meta["acpAgyUsageTurn"] = json!(turn);
        }
        snap.native_ext["acpAgyTurnUsageReceipt"] = json!({
            "turnId": turn, "executionId": execution, "usage": next, "model": receipt_model, "modelAmbiguous": ambiguous
        });
        let revision = snap.revision;
        if store
            .replace_snapshot_at_revision(snap, Some(revision))
            .is_some()
        {
            return;
        }
    }
}

// Only the AGY extension's own terminal receipt uses the Antigravity partition.
pub(super) fn project_terminal(
    store: &SessionStore,
    key: &SessionKey,
    turn: &str,
    execution: &str,
    result: &Value,
    duration_ms: u64,
) {
    if store.inspect_snapshot(key, |s| {
        s.native_ext["executionId"].as_str() == Some(execution)
            && (s.native_ext["acpProvider"] == "agy"
                || s.native_ext["acpAgyTurnUsageReceipt"]["executionId"].as_str()
                    == Some(execution))
    }) != Some(true)
    {
        return;
    }
    if let Some(raw) = result.get("usage").filter(|raw| measurement(raw).is_some()) {
        project(store, key, turn, Some(execution), raw, Some(duration_ms));
    } else if let Some(raw) = store.inspect_snapshot(key, |snap| {
        let receipt = &snap.native_ext["acpAgyTurnUsageReceipt"];
        if receipt["turnId"] != turn || receipt["executionId"] != execution { return None; }
        let usage: UsageSummary = serde_json::from_value(receipt["usage"].clone()).ok()?;
        Some(json!({
            "inputTokens":usage.input_tokens,"outputTokens":usage.output_tokens.checked_add(usage.reasoning_tokens)?,
            "cachedReadTokens":usage.cached_input_tokens,"cachedWriteTokens":usage.cache_write_input_tokens,
            "thoughtTokens":usage.reasoning_tokens,"totalTokens":usage.total_tokens,"model":receipt["model"]
        }))
    }).flatten() {
        project(store,key,turn,Some(execution),&raw,Some(duration_ms));
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::session_runtime::types::{RunPhase, RunState, SessionDelta};

    fn begin(store: &SessionStore, key: &SessionKey, turn: &str) {
        store.apply_delta(
            key,
            SessionDelta::RunStateChanged {
                run_state: RunState {
                    phase: RunPhase::Running,
                    active_turn_id: Some(turn.into()),
                    ..Default::default()
                },
            },
        );
        store.apply_delta(
            key,
            SessionDelta::MessageAppend {
                message_id: format!("assistant-{turn}"),
                role: "assistant".into(),
                turn_id: Some(turn.into()),
                delta: "Native reply".into(),
            },
        );
    }

    #[test]
    fn agy_native_mock_wire_two_equal_turns_and_terminal_echo_are_exact() {
        let store = SessionStore::new();
        let key = SessionKey::validated("default", ProviderId::Acp, "agy-session").unwrap();
        store.apply_delta(
            &key,
            SessionDelta::NativeExtPatched {
                patch: json!({"executionId":"native-exec","acpProvider":"agy"}),
            },
        );
        // Recorded from official AGY 1.6.7 against an isolated Gemini-compatible
        // local server: prompt=123, cached=20, visible output=17, thought=7.
        let raw = json!({"inputTokens":103,"outputTokens":24,"cachedReadTokens":20,
            "cachedWriteTokens":0,"thoughtTokens":7,"totalTokens":147});
        let update = json!({"sessionUpdate":"usage_update","used":147,"size":1048576,
            "_meta":{"antigravity":{"turnUsage":raw}}});
        begin(&store, &key, "acp-prompt-a");
        super::super::project_acp_update_turn(&store, &key, &update, Some("acp-prompt-a"));
        project_terminal(
            &store,
            &key,
            "acp-prompt-a",
            "native-exec",
            &json!({"stopReason":"end_turn","usage":raw}),
            500,
        );
        let a = store.snapshot(&key).unwrap();
        assert_eq!(a.usage.total_tokens, 147);
        assert_eq!(a.usage.input_tokens, 103);
        assert_eq!(a.usage.output_tokens, 17);
        assert_eq!(a.usage.reasoning_tokens, 7);
        assert_eq!(a.usage.cached_input_tokens, 20);
        assert_eq!(a.usage.total_duration_ms, 500);
        assert_eq!(a.messages[0].meta["turnUsage"]["totalTokens"], 147);
        assert_eq!(a.messages[0].meta["turnUsage"]["durationMs"], 500);
        begin(&store, &key, "acp-prompt-b");
        // An old-generation or old-turn receipt cannot mutate the current turn.
        project_terminal(
            &store,
            &key,
            "acp-prompt-a",
            "native-exec",
            &json!({"usage":raw}),
            900,
        );
        project_terminal(
            &store,
            &key,
            "acp-prompt-b",
            "other-exec",
            &json!({"usage":raw}),
            900,
        );
        super::super::project_acp_update_turn(&store, &key, &update, Some("acp-prompt-b"));
        project_terminal(
            &store,
            &key,
            "acp-prompt-b",
            "native-exec",
            &json!({"stopReason":"end_turn","usage":raw}),
            800,
        );
        let b = store.snapshot(&key).unwrap();
        assert_eq!(b.usage.total_tokens, 294);
        assert_eq!(b.usage.input_tokens, 206);
        assert_eq!(b.usage.output_tokens, 34);
        assert_eq!(b.usage.reasoning_tokens, 14);
        assert_eq!(b.usage.cached_input_tokens, 40);
        assert_eq!(b.usage.total_duration_ms, 1300);
        assert_eq!(b.usage.total_requests, 0);
        assert!(b.usage.cost_usd.is_none());
        assert!(b.usage.quota_delta_label.is_none());
        assert_eq!(b.messages[1].meta["turnUsage"]["totalTokens"], 147);
    }
    #[test]
    fn agy_multistep_absolute_receipt_moves_to_latest_real_assistant_row() {
        let store = SessionStore::new();
        let key = SessionKey::validated("default", ProviderId::Acp, "agy-multi").unwrap();
        store.apply_delta(
            &key,
            SessionDelta::NativeExtPatched {
                patch: json!({"executionId":"native-exec","acpProvider":"agy"}),
            },
        );
        let turn = "acp-prompt-multi";
        begin(&store, &key, turn);
        let initial = json!({"inputTokens":103,"outputTokens":24,"cachedReadTokens":20,
            "cachedWriteTokens":0,"thoughtTokens":7,"totalTokens":147,"model":"native-model"});
        let cumulative = json!({"inputTokens":206,"outputTokens":48,"cachedReadTokens":40,
            "cachedWriteTokens":0,"thoughtTokens":14,"totalTokens":294,"model":"native-model"});
        let event = |raw: Value| {
            json!({"sessionUpdate":"usage_update","used":147,"size":1048576,
            "_meta":{"antigravity":{"turnUsage":raw}}})
        };
        super::super::project_acp_update_turn(&store, &key, &event(initial), Some(turn));
        store.apply_delta(
            &key,
            SessionDelta::MessageFinish {
                message_id: format!("assistant-{turn}"),
                final_text: None,
            },
        );
        store.apply_delta(
            &key,
            SessionDelta::MessageAppend {
                message_id: "native-second-step".into(),
                role: "assistant".into(),
                turn_id: Some(turn.into()),
                delta: "Second reply".into(),
            },
        );
        super::super::project_acp_update_turn(&store, &key, &event(cumulative.clone()), Some(turn));
        // A final response that loses the usage field still records elapsed
        // wall time from the exact same observed native turn receipt.
        project_terminal(
            &store,
            &key,
            turn,
            "native-exec",
            &json!({"stopReason":"end_turn"}),
            1200,
        );
        let snap = store.snapshot(&key).unwrap();
        assert_eq!(snap.usage.total_tokens, 294);
        assert_eq!(snap.usage.total_duration_ms, 1200);
        assert!(snap.messages[0].meta["turnUsage"].is_null());
        assert_eq!(snap.messages[1].meta["turnUsage"]["totalTokens"], 294);
        assert_eq!(snap.messages[1].meta["turnUsage"]["durationMs"], 1200);
        assert_eq!(snap.messages[1].meta["turnUsage"]["model"], "native-model");
        assert_eq!(
            snap.messages
                .iter()
                .filter_map(|m| m.meta["turnUsage"]["totalTokens"].as_u64())
                .sum::<u64>(),
            294
        );
    }
    #[test]
    fn agy_aggregate_conflicting_or_missing_contribution_stays_unpriced() {
        for (first, second, third, identical_second, expected) in [
            (Some("a"), Some("b"), Some("b"), false, None),
            (None, Some("a"), Some("a"), false, None),
            (Some("a"), None, Some("a"), false, None),
            (Some("a"), Some("a"), Some("a"), false, Some("a")),
            (Some("a"), None, Some("a"), true, Some("a")),
            (Some("a"), Some("b"), Some("a"), true, None),
        ] {
            let store = SessionStore::new();
            let key = SessionKey::validated("default", ProviderId::Acp, "agy-model-aggregate").unwrap();
            store.apply_delta(&key, SessionDelta::NativeExtPatched {
                patch:json!({"executionId":"native-exec","acpProvider":"agy"}),
            });
            let turn = "acp-prompt";
            begin(&store, &key, turn);
            let raw = |multiple: u64, model: Option<&str>| json!({
                "inputTokens":103*multiple,"outputTokens":24*multiple,
                "cachedReadTokens":20*multiple,"cachedWriteTokens":0,
                "thoughtTokens":7*multiple,"totalTokens":147*multiple,"model":model
            });
            project(&store, &key, turn, Some("native-exec"), &raw(1, first), None);
            // Previous fallback totals must not survive a changed receipt.
            let mut snap = store.snapshot(&key).unwrap();
            snap.usage.equivalent_cost_usd = Some(1.0);
            snap.usage.equivalent_cost_cny = Some(7.0);
            snap.usage.cost_usd = Some(1.0);
            snap.usage.cost_estimated = true;
            store.replace_snapshot(snap);
            project(&store, &key, turn, Some("native-exec"),
                &raw(if identical_second {1} else {2}, second), None);
            project(&store, &key, turn, Some("native-exec"), &raw(3, third), None);
            project_terminal(&store, &key, turn, "native-exec", &json!({}), 500);
            let snap = store.snapshot(&key).unwrap();
            assert_eq!(snap.usage.total_tokens, 441);
            assert_eq!(snap.messages[0].meta["turnUsage"]["model"].as_str(), expected);
            assert_eq!(snap.native_ext["acpAgyTurnUsageReceipt"]["modelAmbiguous"], expected.is_none());
            assert!(snap.usage.equivalent_cost_usd.is_none());
            assert!(snap.usage.equivalent_cost_cny.is_none());
            assert!(snap.usage.cost_usd.is_none());
            assert!(snap.messages[0].meta["turnUsage"]["equivalentCostUsd"].is_null());

            // A different native turn does not inherit the former ambiguity.
            begin(&store, &key, "next");
            project(&store, &key, "next", Some("native-exec"), &raw(1, Some("c")), None);
            let snap = store.snapshot(&key).unwrap();
            assert_eq!(snap.native_ext["acpAgyTurnUsageReceipt"]["model"], "c");
            assert_eq!(snap.native_ext["acpAgyTurnUsageReceipt"]["modelAmbiguous"], false);
        }
    }

}
