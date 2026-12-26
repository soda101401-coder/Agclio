use crate::services::usage_ledger::period_meter::{Money, MoneyKind, NativeSample, TokenCounters};
use serde_json::Value;

/// Decode one OpenCode v2 native step settlement. Call only on admitted live
/// /api/event frames, never on /sync, a reconciled snapshot, or v1 projections.
/// `started` must come from this same live owner binding; it is optional
/// attribution, not a prerequisite for measuring a settled step.
pub(crate) fn opencode_v2_step_usage(
    event: &Value,
    native_thread: &str,
    started: Option<&Value>,
) -> Option<(String, Option<String>, Option<i64>, NativeSample)> {
    let (data, seq, created) = v2_step_envelope(event, native_thread)?;
    match event["type"].as_str()? {
        "session.step.ended" | "session.step.failed" => {}
        _ => return None,
    }
    let id = v2_event_id(event)?;
    let assistant_id = native_id(data["assistantMessageID"].as_str()?)?;
    let model = started.and_then(|start| {
        let (payload, start_seq, start_created) = v2_step_envelope(start, native_thread)?;
        if start["type"] != "session.step.started"
            || start_seq >= seq
            || start_created > created
            || payload["assistantMessageID"].as_str()? != assistant_id
        {
            return None;
        }
        model_ref(&payload["model"])
    });
    let measure = step_measurement(data, true)?;
    Some((id, model, Some(created), measure))
}

/// Compaction can make a separate native model request without a chat
/// step. Its public terminal event is the transaction view; the internal
/// session.usage.recorded and public session.usage.updated are not additional
/// receipts. A caller still needs the exact current native owner and feed.
#[cfg(test)]
pub(crate) fn opencode_v2_compaction_usage(
    event: &Value,
    native_thread: &str,
) -> Option<(String, Option<String>, Option<i64>, NativeSample)> {
    let (data, _, created) = v2_step_envelope(event, native_thread)?;
    let model = match event["type"].as_str()? {
        "session.compaction.ended" => model_ref(&data["model"]),
        "session.compaction.failed" => None,
        _ => return None,
    };
    Some((
        v2_event_id(event)?,
        model,
        Some(created),
        step_measurement(data, true)?,
    ))
}

fn v2_event_id(event: &Value) -> Option<String> {
    let id = native_id(event["id"].as_str()?)?.strip_prefix("evt_")?;
    (!id.is_empty()).then(|| format!("opencode:v2:evt_{id}"))
}

fn v2_step_envelope<'a>(event: &'a Value, native_thread: &str) -> Option<(&'a Value, u64, i64)> {
    native_id(native_thread)?;
    let data = event.get("data")?;
    let durable = event.get("durable")?;
    if data["sessionID"].as_str()? != native_thread
        || durable["aggregateID"].as_str()? != native_thread
        || durable["version"].as_u64()? != 1
    {
        return None;
    }
    let created = event["created"].as_i64().filter(|v| *v > 0)?;
    Some((data, durable["seq"].as_u64()?, created))
}

fn model_ref(value: &Value) -> Option<String> {
    let provider = native_id(value["providerID"].as_str()?)?;
    let model = native_id(value["id"].as_str()?)?;
    (provider.len() + 1 + model.len() <= 256 && !provider.contains('/'))
        .then(|| format!("{provider}/{model}"))
}

/// Legacy v1 alternative only for a positively identified legacy stream.
/// Do not enable on v2 hosts alongside opencode_v2_step_usage.
#[cfg(test)]
pub(crate) fn opencode_v1_step_usage(
    event: &Value,
    native_thread: &str,
) -> Option<(String, Option<String>, Option<i64>, NativeSample)> {
    native_id(native_thread)?;
    if event["type"].as_str()? != "message.part.updated" {
        return None;
    }
    let part = &event["properties"]["part"];
    if part["type"].as_str()? != "step-finish" || part["sessionID"].as_str()? != native_thread {
        return None;
    }
    let id = native_id(part["id"].as_str()?)?;
    native_id(part["messageID"].as_str()?)?;
    // V1 lacks model/time on the terminal part. The current selected model or
    // the containing message's latest update do not prove this step's model.
    Some((
        format!("opencode:v1:{id}"),
        None,
        None,
        step_measurement(part, false)?,
    ))
}

fn native_id(id: &str) -> Option<&str> {
    (!id.trim().is_empty() && id.len() <= 224 && !id.chars().any(char::is_control)).then_some(id)
}

