//! Native Codex queue list projection. `thread/queue/changed` is only an invalidation.
use super::*;
use std::sync::atomic::{AtomicU64,Ordering};
static NEXT_OBSERVATION:AtomicU64=AtomicU64::new(1);
fn owns(s:&SessionSnapshot,runtime:Option<&str>,generation:u64)->bool{
    runtime.is_none_or(|r|s.native_ext["codexOwner"]["runtimeId"].as_str()==Some(r)&&s.native_ext["codexOwner"]["generation"].as_u64()==Some(generation))
}
fn normalized(item:&Value)->Option<Value>{
    let id=item["id"].as_str().filter(|id|!id.is_empty())?;
    let input=item["input"].as_array()?;
    let text=input.iter().filter(|p|p["type"]=="text").filter_map(|p|p["text"].as_str()).collect::<Vec<_>>().join("\n");
    let attachment_count=input.iter().filter(|p|matches!(p["type"].as_str(),Some("image"|"localImage"|"localAudio"|"file"|"audio"))).count();
    Some(json!({"id":id,"text":text,"attachmentCount":attachment_count}))
}
async fn read(native:&Codex,key:&SessionKey)->Result<Vec<Value>,DriverError>{
    let mut all=Vec::new();let mut cursors=HashSet::new();let mut ids=HashSet::new();let mut cursor=None::<String>;
    loop {
        let mut params=json!({"threadId":key.conversation_id,"limit":100});if let Some(c)=cursor.as_ref(){params["cursor"]=json!(c);}
        let reply=native.dispatch("thread/queue/list".into(),params,Duration::from_secs(10)).await;
        let body=extract_rpc_result(&reply)?;
        let rows=body["data"].as_array().ok_or_else(||DriverError::internal("Invalid native Codex queue page"))?;
        for item in rows {let row=normalized(item).ok_or_else(||DriverError::internal("Invalid queued Codex input"))?;
            if !ids.insert(row["id"].as_str().unwrap_or_default().to_owned())||all.len()>=4096{return Err(DriverError::unavailable("Incomplete native Codex queue"));}all.push(row);}
        cursor=body["nextCursor"].as_str().filter(|c|!c.is_empty()).map(str::to_owned);
        if let Some(c)=cursor.as_ref(){if !cursors.insert(c.clone()){return Err(DriverError::internal("Repeated Codex queue cursor"));}}else{return Ok(all);}
    }
}
pub(super) fn schedule(native:Codex,store:SessionStore,key:SessionKey,runtime:Option<String>,running:Arc<Mutex<HashSet<(SessionKey,u64)>>>) {
    let generation=native.generation();let token=NEXT_OBSERVATION.fetch_add(1,Ordering::Relaxed);
    // A queue-changed notification carries no entries or count. Keep the last
    // native list until its replacement arrives: invalidation is not an empty
    // queue receipt, and must not falsely report that background work is done.
    if store.apply_delta_if(&key,SessionDelta::NativeExtPatched{patch:json!({"codexQueueToken":token,"codexQueueComplete":false})},|s|s.is_some_and(|s|owns(s,runtime.as_deref(),generation))).is_none(){return;}
    if !running.lock().unwrap().insert((key.clone(),generation)){return;}
    tokio::spawn(async move{
        loop {
            let Some(marker)=store.inspect_snapshot(&key,|s|owns(s,runtime.as_deref(),generation).then(||s.native_ext["codexQueueToken"].as_u64()).flatten()).flatten()else{running.lock().unwrap().remove(&(key.clone(),generation));break;};
            let rows=read(&native,&key).await.ok();
            if let Some(rows)=rows {let _=store.apply_delta_if(&key,SessionDelta::NativeExtPatched{patch:json!({"codexQueue":rows,"codexQueueComplete":true})},|s|s.is_some_and(|s|owns(s,runtime.as_deref(),generation)&&s.native_ext["codexQueueToken"].as_u64()==Some(marker)));}
            let mut guard=running.lock().unwrap();
            if !store.inspect_snapshot(&key,|s|owns(s,runtime.as_deref(),generation)&&s.native_ext["codexQueueToken"].as_u64().is_some_and(|n|n!=marker)).unwrap_or(false){guard.remove(&(key.clone(),generation));break;}
        }
    });
}
impl CodexDriver {
    pub(super) fn refresh_queue(&self,native:&Codex,key:&SessionKey){
        let runtime=match &self.source{CodexSource::Hosted(host)=>host.runtime_for_generation(native.generation()),_=>None};
        schedule(native.clone(),self.store.clone(),key.clone(),runtime,self.queue_refreshing.clone());
    }

    async fn read_raw_queued_item(&self, scoped: &DriverContext, key: &SessionKey, queued_id: &str) -> Result<Option<Value>, DriverError> {
        let mut cursors = HashSet::new();
        let mut seen_ids = HashSet::new();
        let mut cursor = None::<String>;
        let mut total = 0usize;
        loop {
            let mut params = json!({"threadId": key.conversation_id, "limit": 100});
            if let Some(c) = cursor.as_ref() {
                params["cursor"] = json!(c);
            }
            let reply = self.rpc(scoped, "thread/queue/list", params, Duration::from_secs(10)).await?;
            let body = extract_rpc_result(&reply)?;
            let rows = body["data"].as_array().ok_or_else(|| DriverError::internal("Invalid native Codex queue page"))?;
            for item in rows {
                let id = item["id"].as_str().filter(|id| !id.is_empty()).ok_or_else(|| DriverError::internal("Invalid queued Codex input"))?;
                if !seen_ids.insert(id.to_owned()) || total >= 4096 {
                    return Err(DriverError::unavailable("Incomplete native Codex queue"));
                }
                total += 1;
                if id == queued_id {
                    return Ok(Some(item.clone()));
                }
            }
            cursor = body["nextCursor"].as_str().filter(|c| !c.is_empty()).map(str::to_owned);
            if let Some(c) = cursor.as_ref() {
                if !cursors.insert(c.clone()) {
                    return Err(DriverError::internal("Repeated Codex queue cursor"));
                }
            } else {
                return Ok(None);
            }
        }
    }

