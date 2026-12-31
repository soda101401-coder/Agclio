//! Project DSH's model-visible journal and process-local assistant stream to the chat surface.
//! The native journal owns user authorship and completed messages; live attempts are disposable.
use super::*;

pub(super) fn user_authored(event: &Value) -> bool {
    let data = event.get("data").unwrap_or(event);
    let message = data.get("message").filter(|m| m.is_object()).unwrap_or(data);
    // Missing source is the historical contract retained by the Kotlin main reader.
    // New DSH user-role events also carry producer contexts that are not human messages.
    message["source"]["kind"].as_str().or_else(|| data["source"]["kind"].as_str())
        .is_none_or(|kind| kind == "user")
}

fn source_message(data:&Value)->&Value { data.get("message").filter(|m|m.is_object()).unwrap_or(data) }

fn turn_step(data:&Value)->Option<(u64,u64)>{Some((data["turn"].as_u64()?,data["step"].as_u64()?))}
fn reply_id(turn:u64,step:u64)->String{format!("dsh-reply-{turn}-{step}")}
fn timestamp(value:&Value)->i64{value["time"].as_i64().or_else(||value["timestamp"].as_i64()).unwrap_or_else(now_ms)}

fn message_content(message:&Value)->(String,Option<String>,Vec<crate::session_runtime::types::MessageBlock>){
    use crate::session_runtime::types::MessageBlock;
    let mut text=String::new();
    let mut thought=String::new();
    let mut blocks=Vec::new();
    if let Some(content)=message["content"].as_array(){
        for part in content {
            let Some(value)=part["text"].as_str().filter(|s|!s.is_empty()) else{continue};
            match part["type"].as_str(){
                Some("text")=>{text.push_str(value);blocks.push(MessageBlock::Text{text:value.into()});}
                Some("reasoning")=>{thought.push_str(value);blocks.push(MessageBlock::Reasoning{text:value.into()});}
                _=>{}
            }
        }
    }else{
        if let Some(value)=message["text"].as_str(){text.push_str(value);blocks.push(MessageBlock::Text{text:value.into()});}
    }
    if thought.is_empty(){if let Some(value)=message["reasoning"].as_str().filter(|s|!s.is_empty()){
        thought.push_str(value);blocks.insert(0,MessageBlock::Reasoning{text:value.into()});
    }}
    (text,(!thought.is_empty()).then_some(thought),blocks)
}

