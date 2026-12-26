//! Native Codex app-server token receipt extraction. Only transport has the
//! profile/CODEX_HOME binding and real observation continuity, not this parser.
use crate::services::usage_ledger::period_meter::TokenCounters;
use serde_json::Value;

#[derive(Debug, PartialEq)]
pub(super) struct CodexTokenFrame<'a> {
    pub(super) thread: &'a str,
    pub(super) turn: &'a str,
    pub(super) absolute: TokenCounters,
    /// Isolated inference usage: context readout, not a thread or turn total.
    pub(super) last: Option<TokenCounters>,
}

pub(super) fn parse(data: &Value) -> Option<CodexTokenFrame<'_>> {
    if data["method"].as_str()? != "thread/tokenUsage/updated" {
        return None;
    }
    let params = &data["params"];
    let info = &params["tokenUsage"];
    Some(CodexTokenFrame {
        thread: native_id(&params["threadId"])?,
        turn: native_id(&params["turnId"])?,
        absolute: breakdown(&info["total"])?,
        last: breakdown(&info["last"]),
    })
}

fn native_id(value: &Value) -> Option<&str> {
    value
        .as_str()
        .filter(|s| !s.trim().is_empty() && s.len() <= 256 && !s.chars().any(char::is_control))
}

fn breakdown(value: &Value) -> Option<TokenCounters> {
    let input = value["inputTokens"].as_u64()?;
    let output = value["outputTokens"].as_u64()?;
    let supplied = value["totalTokens"].as_u64()?;
    let cached = optional_count(value, "cachedInputTokens")?;
    let cache_write = optional_count(value, "cacheWriteInputTokens")?;
    let reasoning = optional_count(value, "reasoningOutputTokens")?;
    let mut counts = TokenCounters::codex(input, output, cached, reasoning)?;
    if counts.gross_total != Some(supplied) {
        return None; // Wrong contract or overflowing sample, don't invent totals.
    }
    if let Some(written) = cache_write {
        if written > input {
            return None;
        }
        counts.cache_write_input = Some(written);
        counts.uncached_input = match cached {
            Some(read) => Some(input.checked_sub(read.checked_add(written)?)?),
            None => None,
        };
    } else {
        // Older schema cannot tell us the cache-write subset; the verified
        // gross and read numbers are still useful. Don't claim disjoint normal input.
        counts.uncached_input = None;
    }
    Some(counts)
}

fn optional_count(value: &Value, name: &str) -> Option<Option<u64>> {
    value
        .get(name)
        .map_or(Some(None), |node| node.as_u64().map(Some))
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn fixture() -> Value {
        json!({"method":"thread/tokenUsage/updated","params":{"threadId":"native-thread","turnId":"native-turn","tokenUsage":{
            "modelContextWindow":10000,
            "last":{"inputTokens":100,"outputTokens":50,"cachedInputTokens":30,"cacheWriteInputTokens":10,"reasoningOutputTokens":20,"totalTokens":150},
            "total":{"inputTokens":800,"outputTokens":300,"cachedInputTokens":95,"cacheWriteInputTokens":40,"reasoningOutputTokens":100,"totalTokens":1100}
        }}})
    }

    #[test]
    fn separates_total_last_and_model_context() {
        let f = fixture();
        let usage = parse(&f).unwrap();
        assert_eq!((usage.thread, usage.turn), ("native-thread", "native-turn"));
        assert_eq!(usage.absolute.gross_total, Some(1100));
        assert_eq!(usage.absolute.uncached_input, Some(665));
        assert_eq!(usage.absolute.visible_output, Some(200));
        assert_eq!(usage.absolute.cache_write_input, Some(40));
        let last = usage.last.unwrap();
        assert_eq!(last.gross_total, Some(150));
        assert_eq!(last.uncached_input, Some(60));
    }

    #[test]
    fn refuses_partial_totals_excess_subsets_and_missing_native_turn() {
        let mut f = fixture();
        f["params"]["tokenUsage"]["total"]["cacheWriteInputTokens"] = json!(760);
        assert!(parse(&f).is_none());
        f = fixture();
        f["params"]["tokenUsage"]["total"]["totalTokens"] = json!(909);
        assert!(parse(&f).is_none());
        f = fixture();
        f["params"]["turnId"] = json!("");
        assert!(parse(&f).is_none());
        f = fixture();
        f["params"]["tokenUsage"]["total"]
            .as_object_mut()
            .unwrap()
            .remove("cacheWriteInputTokens");
        let edge = parse(&f).unwrap();
        assert_eq!(edge.absolute.gross_total, Some(1100));
        assert_eq!(edge.absolute.cache_read_input, Some(95));
        assert_eq!(edge.absolute.cache_write_input, None);
        assert_eq!(edge.absolute.uncached_input, None);
    }
}