    pub(super) async fn send_queued_now(&self, ctx: &DriverContext, key: &SessionKey, id: &str) -> Result<Value, DriverError> {
        let snapshot = self.store.snapshot(key).ok_or_else(|| DriverError::unavailable("Native queue is not loaded"))?;
        let row = snapshot.canonical_meta.queued_items.iter().find(|r| r.id == id)
            .ok_or_else(|| DriverError::conflict("Queue changed; refresh before editing"))?;
        if !row.can_send_now {
            return Err(DriverError::conflict("Queue operation not currently available"));
        }
        let active_turn_id = matches!(snapshot.run_state.phase, RunPhase::Running | RunPhase::WaitingApproval)
            .then(|| snapshot.run_state.active_turn_id.clone())
            .flatten()
            .filter(|t| !t.is_empty());
        let scoped = self.session_context(ctx, key, false)?;
        let Some(expected_turn_id) = active_turn_id else {
            let reply = self.rpc(&scoped, "thread/queue/start", json!({
                "threadId": key.conversation_id,
                "queuedSubmissionId": id,
            }), Duration::from_secs(15)).await?;
            extract_rpc_result(&reply)?;
            if let Ok(native) = self.resolve_codex(&scoped) { self.refresh_queue(&native, key); }
            return Ok(reply);
        };
        let Some(raw) = self.read_raw_queued_item(&scoped, key, id).await? else {
            if let Ok(native) = self.resolve_codex(&scoped) { self.refresh_queue(&native, key); }
            return Err(DriverError::conflict("Queued message is no longer pending"));
        };
        let input = raw["input"].as_array().filter(|a| !a.is_empty()).cloned()
            .ok_or_else(|| DriverError::conflict("Queued message has no sendable input"))?;
        let client_user_message_id = raw["clientUserMessageId"].as_str().filter(|s| !s.is_empty()).map(str::to_owned);
        let responsesapi_client_metadata = raw.get("responsesapiClientMetadata").filter(|v| !v.is_null()).cloned();
        let current_turn = self.store.snapshot(key).and_then(|s| {
            matches!(s.run_state.phase, RunPhase::Running | RunPhase::WaitingApproval)
                .then(|| s.run_state.active_turn_id)
                .flatten()
        });
        if current_turn.as_deref() != Some(expected_turn_id.as_str()) {
            if let Ok(native) = self.resolve_codex(&scoped) { self.refresh_queue(&native, key); }
            return Err(DriverError::conflict("Active turn changed before early send"));
        }
        let del_reply = self.rpc(&scoped, "thread/queue/delete", json!({
            "threadId": key.conversation_id,
            "queuedSubmissionId": id,
        }), Duration::from_secs(15)).await?;
        let del_body = extract_rpc_result(&del_reply)?;
        if del_body["deleted"].as_bool() != Some(true) {
            if let Ok(native) = self.resolve_codex(&scoped) { self.refresh_queue(&native, key); }
            return Err(DriverError::conflict("Queued message was already consumed"));
        }
        let mut steer_params = json!({
            "threadId": key.conversation_id,
            "expectedTurnId": expected_turn_id,
            "input": input,
        });
        if let Some(cid) = client_user_message_id.as_deref() {
            steer_params["clientUserMessageId"] = json!(cid);
        }
        if let Some(meta) = responsesapi_client_metadata.as_ref() {
            steer_params["responsesapiClientMetadata"] = meta.clone();
        }
        let steer_res = match self.rpc(&scoped, "turn/steer", steer_params, Duration::from_secs(30)).await {
            Ok(reply) => match extract_rpc_result(&reply) { Ok(_) => Ok(reply), Err(err) => Err(err) },
            Err(err) => Err(err),
        };
        match steer_res {
            Ok(reply) => {
                if let Ok(native) = self.resolve_codex(&scoped) { self.refresh_queue(&native, key); }
                Ok(reply)
            }
            Err(err) => {
                if err.outcome != Some("unknown") {
                    let mut add_params = json!({
                        "threadId": key.conversation_id,
                        "input": input,
                    });
                    if let Some(cid) = client_user_message_id.as_deref() {
                        add_params["clientUserMessageId"] = json!(cid);
                    }
                    if let Some(meta) = responsesapi_client_metadata.as_ref() {
                        add_params["responsesapiClientMetadata"] = meta.clone();
                    }
                    let _ = self.rpc(&scoped, "thread/queue/add", add_params, Duration::from_secs(15)).await;
                }
                if let Ok(native) = self.resolve_codex(&scoped) { self.refresh_queue(&native, key); }
                Err(err)
            }
        }
    }
}
#[cfg(test)]mod tests{use super::*;
 #[test]fn queue_rows_do_not_disclose_non_input_metadata(){let item=json!({"id":"native-q","input":[{"type":"text","text":"hi"},{"type":"localImage","path":"/private"}],"responsesapiClientMetadata":{"token":"secret"}});assert_eq!(normalized(&item).unwrap(),json!({"id":"native-q","text":"hi","attachmentCount":1}));}
}
