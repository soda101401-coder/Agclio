//! Common safe queue rows from the owning adapter's actually observed native data.
#[cfg(test)]
use serde_json::Value;
use super::types::{ProviderId, RunPhase, SessionQueueEntry, SessionSnapshot};
use std::collections::HashSet;
fn row(id:&str,text:&str,count:u64,send:bool,delete:bool,interrupts:bool,delivery:&str)->Option<SessionQueueEntry>{
    if id.is_empty(){return None}
    Some(SessionQueueEntry {id:id.to_owned(),text:text.to_owned(),attachment_count:count.min(i32::MAX as u64) as u32,
        can_send_now:send,can_delete:delete,interrupts_current_turn:interrupts,delivery:delivery.to_owned()})
}
pub(super) fn project(snapshot:&SessionSnapshot)->(Vec<SessionQueueEntry>,bool){
    let ext=&snapshot.native_ext;
    let mut rows=Vec::new();let mut complete=false;
    match snapshot.key.provider{
        ProviderId::Codex=>{
            if let Some(data)=ext["codexQueue"].as_array(){complete=ext["codexQueueComplete"].as_bool().unwrap_or(true);
                let can_send_now=snapshot.run_state.phase==RunPhase::Idle
                    ||(matches!(snapshot.run_state.phase,RunPhase::Running|RunPhase::WaitingApproval)
                        &&snapshot.run_state.active_turn_id.as_deref().is_some_and(|id|!id.is_empty()));
                for item in data {if let Some(id)=item["id"].as_str(){rows.extend(row(id,item["text"].as_str().unwrap_or(""),item["attachmentCount"].as_u64().unwrap_or(0),can_send_now,true,false,"AFTER_TURN"));}}
            }
        },
        ProviderId::Claude=>{
            if let Some(data)=ext["queuedMessages"].as_object(){complete=true;
                let mut entries:Vec<_>=data.iter().collect();entries.sort_by(|a,b|a.1["updatedAtMs"].as_i64().unwrap_or(0).cmp(&b.1["updatedAtMs"].as_i64().unwrap_or(0)).then_with(||a.0.cmp(b.0)));
                for (id,item) in entries {if item["state"]!="queued"{continue;}let text=item["text"].as_str().map(str::to_owned).unwrap_or_else(||[item["command"].as_str(),item["args"].as_str()].into_iter().flatten().collect::<Vec<_>>().join(" "));
                    rows.extend(row(id,&text,item["attachmentCount"].as_u64().unwrap_or(0),true,true,true,"AFTER_TURN"));}
            }
        },
        ProviderId::Dsh=>{
            if let Some(data)=ext["dshQueue"].as_array(){complete=true;
                for item in data {if let Some(id)=item["id"].as_str(){let is_queued=item["placement"]=="queued";if !is_queued&&item["placement"]!="steering"{continue}rows.extend(row(id,item["text"].as_str().unwrap_or(""),item["attachmentCount"].as_u64().unwrap_or(0),is_queued,true,false,if is_queued{"AFTER_TURN"}else{"NEXT_MODEL_CALL"}));}}
            }
        },
        ProviderId::Opencode=>{
            if let Some(data)=ext["inbox"].as_object(){complete=true;
                for (id,item) in data{if item["id"].as_str()!=Some(id.as_str()){continue}let queued=item["delivery"]=="queue";
                    rows.extend(row(id,item["text"].as_str().unwrap_or(""),item["attachmentCount"].as_u64().unwrap_or(0),queued,true,false,if queued{"AFTER_TURN"}else{"NEXT_MODEL_CALL"}));}
            }
        },
        ProviderId::Agy=>{
            if ext["agyQueueObservedEpoch"].as_u64()==Some(snapshot.bridge_epoch) {
                if let Some(data)=ext["agyQueuedSlots"].as_array(){
                    complete=ext["agyQueueComplete"]==true;
                    for item in data{if let Some(id)=item["id"].as_str(){let attempted=ext["agyQueueAttempts"].get(id).is_some();
                        rows.extend(row(id,item["text"].as_str().unwrap_or(""),item["attachmentCount"].as_u64().unwrap_or(0),item["canSendNow"]==true&&!attempted,item["canDelete"]==true,false,if attempted{"SYNC_PENDING"}else if item["delivery"]=="MESSAGE_DELIVERY_STRATEGY_NEXT_INVOCATION"{"NEXT_MODEL_CALL"}else{"AFTER_TURN"}));}}
                }
            }
        },
        ProviderId::Acp=>{}
    }
    let mut seen=HashSet::new();rows.retain(|r|seen.insert(r.id.clone()));
    (rows,complete)
}
#[cfg(test)] mod tests{use super::*;use crate::session_runtime::types::SessionKey;use serde_json::json;
 #[test]
 fn codex_invalidation_keeps_last_native_count_until_complete_list() {
     use crate::session_runtime::store::SessionStore;
     use crate::session_runtime::types::SessionDelta;
     let store = SessionStore::new();
     let key = SessionKey::validated("work", ProviderId::Codex, "s").unwrap();
     let rows = json!([{"id":"q1","text":"queued","attachmentCount":0}]);
     store.apply_delta(&key, SessionDelta::NativeExtPatched { patch: json!({
         "codexQueue":rows, "codexQueueComplete":true
     }) });
     assert_eq!(store.snapshot(&key).unwrap().canonical_meta.queued_count, 1);
     store.apply_delta(&key, SessionDelta::NativeExtPatched { patch: json!({
         "codexQueueToken":2, "codexQueueComplete":false
     }) });
     let observed = store.snapshot(&key).unwrap();
     assert_eq!(observed.canonical_meta.queued_count, 1);
     assert_eq!(observed.canonical_meta.queued_items[0].id, "q1");
     assert!(!observed.canonical_meta.queue_details_complete);
     assert!(store.any_active_work());
     store.apply_delta(&key, SessionDelta::NativeExtPatched { patch: json!({
         "codexQueue":[], "codexQueueComplete":true
     }) });
     let cleared = store.snapshot(&key).unwrap();
     assert_eq!(cleared.canonical_meta.queued_count, 0);
     assert!(cleared.canonical_meta.queue_details_complete);
     assert!(!store.any_active_work());
 }
 #[test]fn native_queue_shapes_and_delivery_are_exact(){
  let make=|p:ProviderId,ext:Value|{let mut s=SessionSnapshot::empty(SessionKey::validated("work",p,"s").unwrap());s.bridge_epoch=7;s.native_ext=ext;s};
  let c=make(ProviderId::Claude,json!({"queuedMessages":{"x":{"state":"queued","text":"A","attachmentCount":1},"y":{"state":"finished","text":"B"}}}));let (q,complete)=project(&c);assert!(complete&&q.len()==1&&q[0].interrupts_current_turn);
  let d=make(ProviderId::Dsh,json!({"dshQueue":[{"id":"s","placement":"steering","text":"B"}]}));let(q,_)=project(&d);assert!(!q[0].can_send_now&&q[0].delivery=="NEXT_MODEL_CALL");
  let agy=make(ProviderId::Agy,json!({"agyQueueObservedEpoch":6,"agyQueuedSlots":[{"id":"old","text":"stale"}]}));assert!(project(&agy).0.is_empty());
  let agy=make(ProviderId::Agy,json!({"agyQueueObservedEpoch":7,"agyQueueComplete":true,"agyQueuedSlots":[{"id":"ok","text":"real","canSendNow":true,"canDelete":true}],"agyQueueAttempts":{"ok":true}}));let(q,c)=project(&agy);assert!(c&&!q[0].can_send_now&&q[0].delivery=="SYNC_PENDING");
  let oc=make(ProviderId::Opencode,json!({"inbox":{"i":{"id":"i","text":"C","delivery":"queue"}}}));assert_eq!(project(&oc).0[0].id,"i");
  let acp=make(ProviderId::Acp,json!({"queuedMessages":["not native"]}));assert_eq!(project(&acp),(Vec::new(),false));
  let mut cx_run=make(ProviderId::Codex,json!({"codexQueue":[{"id":"q1","text":"hi","attachmentCount":0}],"codexQueueComplete":true}));
  cx_run.run_state.phase=RunPhase::Running;cx_run.run_state.active_turn_id=Some("t1".into());
  assert!(project(&cx_run).0[0].can_send_now);
  cx_run.run_state.phase=RunPhase::WaitingApproval;
  assert!(project(&cx_run).0[0].can_send_now);
  cx_run.run_state.active_turn_id=None;
  assert!(!project(&cx_run).0[0].can_send_now);
 }
}
