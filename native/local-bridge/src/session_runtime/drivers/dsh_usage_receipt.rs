use serde_json::Value;

// DeepSeek Harness durable SessionEvent (not assistant-stream, a turn count,
// nor the whole-session tokenUsage projection). The caller admits live mux
// events only, never a reset/replay/fork prefix; seq is immutable in that log.
// Keep this unhooked until the background owner can enforce that admission.
pub(super) fn dsh_measured_usage(
    event: &Value,
    live: bool,
) -> Option<(
    String,
    Option<String>,
    Option<i64>,
    crate::services::usage_ledger::period_meter::NativeSample,
)> {
    use crate::services::usage_ledger::period_meter::{NativeSample, TokenCounters};

    const MAX_SAFE: u64 = (1_u64 << 53) - 1;
    let u53 = |value: &Value| value.as_u64().filter(|n| *n <= MAX_SAFE);
    if !live {
        return None;
    }
    let kind = event["type"].as_str()?;
    if !matches!(kind, "assistant/message" | "assistant/attempt") {
        return None;
    }
    let seq = u53(&event["seq"])?;
    let time = u53(&event["time"]).filter(|time| *time > 0)? as i64;
    let data = &event["data"];
    u53(&data["turn"])?;
    u53(&data["step"])?;
    let stream = data["stream"].as_array();
    // A no-finish attempt can be provisional: upstream's token meter allows
    // a later settlement in the same attempt slot to replace it.
    if kind == "assistant/attempt"
        && !stream
            .and_then(|items| items.last())
            .is_some_and(|record| record["type"] == "chunk" && record["chunk"]["type"] == "finish")
    {
        return None;
    }
    let usage = if kind == "assistant/message" && data.get("usage").is_some() {
        data["usage"].as_object()?
    } else {
        let record = stream?
            .iter()
            .rev()
            .find(|record| record["type"] == "chunk" && record["chunk"]["type"] == "usage")?;
        record["chunk"]["usage"].as_object()?
    };
    let field = |name| match usage.get(name) {
        None => Some(None),
        Some(value) => u53(value).map(Some),
    };
    let input = field("inputTokens")??;
    let output = field("outputTokens")??;
    let read = field("cacheReadTokens")?;
    let write = field("cacheWriteTokens")?;
    let thought = field("reasoningTokens")?;
    let total = field("totalTokens")?;
    let minimum_input = input
        .checked_add(read.unwrap_or(0))?
        .checked_add(write.unwrap_or(0))?;
    let full_input = read.zip(write).map(|_| minimum_input);
    let gross_input = match total {
        Some(total) => {
            let reported_input = total.checked_sub(output)?;
            if reported_input < minimum_input || full_input.is_some_and(|n| n != reported_input) {
                return None;
            }
            Some(reported_input)
        }
        None => full_input,
    };
    let visible_output = match thought {
        Some(n) => Some(output.checked_sub(n)?),
        None => None,
    };
    let gross_total = match total {
        Some(n) => Some(n),
        None => gross_input.map(|n| n + output).filter(|n| *n <= MAX_SAFE),
    };
    let tokens = TokenCounters {
        uncached_input: Some(input),
        cache_read_input: read,
        cache_write_input: write,
        visible_output,
        reasoning_output: thought,
        gross_input,
        gross_output: Some(output),
        gross_total,
    };
    // The message source records the harness request route, not necessarily
    // the model that served a routed response. The event carries no money/unit.
    Some((
        format!("dsh:seq:{seq}"),
        None,
        Some(time),
        NativeSample::Transaction {
            tokens,
            requests: Some(1),
            money: None,
        },
    ))
}

#[cfg(test)]
mod measured_usage_tests {
    use super::*;
    use crate::services::usage_ledger::period_meter::NativeSample;
    use serde_json::json;

    #[test]
    fn native_message_wins_over_embedded_provisional_usage_and_ignores_replay() {
        let message = json!({"type":"assistant/message","seq":8,"time":1788000000000_i64,
            "data":{"turn":2,"step":1,"message":{"source":{"model":"requested-alias"}},
            "usage":{"inputTokens":9,"outputTokens":7,"cacheReadTokens":11,"cacheWriteTokens":0,
                "reasoningTokens":5,"totalTokens":27},
            "stream":[{"type":"chunk","chunk":{"type":"usage","usage":{"inputTokens":200,"outputTokens":50}}}]}});
        let (id, model, at, sample) = dsh_measured_usage(&message, true).unwrap();
        assert_eq!(id, "dsh:seq:8");
        assert!(model.is_none());
        assert_eq!(at, Some(1788000000000));
        let NativeSample::Transaction {
            tokens,
            requests,
            money,
        } = sample
        else {
            panic!()
        };
        assert_eq!(
            (
                tokens.gross_input,
                tokens.visible_output,
                tokens.gross_total
            ),
            (Some(20), Some(2), Some(27))
        );
        assert_eq!((requests, money), (Some(1), None));
        for event in [
            json!({"type":"snapshot","records":[message.clone()]}),
            json!({"type":"assistant-stream","chunk":{"type":"usage"}}),
        ] {
            assert!(dsh_measured_usage(&event, true).is_none());
        }
        assert!(dsh_measured_usage(&message, false).is_none());
    }

    #[test]
    fn finished_retry_attempt_is_a_separate_seq_and_missing_partitions_stay_unknown() {
        let mut attempt = json!({"type":"assistant/attempt","seq":9,"time":1788000000001_i64,
            "data":{"turn":2,"step":1,"stream":[
                {"type":"chunk","chunk":{"type":"usage","usage":{"inputTokens":23,"outputTokens":2}}},
                {"type":"chunk","chunk":{"type":"finish","reason":{"kind":"error"}}}]}});
        let (key, _, _, sample) = dsh_measured_usage(&attempt, true).unwrap();
        assert_eq!(key, "dsh:seq:9");
        let NativeSample::Transaction {
            tokens, requests, ..
        } = sample
        else {
            panic!()
        };
        assert_eq!(requests, Some(1));
        assert_eq!(
            (tokens.uncached_input, tokens.gross_output),
            (Some(23), Some(2))
        );
        assert!(tokens.gross_input.is_none() && tokens.visible_output.is_none());
        attempt["data"]["stream"].as_array_mut().unwrap().pop();
        assert!(dsh_measured_usage(&attempt, true).is_none());
    }
}
