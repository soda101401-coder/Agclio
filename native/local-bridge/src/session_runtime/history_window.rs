//! Transport-only paging of settled transcript history. The store, driver and
//! command consumers retain the authoritative complete snapshot.
use super::types::{RunPhase, SessionKey, SessionMessage, SessionSnapshot};
use serde::{Deserialize, Serialize};

const PAGE_ROWS: usize = 100;
const PAGE_BYTES: usize = 512 * 1024;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HistoryWindow {
    pub before_count: usize,
    pub first_message_id: String,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HistoryPage {
    pub key: SessionKey,
    pub bridge_epoch: u64,
    pub revision: u64,
    pub before_message_id: String,
    pub before_count: usize,
    pub messages: Vec<SessionMessage>,
}

fn terminal(status: &str) -> bool {
    ["success", "failed", "completed", "error", "cancelled", "canceled", "rejected", "denied", "skipped", "interrupted", "aborted"]
        .iter().any(|value| status.eq_ignore_ascii_case(value))
}

fn safely_settled(snapshot: &SessionSnapshot) -> bool {
    let mut ids=std::collections::HashSet::new();
    snapshot.history_window.is_none()
        && snapshot.bridge_epoch != 0 && snapshot.revision != 0
        && matches!(snapshot.run_state.phase, RunPhase::Idle | RunPhase::Error)
        && snapshot.run_state.active_turn_id.is_none()
        && snapshot.pending_approvals.is_empty()
        && !snapshot.canonical_meta.compacting && !snapshot.canonical_meta.plan_mode
        && snapshot.native_ext["compacting"] != true
        && snapshot.native_ext["fullyIdle"] != false
        && snapshot.native_ext["historyProjectionUnconfirmed"] != true
        && snapshot.native_ext["cloud"] != true && snapshot.native_ext["cloudProjectId"].is_null()
        && !snapshot.native_ext["interactionRequests"].as_array().is_some_and(|rows| !rows.is_empty())
        && !snapshot.native_ext["interactionRequests"].as_object().is_some_and(|rows| !rows.is_empty())
        && !matches!(snapshot.native_ext["compaction"]["status"].as_str(),Some("started"|"in_progress"|"running"|"compacting"))
        && snapshot.canonical_meta.queued_count == 0
        && snapshot.canonical_meta.queued_items.is_empty()
        && snapshot.subagents.iter().all(|child| terminal(&child.status) && !child.can_cancel)
        && snapshot.messages.iter().all(|row| !row.id.is_empty() && ids.insert(row.id.as_str()) &&
            !row.streaming && row.tool_calls.iter().all(|tool| terminal(&tool.status)))
}

// Consume only the newest budgeted rows. Always allow one large record and
// never trim a record. The required newest-turn prefix is included whole.
struct CountBytes(usize);
impl std::io::Write for CountBytes {
    fn write(&mut self, bytes:&[u8])->std::io::Result<usize> {
        self.0=self.0.saturating_add(bytes.len()); Ok(bytes.len())
    }
    fn flush(&mut self)->std::io::Result<()> {Ok(())}
}

fn start_index(rows: &[SessionMessage], end: usize, mandatory: usize) -> usize {
    let mut start = end;
    let mut bytes = 0usize;
    while start > 0 {
        let mut count = CountBytes(0);
        let size = serde_json::to_writer(&mut count, &rows[start - 1]).map_or(usize::MAX, |_| count.0.saturating_add(1));
        if start <= mandatory && start < end && (end - start >= PAGE_ROWS || bytes.saturating_add(size) > PAGE_BYTES) {
            break;
        }
        bytes = bytes.saturating_add(size);
        start -= 1;
    }
    start
}

pub(super) fn bounded(mut snapshot: SessionSnapshot) -> SessionSnapshot {
    if snapshot.messages.len() < 2 || !safely_settled(&snapshot) { return snapshot; }
    // Last user and assistant (including all tool rows between/after them) are
    // never elided. No window when the provider lacks recognizable user rows.
    let Some(last_user) = snapshot.messages.iter().rposition(|row| row.role == "user") else {return snapshot};
    let last_assistant = snapshot.messages.iter().rposition(|row| row.role == "assistant").unwrap_or(last_user);
    let mandatory = last_user.min(last_assistant);
    let candidate = start_index(&snapshot.messages, snapshot.messages.len(), mandatory);
    let start = snapshot.messages[..=mandatory].iter().enumerate().skip(candidate)
        .find_map(|(index,row)|(row.role=="user").then_some(index))
        .or_else(||snapshot.messages[..candidate].iter().rposition(|row|row.role=="user")).unwrap_or(0);
    // The omitted prefix must contain an earlier user. This is also used by
    // the interactive client to distinguish the first-ever user from the first visible.
    if start == 0 || !snapshot.messages[..start].iter().any(|row| row.role == "user") { return snapshot; }
    let first_message_id = snapshot.messages[start].id.clone();
    snapshot.messages.drain(..start);
    snapshot.history_window = Some(HistoryWindow{before_count:start,first_message_id});
    snapshot
}

pub(super) fn older(snapshot: &SessionSnapshot, epoch:u64,revision:u64,before_id:&str,before_count:usize) -> Option<HistoryPage> {
    if snapshot.bridge_epoch != epoch || snapshot.revision != revision || !safely_settled(snapshot)
        || before_count == 0 || snapshot.messages.get(before_count)?.id != before_id {return None}
    let start = start_index(&snapshot.messages, before_count, before_count);
    Some(HistoryPage {
        key:snapshot.key.clone(), bridge_epoch:epoch, revision,
        before_message_id:before_id.to_owned(), before_count:start, messages:snapshot.messages[start..before_count].to_vec()
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::session_runtime::types::ProviderId;
    use serde_json::json;
    fn fixture() -> SessionSnapshot {
        let mut snapshot=SessionSnapshot::empty(SessionKey::validated("work",ProviderId::Codex,"thread").unwrap());
        snapshot.bridge_epoch=3;snapshot.revision=8;
        for i in 0..240 {
            let row=serde_json::from_value(json!({"id":format!("m{i}"),"role":if i%2==0{"user"}else{"assistant"},"text":"测试".repeat(3000)})).unwrap();
            snapshot.messages.push(row);
        }
        snapshot
    }
    #[test]
    fn bounded_view_and_pages_recover_exact_full_history() {
        let snapshot=fixture();
        let original=serde_json::to_vec(&snapshot).unwrap().len();
        let view=bounded(snapshot.clone());
        let first=serde_json::to_vec(&view).unwrap().len();
        assert!(first < original/3,"original={original},window={first}");
        assert_eq!(view.messages.last().unwrap().id,"m239");
        assert!(view.messages.iter().any(|m|m.id=="m238"));
        let cursor=view.history_window.unwrap();
        let mut rows=view.messages;
        let (mut count,mut id)=(cursor.before_count,cursor.first_message_id);
        assert!(older(&snapshot,4,8,&id,count).is_none());
        assert!(older(&snapshot,3,9,&id,count).is_none());
        assert!(older(&snapshot,3,8,"stale",count).is_none());
        while count>0 {
            let page=older(&snapshot,3,8,&id,count).unwrap();
            assert!(page.before_count<count);
            id=page.messages[0].id.clone();count=page.before_count;
            let mut prefix=page.messages;prefix.extend(rows);rows=prefix;
        }
        assert_eq!(rows,snapshot.messages);
        println!("original={original} bytes; initial window={first} bytes");
    }
    #[test]
    fn live_state_and_oversized_single_record_preserve_real_content() {
        let mut full=fixture();
        full.messages[0].text="x".repeat(PAGE_BYTES+10);
        let old=older(&full,3,8,"m1",1).unwrap();
        assert_eq!(old.messages,[full.messages[0].clone()]);
        assert_eq!(old.before_count,0);
        full.messages[0].streaming=true;
        assert_eq!(bounded(full.clone()),full);
        full.messages[0].streaming=false;
        full.run_state.phase=RunPhase::Running;
        assert_eq!(bounded(full.clone()),full);
        full.run_state.phase=RunPhase::Idle;
        full.native_ext=json!({"fullyIdle":false});
        assert_eq!(bounded(full.clone()),full);
        full.native_ext=json!({"historyProjectionUnconfirmed":true});
        assert_eq!(bounded(full.clone()),full);
    }
}