pub(super) fn project_message(store:&SessionStore,key:&SessionKey,event:&Value,user:bool){
    let data=event.get("data").unwrap_or(event);
    let message=source_message(data);
    if user&&!user_authored(event){return}
    let (text,thought,blocks)=message_content(message);
    let has_attachments=message["content"].as_array().is_some_and(|parts|parts.iter().any(|p|matches!(p["type"].as_str(),Some("image"|"file"))));
    if user&&text.is_empty()&&!has_attachments{return}
    let id=if !user {turn_step(data).map(|(turn,step)|reply_id(turn,step))}else{None}
        .or_else(||event["seq"].as_i64().map(|s|format!("seq-{s}")))
        .unwrap_or_else(||next_id(if user{"user"}else{"asst"}));
    let turn_id=data["turn"].as_u64().map(|n|n.to_string()).or_else(||store.inspect_snapshot(key,|s|s.run_state.active_turn_id.clone()).flatten());
    let mut meta=event.clone();
    if user {
        if let Some(source_id)=message["source"]["rpcId"].as_str().or_else(||data["source"]["rpcId"].as_str())
            .or_else(||data["clientId"].as_str()).or_else(||message["source"]["clientId"].as_str()){
            meta["clientMessageId"]=json!(source_id);
        }
    } else if let Some(usage_obj) = data.get("usage").and_then(Value::as_object) {
        let input = usage_obj.get("inputTokens").and_then(Value::as_u64).unwrap_or(0);
        let gross_output = usage_obj.get("outputTokens").and_then(Value::as_u64).unwrap_or(0);
        let cached = usage_obj.get("cacheReadTokens").and_then(Value::as_u64).unwrap_or(0);
        let cache_write = usage_obj.get("cacheWriteTokens").and_then(Value::as_u64).unwrap_or(0);
        let reasoning = usage_obj.get("reasoningTokens").and_then(Value::as_u64).unwrap_or(0);
        let visible_output = gross_output.saturating_sub(reasoning);
        let total = usage_obj.get("totalTokens").and_then(Value::as_u64)
            .unwrap_or_else(|| input.saturating_add(cached).saturating_add(cache_write).saturating_add(gross_output));
        if total > 0 || input > 0 || gross_output > 0 {
            let model = message["source"]["model"]
                .as_str()
                .or_else(|| data["model"].as_str())
                .map(str::to_owned)
                .or_else(|| {
                    store
                        .inspect_snapshot(key, crate::session_runtime::turn_telemetry::active_model_from_snapshot)
                        .flatten()
                });
            let ts_ms = timestamp(event);
            // Try official DeepSeek peak/off-peak CNY pricing first; fall back to PricingService.
            let (native_cost, cost_currency, cost_detail) = model
                .as_deref()
                .and_then(|m| {
                    let est = super::estimate_deepseek_token_pricing(&json!({
                        "modelId": m,
                        "timestampMs": ts_ms,
                        "currency": "USD",
                        "promptTokens": input,
                        "cachedTokens": cached,
                        "cacheCreationTokens": cache_write,
                        "outputTokens": gross_output,
                    }))
                    .ok()?;
                    let cost = est["cost"].as_f64().filter(|v| v.is_finite() && *v > 0.0)?;
                    let cur = est["currency"].as_str().unwrap_or("USD").to_owned();
                    let detail = if est["isPeak"].as_bool() == Some(true) {
                        "DeepSeek 标准时段"
                    } else {
                        "DeepSeek 优惠时段"
                    };
                    Some((Some(cost), Some(cur), Some(detail.to_owned())))
                })
                .unwrap_or((None, None, None));
            let turn_input = crate::session_runtime::turn_telemetry::TurnUsageInput {
                input_tokens: input,
                output_tokens: visible_output,
                reasoning_tokens: reasoning,
                cached_tokens: cached,
                cache_creation_tokens: cache_write,
                total_tokens: total,
                model,
                request_count: 1,
                native_cost_usd: native_cost,
                cost_currency,
                cost_detail,
                updated_at_ms: ts_ms,
                ..Default::default()
            };
            let mut tu = crate::session_runtime::turn_telemetry::build_turn_usage_json(
                store.pricing_service(),
                ProviderId::Dsh,
                &turn_input,
            );
            if let Some(usd) = native_cost {
                // The official peak/off-peak *price table* is not a billing receipt.
                tu["costEstimated"] = json!(true);
                tu["equivalentCostUsd"] = json!(usd);
                // DeepSeek publishes independent CNY and USD official tariff
                // tables; use the same timestamp and counters, not a second
                // FX conversion of an already-denominated local tariff.
                if let Some(cny) = turn_input.model.as_deref().and_then(|m| {
                    let est = super::estimate_deepseek_token_pricing(&json!({
                        "modelId":m,"timestampMs":ts_ms,"currency":"CNY",
                        "promptTokens":input,"cachedTokens":cached,
                        "cacheCreationTokens":cache_write,"outputTokens":gross_output
                    })).ok()?;
                    est["cost"].as_f64().filter(|v|v.is_finite()&&*v>=0.0)
                }) {
                    tu["equivalentCostCny"] = json!(cny);
                }
            }
            crate::session_runtime::turn_telemetry::merge_turn_usage_into_meta(&mut meta, tu);
        }
    }
    let already_recorded = !user && store.inspect_snapshot(key, |s| {
        s.messages.iter().any(|m| m.id == id && m.meta["turnUsage"].is_object())
    }).unwrap_or(false);
    let added_tu = (!user && !already_recorded && meta["turnUsage"].is_object()).then(|| meta["turnUsage"].clone());
    store.apply_delta(key,SessionDelta::MessageUpsert{message:SessionMessage{
        id,role:if user{"user"}else{"assistant"}.into(),text,thought,blocks,tool_calls:Vec::new(),
        turn_id,streaming:false,meta,updated_at_ms:timestamp(event),content_rev:0,
    }});
    if let Some(tu) = added_tu {
        let prev = store.inspect_snapshot(key, |s| s.usage.clone()).unwrap_or_default();
        let next = crate::session_runtime::types::UsageSummary {
            input_tokens: prev.input_tokens.saturating_add(tu["inputTokens"].as_u64().unwrap_or(0)),
            output_tokens: prev.output_tokens.saturating_add(tu["outputTokens"].as_u64().unwrap_or(0)),
            cached_input_tokens: prev.cached_input_tokens.saturating_add(tu["cachedTokens"].as_u64().unwrap_or(0)),
            total_tokens: prev.total_tokens.saturating_add(tu["totalTokens"].as_u64().unwrap_or(0)),
            cache_write_input_tokens: prev.cache_write_input_tokens.saturating_add(tu["cacheCreationTokens"].as_u64().unwrap_or(0)),
            reasoning_tokens: prev.reasoning_tokens.saturating_add(tu["reasoningTokens"].as_u64().unwrap_or(0)),
            total_duration_ms: prev.total_duration_ms,
            total_requests: prev.total_requests.saturating_add(1),
            cost_usd: match (prev.cost_usd.filter(|_| prev.cost_currency.as_deref().unwrap_or("USD")=="USD"), tu["costUsd"].as_f64()) {
                (Some(a), Some(b)) => Some(a + b),
                (Some(a), None) => Some(a),
                (None, Some(b)) => Some(b),
                (None, None) => None,
            },
            cost_currency: tu["costCurrency"].as_str().map(str::to_owned).or(prev.cost_currency),
            cost_estimated: prev.cost_estimated || tu["costEstimated"].as_bool().unwrap_or(false),
            quota_delta_label: prev.quota_delta_label,
            ..crate::session_runtime::types::UsageSummary::default()
        };
        store.apply_delta(key, SessionDelta::UsageUpdated { usage: next });
    }
}