fn step_measurement(receipt: &Value, v2: bool) -> Option<NativeSample> {
    let t = &receipt["tokens"];
    let uncached_input = t["input"].as_u64();
    let cache_read_input = t["cache"]["read"].as_u64();
    let cache_write_input = t["cache"]["write"].as_u64();
    let reported_output = t["output"].as_u64();
    let reasoning_output = t["reasoning"].as_u64();
    // V2's SessionUsage explicitly sends visibleOutputTokens. Older v1
    // reported LanguageModelV2Usage.outputTokens without normalizing it;
    // reasoning can already be included. Preserve the independent thinking
    // counter but do not label v1 output visible/gross or combine it.
    let visible_output = if v2 { reported_output } else { None };
    let gross_input = match (uncached_input, cache_read_input, cache_write_input) {
        (Some(a), Some(b), Some(c)) => Some(a.checked_add(b)?.checked_add(c)?),
        _ => None,
    };
    let gross_output = match (visible_output, reasoning_output) {
        (Some(a), Some(b)) => Some(a.checked_add(b)?),
        _ => None,
    };
    let gross_total = match (gross_input, gross_output) {
        (Some(a), Some(b)) => Some(a.checked_add(b)?),
        _ => None,
    };
    // In V2 this field can be either the provider charge or a catalog
    // estimate, with the provenance stripped. V1 is catalog-calculated.
    // An ambiguous zero also represents missing prices, so omit it.
    let money = receipt["cost"]
        .as_f64()
        .filter(|n| n.is_finite() && *n > 0.0)
        .map(|amount| Money {
            amount,
            currency: "USD".into(),
            kind: MoneyKind::Estimated,
        });
    // OpenCode normalizes wholly missing provider usage to five zeros.
    let measured_tokens = [
        uncached_input,
        cache_read_input,
        cache_write_input,
        visible_output,
        reasoning_output,
    ]
    .into_iter()
    .flatten()
    .any(|n| n > 0);
    if !measured_tokens && money.is_none() {
        return None;
    }
    let tokens = if measured_tokens {
        TokenCounters {
            uncached_input,
            cache_read_input,
            cache_write_input,
            visible_output,
            reasoning_output,
            gross_input,
            gross_output,
            gross_total,
        }
    } else {
        TokenCounters::default()
    };
    Some(NativeSample::Transaction {
        tokens,
        requests: None,
        money,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    const THREAD: &str = "ses_native";
    const CREATED: i64 = 1_781_234_567_890;

    fn finished() -> Value {
        json!({
            "id":"evt_finished","type":"session.step.ended","created":CREATED,
            "durable":{"aggregateID":THREAD,"seq":15,"version":1},
            "data":{"sessionID":THREAD,"assistantMessageID":"msg_step","finish":"stop","cost":0.0123,
                "tokens":{"input":17,"output":31,"reasoning":5,"cache":{"read":120,"write":11}}}
        })
    }

    fn started() -> Value {
        json!({
            "id":"evt_started","type":"session.step.started","created":CREATED-100,
            "durable":{"aggregateID":THREAD,"seq":11,"version":1},
            "data":{"sessionID":THREAD,"assistantMessageID":"msg_step","credentialID":"native_slot",
                "model":{"providerID":"openai","id":"model/revision","variant":"fast"}}
        })
    }

    fn v1_finished() -> Value {
        json!({
            "type":"message.part.updated",
            "properties":{"part":{
                "id":"prt_real","type":"step-finish","sessionID":THREAD,"messageID":"msg_multi","cost":0.023,
                "tokens":{"input":17,"output":36,"reasoning":5,"total":184,"cache":{"read":120,"write":11}}
            }}
        })
    }

    #[test]
    fn v2_normalizes_disjoint_step_dimensions_and_estimate() {
        let event = finished();
        let (id, model, occurred, sample) =
            opencode_v2_step_usage(&event, THREAD, Some(&started())).unwrap();
        assert_eq!(id, "opencode:v2:evt_finished");
        assert_eq!(model.as_deref(), Some("openai/model/revision"));
        assert_eq!(occurred, Some(CREATED));
        assert_eq!(opencode_v2_step_usage(&event, THREAD, None).unwrap().0, id);
        let NativeSample::Transaction {
            tokens,
            requests,
            money,
        } = sample
        else {
            panic!()
        };
        assert_eq!(
            (tokens.gross_input, tokens.gross_output, tokens.gross_total),
            (Some(148), Some(36), Some(184))
        );
        assert_eq!(
            (tokens.visible_output, tokens.reasoning_output),
            (Some(31), Some(5))
        );
        assert_eq!(requests, None);
        assert_eq!(
            money,
            Some(Money {
                amount: 0.0123,
                currency: "USD".into(),
                kind: MoneyKind::Estimated
            })
        );
    }

    #[test]
    fn model_join_does_not_cross_session_message_or_event_order() {
        let event = finished();
        let mut prefix = started();
        prefix["data"]["assistantMessageID"] = json!("msg_unrelated");
        assert_eq!(
            opencode_v2_step_usage(&event, THREAD, Some(&prefix))
                .unwrap()
                .1,
            None
        );
        prefix = started();
        prefix["durable"]["aggregateID"] = json!("ses_elsewhere");
        assert_eq!(
            opencode_v2_step_usage(&event, THREAD, Some(&prefix))
                .unwrap()
                .1,
            None
        );
        prefix = started();
        prefix["durable"]["seq"] = json!(16);
        assert_eq!(
            opencode_v2_step_usage(&event, THREAD, Some(&prefix))
                .unwrap()
                .1,
            None
        );
    }

    #[test]
    fn v2_does_not_book_message_projections_or_internal_aggregates() {
        let mut event = finished();
        assert!(opencode_v2_step_usage(&event, "ses_elsewhere", None).is_none());
        event["type"] = json!("message.updated");
        assert!(opencode_v2_step_usage(&event, THREAD, None).is_none());
        event["type"] = json!("session.usage.recorded");
        assert!(opencode_v2_step_usage(&event, THREAD, None).is_none());
        event["type"] = json!("session.step.ended");
        event["durable"]["aggregateID"] = json!("ses_elsewhere");
        assert!(opencode_v2_step_usage(&event, THREAD, None).is_none());
        assert!(opencode_v2_step_usage(&v1_finished(), THREAD, None).is_none());
        assert!(opencode_v1_step_usage(&finished(), THREAD).is_none());
    }

    #[test]
    fn v2_background_compaction_has_one_public_receipt_not_three() {
        let mut event = finished();
        event["type"] = json!("session.compaction.ended");
        event["data"]["model"] = json!({"providerID":"openai","id":"compact-native"});
        event["data"]
            .as_object_mut()
            .unwrap()
            .remove("assistantMessageID");
        let (id, model, time, _) = opencode_v2_compaction_usage(&event, THREAD).unwrap();
        assert_eq!(
            (id.as_str(), model.as_deref(), time),
            (
                "opencode:v2:evt_finished",
                Some("openai/compact-native"),
                Some(CREATED)
            )
        );
        assert!(opencode_v2_step_usage(&event, THREAD, None).is_none());
        event["type"] = json!("session.usage.recorded");
        assert!(opencode_v2_compaction_usage(&event, THREAD).is_none());
        event["type"] = json!("session.usage.updated");
        assert!(opencode_v2_compaction_usage(&event, THREAD).is_none());
    }

    #[test]
    fn no_phantom_zero_cost_or_tokens_and_real_failure_is_sampled() {
        let mut event = finished();
        event["type"] = json!("session.step.failed");
        event["data"]["cost"] = json!(0);
        let NativeSample::Transaction { money, tokens, .. } =
            opencode_v2_step_usage(&event, THREAD, None).unwrap().3
        else {
            panic!()
        };
        assert_eq!(money, None);
        assert_eq!(tokens.gross_total, Some(184));
        event["data"]["tokens"] =
            json!({"input":0,"output":0,"reasoning":0,"cache":{"read":0,"write":0}});
        assert!(opencode_v2_step_usage(&event, THREAD, None).is_none());
        event["data"]["cost"] = json!(0.01);
        let NativeSample::Transaction { tokens, .. } =
            opencode_v2_step_usage(&event, THREAD, None).unwrap().3
        else {
            panic!()
        };
        assert_eq!(tokens, TokenCounters::default());
    }

    #[test]
    fn v1_distinct_step_parts_outlive_the_message_last_step_and_subsets_do_not_double_count() {
        let mut first = v1_finished();
        let (first_id, model, occurred, a) = opencode_v1_step_usage(&first, THREAD).unwrap();
        first["properties"]["part"]["id"] = json!("prt_second");
        let (second_id, _, _, _) = opencode_v1_step_usage(&first, THREAD).unwrap();
        assert_ne!(first_id, second_id);
        assert_eq!((model, occurred), (None, None));
        let NativeSample::Transaction { tokens, .. } = a else {
            panic!()
        };
        assert_eq!(
            (tokens.gross_input, tokens.reasoning_output),
            (Some(148), Some(5))
        );
        assert_eq!((tokens.gross_output, tokens.gross_total), (None, None));
        first["type"] = json!("message.updated");
        assert!(opencode_v1_step_usage(&first, THREAD).is_none());
    }
}
