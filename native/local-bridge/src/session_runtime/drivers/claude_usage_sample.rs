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