/// Retire known bad *projection rows* from old builds, never rewrite the native Session log.
/// Only assistant events present in the opening replay are re-keyed.
pub(super) fn repair_snapshot_projection(store:&SessionStore,key:&SessionKey,records:&[Value],active:Option<&str>){
    let durable:HashMap<_,_>=records.iter().filter_map(|record|{
        let event=record.get("event").unwrap_or(record);let data=event.get("data").unwrap_or(event);
        if !matches!(event["type"].as_str(),Some("assistant/message"|"message/assistant")){return None}
        let (turn,step)=turn_step(data)?;
        Some((event["seq"].as_i64()?,reply_id(turn,step)))
    }).collect();
    update_projection(store,key,|messages|{
        let mut existing:std::collections::HashSet<_>=messages.iter().map(|m|m.id.clone()).collect();
        let mut changed=false;
        messages.retain_mut(|message|{
            let kind=message.meta["type"].as_str();
            let hidden_context=message.role=="user"&&matches!(kind,Some("user/message"|"message/user"))&&!user_authored(&message.meta);
            let stale_attempt=message.meta["dshAttempt"].as_str().is_some_and(|id|Some(id)!=active);
            if hidden_context||stale_attempt {changed=true;return false}
            if message.role=="assistant"&&matches!(kind,Some("assistant/message"|"message/assistant"))&&message.id.starts_with("seq-"){
                if let Some(id)=message.meta["seq"].as_i64().and_then(|seq|durable.get(&seq)){
                    changed=true;
                    if !existing.insert(id.clone()){return false}
                    message.id=id.clone();
                }
            }
            true
        });
        changed
    });
}

