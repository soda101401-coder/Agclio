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

/// Preserve the raw title; providers own any later cleaning or seed truncation.
pub(super) fn summary_title_source<'a>(snapshot: &'a SessionSnapshot, fallback: &'a str) -> &'a str {
    snapshot.canonical_meta.title.as_deref().filter(|s| !s.trim().is_empty())
        .or_else(|| snapshot.messages.iter().find(|m| m.role == "user" && !m.text.trim().is_empty()).map(|m| m.text.as_str()))
        .unwrap_or(fallback)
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

/// One history projection for the UI, irrespective of native online/cold
/// driver. Never claim deletion from a successful but narrower native query.
/// Keep live controls and true cwd from native receipts; only catalog metadata
/// is overlaid. A durable-only entry cannot truthfully claim a live process.
pub(super) fn project_catalog(
    profile:&str,
    snapshot:&crate::services::conversation_catalog::ConversationCatalogSnapshot,
    summaries:Vec<SessionSummary>,
    succeeded:&HashSet<super::types::ProviderId>,
)->Vec<SessionSummary>{
    use super::types::{RunPhase,SessionCanonicalMeta,SessionKey};
    use crate::services::conversation_catalog::ConversationCatalogRow;
    use serde_json::json;
    let mut native:std::collections::HashMap<_,_>=summaries.into_iter()
        .filter(|summary|summary.key.profile==profile&&!snapshot.is_deleted(summary.key.provider,&summary.key.conversation_id))
        .map(|summary|(summary.key.clone(),summary)).collect();
    let mut output=Vec::new();
    fn apply(summary:&mut SessionSummary,row:&ConversationCatalogRow){
        summary.title=row.title.clone();
        summary.updated_at_ms=row.updated_at_ms;
        summary.canonical_meta.archived=row.archived;
        if !summary.native_ext.is_object(){summary.native_ext=json!({});}
        let ext=&mut summary.native_ext;
        ext["createdAtMs"]=json!(row.created_at_ms);
        ext["updatedAtMs"]=json!(row.updated_at_ms);
        ext["archived"]=json!(row.archived);
        ext["pinned"]=json!(row.pinned);
        ext["preview"]=json!(row.preview);
        ext["workspaceUri"]=json!(row.workspace_uri);
        if !row.organization_project_refs.is_empty() {
            ext["organizationProjectRefs"] = json!(row.organization_project_refs);
        }
        ext["hideFromConversationList"]=json!(row.hide_from_conversation_list);
        if row.acp_provider.is_some(){ext["acpProvider"]=json!(row.acp_provider);}
        if row.parent_conversation_id.is_some(){ext["parentConversationId"]=json!(row.parent_conversation_id);}
        if row.subagent_role.is_some(){ext["subagentRole"]=json!(row.subagent_role);}
    }
    for row in &snapshot.rows {
        let Some(provider)=row.provider else{continue;};
        if !succeeded.contains(&provider)|| row.local_optimistic || snapshot.is_deleted(provider,&row.id){continue;}
        let Ok(key)=SessionKey::validated(profile,provider,&row.id)else{continue;};
        let mut summary=native.remove(&key).unwrap_or_else(||SessionSummary{
            key,title:row.title.clone(),cwd:None,updated_at_ms:row.updated_at_ms,
            phase:RunPhase::Idle,pending_approval_count:0,canonical_meta:SessionCanonicalMeta::default(),
            native_ext:json!({"historySource":"appCatalogProjection"}),
        });
        apply(&mut summary,row);
        output.push(summary);
    }
    // The catalog has a bounded projection; do not truncate a complete native
    // page set just because some of its rows have not yet materialized.
    output.extend(native.into_values());
    output
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    #[test]
    fn history_title_source_preserves_native_whitespace_and_first_nonblank_user() {
        use super::super::types::{ProviderId, SessionKey};
        let mut snapshot=SessionSnapshot::empty(SessionKey::validated("default",ProviderId::Codex,"title").unwrap());
        assert_eq!(summary_title_source(&snapshot,"Codex"),"Codex");
        snapshot.messages=serde_json::from_value(json!([
            {"id":"a","role":"assistant","text":"ignored"},
            {"id":"empty","role":"user","text":" \t"},
            {"id":"first","role":"user","text":"  First user  "},
            {"id":"later","role":"user","text":"Later"}
        ])).unwrap();
        snapshot.canonical_meta.title=Some(" \n".into());
        assert_eq!(summary_title_source(&snapshot,"Antigravity"),"  First user  ");
        snapshot.canonical_meta.title=Some("  Native title  ".into());
        assert_eq!(summary_title_source(&snapshot,"Codex"),"  Native title  ");
    }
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
