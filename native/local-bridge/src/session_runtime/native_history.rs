//! Shared native history read boundaries: provider adapters keep their own
//! wire method and timestamp units, while pagination and time evidence are
//! projected consistently without another history store.
use super::{driver::DriverError, types::{SessionSnapshot, SessionSummary}};
use serde_json::Value;
use std::collections::HashSet;

#[derive(Default)]
pub(crate) struct NativeCursor { seen: HashSet<String> }

impl NativeCursor {
    pub(crate) fn next(&mut self, value: &Value) -> Result<Option<String>, DriverError> {
        let cursor = decode_cursor(value)?;
        if cursor.as_ref().is_some_and(|value| !self.seen.insert(value.clone())) {
            return Err(DriverError::internal("Native history returned a repeated cursor"));
        }
        Ok(cursor)
    }
}

pub(crate) fn decode_cursor(value: &Value) -> Result<Option<String>, DriverError> {
    match value {
        Value::Null => Ok(None),
        Value::String(value) if value.is_empty() => Ok(None),
        // Cursors are opaque strings, never parsed as an integer or JSON.
        Value::String(value) => Ok(Some(value.clone())),
        _ => Err(DriverError::internal("Native history returned an invalid cursor")),
    }
}

pub(crate) fn millis(value: &Value) -> Option<i64> {
    value.as_i64().filter(|value| *value > 0)
}

pub(crate) fn seconds(value: &Value) -> Option<i64> {
    millis(value)?.checked_mul(1000)
}

pub(crate) fn iso8601(value: &Value) -> Option<i64> {
    let timestamp = chrono::DateTime::parse_from_rfc3339(value.as_str()?).ok()?.timestamp_millis();
    (timestamp > 0).then_some(timestamp)
}

pub(crate) fn protobuf(value: &Value) -> Option<i64> {
    if let Some(time) = iso8601(value) { return Some(time); }
    let numeric = |value: &Value| value.as_i64().or_else(|| value.as_str()?.parse().ok());
    let secs = numeric(&value["seconds"])?;
    let nanos = numeric(&value["nanos"]).unwrap_or(0);
    if !(0..1_000_000_000).contains(&nanos) { return None; }
    secs.checked_mul(1000)?.checked_add(nanos / 1_000_000).filter(|ms| *ms > 0)
}

pub(super) fn summary_times(summary: &SessionSummary) -> (i64, i64) {
    let updated = millis(&summary.native_ext["updatedAtMs"]).unwrap_or(summary.updated_at_ms);
    let created = millis(&summary.native_ext["createdAtMs"]).unwrap_or(updated);
    (created, updated)
}

pub(super) fn snapshot_times(snapshot: &SessionSnapshot) -> (i64, i64) {
    // Snapshot.updated_at_ms is the publication/receipt clock. Metadata reads
    // cannot make a conversation newer. Prefer actual native business time;
    // timestamped user/assistant rows are the fallback and live activity proof.
    let times = snapshot.messages.iter()
        .filter(|m| matches!(m.role.as_str(), "user" | "assistant"))
        .map(|m| m.updated_at_ms).filter(|value| *value > 0);
    let created = millis(&snapshot.native_ext["createdAtMs"])
        .or_else(|| times.clone().min()).unwrap_or(0);
    let updated = millis(&snapshot.native_ext["updatedAtMs"]).into_iter()
        .chain(times).max().unwrap_or(created);
    (created, updated)
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    #[test]
    fn reread_clock_is_not_conversation_activity() {
        use super::super::types::{SessionKey,ProviderId};
        for provider in [ProviderId::Codex,ProviderId::Claude,ProviderId::Opencode,ProviderId::Agy,ProviderId::Dsh,ProviderId::Acp] {
            let mut snapshot=SessionSnapshot::empty(SessionKey::validated("default",provider,"thread").unwrap());
            snapshot.native_ext=json!({"createdAtMs":100,"updatedAtMs":200});
            snapshot.updated_at_ms=90000;
            assert_eq!(snapshot_times(&snapshot),(100,200));
            snapshot.messages=serde_json::from_value(json!([{"id":"m","role":"user","text":"live","updatedAtMs":300}])).unwrap();
            assert_eq!(snapshot_times(&snapshot),(100,300));
        }
    }
    #[test]
    fn cursor_and_provider_time_units_are_explicit() {
        let mut pages=NativeCursor::default();
        assert_eq!(pages.next(&json!("opaque")).unwrap().as_deref(),Some("opaque"));
        assert!(pages.next(&json!("opaque")).is_err());
        assert!(pages.next(&json!({"cursor":1})).is_err());
        assert!(pages.next(&Value::Null).unwrap().is_none());
        assert_eq!(seconds(&json!(1700000000)),Some(1700000000000));
        assert_eq!(millis(&json!(1700000000000i64)),Some(1700000000000));
        assert_eq!(iso8601(&json!("2023-11-14T22:13:20Z")),Some(1700000000000));
        assert_eq!(protobuf(&json!({"seconds":"1700000000","nanos":123000000})),Some(1700000000123));
    }
}