fn update_projection(store:&SessionStore,key:&SessionKey,edit:impl Fn(&mut Vec<SessionMessage>)->bool){
    // Revision-checked projection update; no native request or persistence replay.
    while let Some(mut snapshot)=store.snapshot(key) {
        let rev=snapshot.revision;
        if !edit(&mut snapshot.messages){return}
        if store.replace_snapshot_at_revision(snapshot,Some(rev)).is_some(){return}
    }
}

fn prune_projection(store:&SessionStore,key:&SessionKey,remove:impl Fn(&SessionMessage)->bool) {
    update_projection(store,key,|rows|{
        let len=rows.len();
        rows.retain(|row|!remove(row));
        len!=rows.len()
    });
}

pub(super) fn terminal_state(data:&Value)->RunState{
    let reason=&data["reason"];
    let kind=reason["kind"].as_str().or_else(||data["status"].as_str()).unwrap_or("");
    let error=reason["error"]["message"].as_str().or_else(||reason["message"].as_str()).or_else(||reason["error"].as_str())
        .or_else(||data["error"]["message"].as_str()).or_else(||data["error"].as_str())
        .or_else(||data["failure"]["message"].as_str()).or_else(||data["failure"].as_str())
        .or_else(||data["message"].as_str()).or_else(||reason["error"]["code"].as_str())
        .filter(|message|!message.trim().is_empty());
    let failure=match kind{
        "error"|"failed"=>Some(error.unwrap_or("DSH reported a native turn failure").to_owned()),
        "blocked"=>Some(error.unwrap_or("DSH blocked the native turn").to_owned()),
        "max-tokens"=>Some(error.unwrap_or("DSH reached the native output-token limit").to_owned()),
        _=>error.map(str::to_owned),
    };
    RunState{phase:if failure.is_some(){RunPhase::Error}else{RunPhase::Idle},active_turn_id:None,status_text:None,error:failure}
}

#[derive(Default)]
pub(super) struct FollowTranscript{active:Option<Attempt>,cursor:Option<i64>}
struct Attempt{native_id:String,id:String,turn:String,next_index:u64}

impl FollowTranscript{
    fn discard(&mut self,store:&SessionStore,key:&SessionKey){
        if let Some(attempt)=self.active.take(){prune_projection(store,key,|row|row.id==attempt.id&&row.meta["dshAttempt"].as_str()==Some(attempt.native_id.as_str()));}
    }

    fn start(&mut self,store:&SessionStore,key:&SessionKey,frame:&Value){
        let Some(attempt_id)=frame["attemptId"].as_str().filter(|s|!s.is_empty()) else{return};
        let Some((turn,step))=turn_step(frame) else{return};
        if self.active.as_ref().is_some_and(|active|active.native_id!=attempt_id){self.discard(store,key);}
        self.active=Some(Attempt{native_id:attempt_id.to_owned(),id:reply_id(turn,step),turn:turn.to_string(),
            next_index:frame["nextIndex"].as_u64().unwrap_or(0)});
    }

    pub(super) fn baseline(&mut self,store:&SessionStore,key:&SessionKey,snapshot:&Value){
        self.cursor=snapshot["cursor"].as_i64();
        let attempt=&snapshot["assistantStream"]["activeAttempt"];
        if !attempt.is_object(){self.discard(store,key);return}
        self.start(store,key,attempt);
        let Some(active)=self.active.as_ref() else{return};
        let mut text=String::new();let mut thought=String::new();let mut blocks=Vec::new();
        use crate::session_runtime::types::MessageBlock;
        for record in attempt["stream"].as_array().into_iter().flatten(){
            let (reasoning,part)=match record["type"].as_str(){
                Some("text-chunks"|"reasoning-chunks")=>(record["type"]=="reasoning-chunks",record["texts"].as_array().into_iter().flatten().filter_map(Value::as_str).collect::<String>()),
                Some("chunk")=>{let Some((reasoning,text))=chunk_text(&record["chunk"])else{continue};(reasoning,text.to_owned())},
                _=>continue
            };
            if part.is_empty(){continue}
            if reasoning{thought.push_str(&part);blocks.push(MessageBlock::Reasoning{text:part});}
            else{text.push_str(&part);blocks.push(MessageBlock::Text{text:part});}
        }
        if store.inspect_snapshot(key,|s|s.messages.iter().any(|m|m.id==active.id&&m.meta.get("dshAttempt").is_none())).unwrap_or(false){self.active=None;return}
        if !text.is_empty()||!thought.is_empty(){
            store.apply_delta(key,SessionDelta::MessageUpsert{message:SessionMessage{id:active.id.clone(),role:"assistant".into(),text,
                thought:(!thought.is_empty()).then_some(thought),blocks,tool_calls:Vec::new(),turn_id:Some(active.turn.clone()),
                streaming:true,meta:json!({"dshAttempt":active.native_id}),updated_at_ms:timestamp(attempt),content_rev:0}});
        }
    }

    pub(super) fn accept_event(&mut self,event:&Value)->bool{
        let Some(seq)=event["seq"].as_i64() else{return true};
        if self.cursor.is_some_and(|old|seq<=old){return false}
        self.cursor=Some(seq);
        true
    }

    pub(super) fn stream(&mut self,store:&SessionStore,key:&SessionKey,frame:&Value){
        let inner=frame.get("frame").filter(|v|v.is_object()).unwrap_or(frame);
        if inner["type"]=="start" {
            if self.active.as_ref().is_some_and(|active|inner["attemptId"].as_str()==Some(active.native_id.as_str())){return}
            self.start(store,key,inner);return
        }
        let Some(active)=self.active.as_mut() else{return};
        if inner["attemptId"].as_str()!=Some(active.native_id.as_str()){return}
        if inner["type"]=="end"{
            let outcome=&inner["outcome"];
            if outcome["kind"]=="abandoned"||outcome["eventType"]=="assistant/attempt"{self.discard(store,key);}
            // A committed message is settled by the durable event, not the transient end marker.
            return
        }
        if inner["type"]!="chunk"{return}
        let Some(index)=inner["index"].as_u64() else{return};
        if index!=active.next_index{return}
        active.next_index+=1;
        let Some((reasoning,text))=chunk_text(&inner["chunk"]) else{return};
        if text.is_empty(){return}
        let existing=store.inspect_snapshot(key,|s|s.messages.iter().find(|m|m.id==active.id).map(|m|m.meta["dshAttempt"].as_str()==Some(active.native_id.as_str()))).flatten();
        if existing==Some(false){return} // never append transient deltas to a committed message.
        if existing.is_none(){
            use crate::session_runtime::types::MessageBlock;
            store.apply_delta(key,SessionDelta::MessageUpsert{message:SessionMessage{
                id:active.id.clone(),role:"assistant".into(),text:if reasoning{String::new()}else{text.into()},
                thought:reasoning.then(||text.to_owned()),tool_calls:Vec::new(),blocks:vec![if reasoning{MessageBlock::Reasoning{text:text.into()}}else{MessageBlock::Text{text:text.into()}}],
                content_rev:0,turn_id:Some(active.turn.clone()),streaming:true,meta:json!({"dshAttempt":active.native_id}),updated_at_ms:timestamp(inner)
            }});
        }else if reasoning{store.apply_delta(key,SessionDelta::ThoughtAppend{message_id:active.id.clone(),turn_id:Some(active.turn.clone()),delta:text.into()});}
        else{store.apply_delta(key,SessionDelta::MessageAppend{message_id:active.id.clone(),role:"assistant".into(),turn_id:Some(active.turn.clone()),delta:text.into()});}
    }

    pub(super) fn durable(&mut self,store:&SessionStore,key:&SessionKey,event:&Value){
        let data=event.get("data").unwrap_or(event);
        match event["type"].as_str(){
            Some("assistant/message"|"message/assistant") if self.active.as_ref().is_some_and(|a|turn_step(data).is_some_and(|(t,s)|a.id==reply_id(t,s)))=>{self.active=None;}
            Some("assistant/attempt") if self.active.as_ref().is_some_and(|a|turn_step(data).is_some_and(|(t,s)|a.id==reply_id(t,s)))=>self.discard(store,key),
            Some("turn/end"|"turn/error")=>self.discard(store,key),
            _=>{}
        }
    }
}

fn chunk_text(chunk:&Value)->Option<(bool,&str)>{
    let reasoning=match chunk["type"].as_str()?{"text-delta"=>false,"reasoning-delta"=>true,_=>return None};
    Some((reasoning,chunk["delta"].as_str().or_else(||chunk["text"].as_str())?))
}

#[cfg(test)]
mod tests {
    use super::*;
    fn target()->(SessionStore,SessionKey){(SessionStore::new(),SessionKey::validated("work",ProviderId::Dsh,"test").unwrap())}
    fn user(seq:u64,kind:&str,text:&str)->Value{
        json!({"type":"user/message","seq":seq,"time":10,"data":{"role":"user","source":{"kind":kind,"rpcId":"client-1"},"content":[{"type":"text","text":text}]}})
    }
    fn assistant(seq:u64)->Value{json!({"type":"assistant/message","seq":seq,"time":12,"data":{"turn":1,"step":1,
        "message":{"role":"assistant","content":[{"type":"reasoning","text":"think"},{"type":"text","text":"你"},{"type":"text","text":"好！"}]}}})}
    fn stream(inner:Value)->Value{json!({"type":"assistant-stream","frame":inner})}

    #[test]
    fn injected_context_is_not_a_human_bubble_but_literal_user_text_is_preserved(){
        let (store,key)=target();
        project_message(&store,&key,&user(1,"user","你好"),true);
        for (seq,kind) in [(2,"runtime-context"),(3,"skill-catalog"),(4,"time-context")] {
            project_message(&store,&key,&user(seq,kind,"<system-reminder>host context"),true);
        }
        project_message(&store,&key,&user(5,"user","<system-reminder>用户真的输入了这段"),true);
        let rows=store.snapshot(&key).unwrap().messages;
        assert_eq!(rows.len(),2);
        assert_eq!(rows[0].meta["clientMessageId"],"client-1");
        assert_eq!(rows[1].text,"<system-reminder>用户真的输入了这段");
        // Simulate one corrupt cached projection from the old APK.
        let mut stale=rows[0].clone();stale.id="seq-2".into();stale.meta=user(2,"runtime-context","old context");
        store.apply_delta(&key,SessionDelta::MessageUpsert{message:stale});
        repair_snapshot_projection(&store,&key,&[],None);
        assert_eq!(store.snapshot(&key).unwrap().messages.len(),2);
    }

    #[test]
    fn nested_stream_and_durable_message_share_one_turn_step(){
        let (store,key)=target();let mut live=FollowTranscript::default();
        let start=stream(json!({"type":"start","attemptId":"a","turn":1,"step":1,"revision":1,"startedAfterSeq":1}));
        live.stream(&store,&key,&start);
        let chunk=|index:u64,kind:&str,text:&str|stream(json!({"type":"chunk","attemptId":"a","index":index,"revision":2+index,"chunk":{"type":kind,"delta":text}}));
        live.stream(&store,&key,&chunk(0,"reasoning-delta","think"));
        live.stream(&store,&key,&chunk(1,"text-delta","你好"));
        live.stream(&store,&key,&start); // duplicate opening cannot reset the dense chunk cursor
        live.stream(&store,&key,&chunk(1,"text-delta","你好"));
        let rows=store.snapshot(&key).unwrap().messages;
        assert_eq!(rows.len(),1);assert_eq!(rows[0].text,"你好");assert_eq!(rows[0].thought.as_deref(),Some("think"));
        assert!(rows[0].streaming);
        let committed=assistant(9);
        live.durable(&store,&key,&committed);project_message(&store,&key,&committed,false);
        live.stream(&store,&key,&chunk(2,"text-delta","stale"));
        let rows=store.snapshot(&key).unwrap().messages;
        assert_eq!(rows.len(),1);assert_eq!(rows[0].text,"你好！");assert!(!rows[0].streaming);
        assert_eq!(rows[0].turn_id.as_deref(),Some("1"));assert_eq!(rows[0].meta["seq"],9);
    }

    #[test]
    fn reconnect_baseline_and_abandoned_attempt_do_not_publish_completed_replies(){
        let (store,key)=target();let mut live=FollowTranscript::default();
        project_message(&store,&key,&assistant(9),false);
        let baseline=json!({"assistantStream":{"revision":6,"activeAttempt":{"attemptId":"b","turn":2,"step":1,"nextIndex":2,
            "stream":[{"type":"reasoning-chunks","texts":["a","b"]},{"type":"text-chunks","texts":["x","y"]}]}}});
        live.baseline(&store,&key,&baseline);
        live.stream(&store,&key,&stream(json!({"type":"chunk","attemptId":"b","index":2,"chunk":{"type":"text-delta","delta":"z"}})));
        let snap=store.snapshot(&key).unwrap();assert_eq!(snap.messages.len(),2);assert_eq!(snap.messages[1].text,"xyz");
        live.stream(&store,&key,&stream(json!({"type":"end","attemptId":"b","outcome":{"kind":"abandoned"}})));
        assert_eq!(store.snapshot(&key).unwrap().messages.len(),1);
        let fail=terminal_state(&json!({"turn":2,"reason":{"kind":"error","error":{"code":"EXDEV","message":"EXDEV: cross-device link not permitted"}}}));
        assert_eq!(fail.phase,RunPhase::Error);assert_eq!(fail.error.as_deref(),Some("EXDEV: cross-device link not permitted"));
    }
}

#[cfg(test)]
mod telemetry_price_tests {
    use super::*;
    #[test]
    fn dsh_usage_projects_independent_official_peak_and_offpeak_equivalents() {
        for (timestamp, usd, cny) in [
            ("2026-08-18T10:30:00+08:00",1.806,12.04),
            ("2026-08-18T12:30:00+08:00",0.903,6.02),
        ] {
            let store=SessionStore::new();
            let key=SessionKey::validated("default",ProviderId::Dsh,"priced").unwrap();
            let time=chrono::DateTime::parse_from_rfc3339(timestamp).unwrap().timestamp_millis();
            let event=json!({"type":"assistant/message","seq":1,"time":time,"data":{
                "turn":1,"step":1,"message":{"source":{"model":"deepseek-account:deepseek-flash"},"content":[{"type":"text","text":"done"}]},
                "usage":{"inputTokens":1000000,"outputTokens":1000000,"cacheReadTokens":1000000,"cacheWriteTokens":1000000,"reasoningTokens":500000,"totalTokens":4000000}
            }});
            project_message(&store,&key,&event,false);
            let snapshot=store.snapshot(&key).unwrap();
            let row=&snapshot.messages[0].meta["turnUsage"];
            assert_eq!(row["costEstimated"],true);
            assert_eq!(row["costCurrency"],"USD");
            assert!((row["equivalentCostUsd"].as_f64().unwrap()-usd).abs()<1e-10);
            assert!((row["equivalentCostCny"].as_f64().unwrap()-cny).abs()<1e-10);
            assert_eq!(row["outputTokens"],500000);
            assert_eq!(row["reasoningTokens"],500000);
            assert!(snapshot.usage.cost_estimated);
            assert_eq!(snapshot.usage.equivalent_cost_usd,row["equivalentCostUsd"].as_f64());
            assert_eq!(snapshot.usage.equivalent_cost_cny,row["equivalentCostCny"].as_f64());
        }
    }
}
