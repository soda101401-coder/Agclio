//! One native OpenCode SSE feed: session projection, inventory invalidation and usage sampling.
use super::*;
use std::io::Write as _;


// Compute only the voice cycle that the durable event can extend.
fn advance_voice_scope(prior:&Value,kind:&str,generation:&str,seq:u64,event_id:&str,props:&Value)->Option<Value>{
    let mut cycle=if kind=="session.execution.started"{
        json!({"generation":generation,"seq":seq,"executionId":event_id,"prompts":[],"assistants":[]})
    }else if prior["generation"]==generation&&prior["seq"].as_u64().is_some_and(|old|seq>old)&&prior["executionId"].is_string(){
        prior.clone()
    }else{Value::Null};
    if !cycle.is_object() || (kind=="session.execution.started"&&prior["generation"]==generation&&prior["seq"].as_u64().is_some_and(|old|seq<=old)){
        return None;
    }
    let (field,id)=if kind=="session.inbox.delivered"{("prompts",props["inboxID"].as_str())}else{("assistants",props["assistantMessageID"].as_str())};
    if let Some(id)=id.filter(|s|!s.is_empty()){if let Some(rows)=cycle[field].as_array_mut(){if !rows.iter().any(|v|v.as_str()==Some(id)){rows.push(json!(id));}}}
    cycle["seq"]=json!(seq);
    Some(cycle)
}

fn observe_voice_terminal(snapshot:&SessionSnapshot,generation:&str,seq:u64)->Option<(u64,Value,Option<String>,Option<String>)>{
    let last=&snapshot.native_ext["openCodeTerminal"];
    if last["generation"]==generation&&last["seq"].as_u64().is_some_and(|old|seq<=old){return None;}
    let counter=last["counter"].as_u64().unwrap_or(0).saturating_add(1);
    let cycle=&snapshot.native_ext["openCodeVoiceScope"];
    let (prompt_id,summary)=if cycle["generation"]==generation&&cycle["seq"].as_u64().is_some_and(|old|old<seq)&&cycle["prompts"].as_array().is_some_and(|a|a.len()==1){
        let ids=cycle["assistants"].as_array();
        let text=snapshot.messages.iter().filter(|m|m.role=="assistant"&&ids.is_some_and(|a|a.iter().any(|v|v.as_str()==Some(m.id.as_str())))).map(|m|m.text.as_str()).collect::<Vec<_>>().join("\n\n");
        (cycle["prompts"][0].as_str().map(str::to_owned),Some(text))
    }else{(None,None)};
    Some((counter,cycle.clone(),prompt_id,summary))
}

impl OpenCodeDriver {
    /// The native stream belongs to an exact runtime generation and profile.
    pub(super) fn ensure_sse_bridge(&self, port: u16, auth: &OpenCodeAuth, client: &Client, profile: &str, generation: Option<&str>) -> tokio::sync::watch::Receiver<bool> {
        let key = (port, profile.to_owned(), generation.map(str::to_owned));
        let (ready_tx, ready_rx, inventory_events) = {
            let mut guard = self.attached_sse.lock().unwrap();
            if let Some(existing) = guard.get(&key) {
                return existing.ready.clone();
            }
            let (tx, rx) = tokio::sync::watch::channel(false);
            let (events, _) = tokio::sync::broadcast::channel(64);
            guard.insert(key.clone(), inventory_stream::SseFeed { ready: rx.clone(), events: events.clone() });
            (tx, rx, events)
        };
        let store = self.store.clone();
        let attached = self.attached_sse.clone();
        let client = client.clone();
        let auth = auth.clone();
        let profile = profile.to_owned();
        let generation = generation.map(str::to_owned);
        let owners = self.owners.clone();
        let configs = self.configs.clone();
        let proxy = self.proxy.clone();
        tokio::spawn(async move {
            let project = |event: &Value| {
                if live_controls::project_inventory(&store,&owners,&profile,generation.as_deref(),event){
                    let runtime=generation.as_deref().and_then(|g|proxy.runtime_for_generation(g));
                    if let Some((_,marker))=live_controls::inventory_marker(event,runtime.as_deref(),generation.as_deref()) {
                        let _=inventory_events.send(marker);
                    }
                    return;
                }
                let mut owned=None;
                if let Some(generation)=generation.as_ref(){
                    let Some(key)=opencode_event_key(&profile,event) else{return};
                    let Some(owner)=owners.lock().unwrap().get(&key).filter(|owner|&owner.generation==generation).cloned() else{return};
                    owned=Some((key,owner));
                }
                if let Some(key)=opencode_event_key(&profile,event){
                    live_controls::project_selection(&store,&configs,&owners,&key,generation.as_deref(),event);
                }
                project_opencode_sse_event(&store,&profile,event);
                if let Some((key,owner))=owned.as_ref(){
                    let Some(runtime)=owner.runtime_id.as_deref() else{return};
                    let Some(event_id)=event["id"].as_str().filter(|id|!id.is_empty()) else{return};
                    let Some(seq)=event["durable"]["seq"].as_u64() else{return};
                    if event["durable"]["aggregateID"].as_str()!=Some(key.conversation_id.as_str()){return}
                    let runtime_matches=|s:&SessionSnapshot|s.native_ext["openCodeRuntimeId"].as_str()==Some(runtime);
                    let owner_current=||owners.lock().unwrap().get(key).is_some_and(|o|o.generation==owner.generation&&o.runtime_id==owner.runtime_id);
                    let owns=|s:&SessionSnapshot|runtime_matches(s)&&owner_current();
                    let props=event.get("data").or_else(||event.get("properties")).unwrap_or(event);
                    let kind=event["type"].as_str().unwrap_or("");
                    if matches!(kind,"session.execution.started"|"session.inbox.delivered"|"session.step.started"){
                        // The owner map is checked after the snapshot read, as before;
                        // do not take that mutex while holding a store read lock.
                        if let Some(prior)=store.inspect_snapshot(key,|s|runtime_matches(s).then(||s.native_ext["openCodeVoiceScope"].clone())).flatten().filter(|_|owner_current()){
                            if let Some(cycle)=advance_voice_scope(&prior,kind,&owner.generation,seq,event_id,props){
                                let _=store.apply_delta_if(key,SessionDelta::NativeExtPatched{patch:json!({"openCodeVoiceScope":cycle})},|s|s.is_some_and(|s|owns(s)&&s.native_ext["openCodeVoiceScope"]==prior));
                            }
                        }
                        return;
                    }
                    let (kind,status)=match kind{"session.execution.succeeded"=>("completed","COMPLETED"),"session.execution.failed"=>("failed","FAILED"),"session.execution.interrupted"=>("cancelled","CANCELLED"),_=>return};
                    // Read terminal sequence/cycle and selected summary together.
                    // No native event or unrelated message data leaves the lock.
                    let Some((counter,cycle,prompt_id,summary))=store.inspect_snapshot(key,|s|{
                        runtime_matches(s).then(||observe_voice_terminal(s,&owner.generation,seq)).flatten()
                    }).flatten().filter(|_|owner_current())else{return};
                    let receipt=json!({"turnId":event_id,"status":status,"summary":summary,"runtimeId":runtime,"generation":owner.generation,"voicePromptId":prompt_id,"voiceExecutionId":cycle["executionId"]});
                    let _=store.apply_delta_if(key,SessionDelta::NativeExtPatched{patch:json!({"openCodeTerminal":{"kind":kind,"counter":counter,"executionId":event_id,"generation":owner.generation,"seq":seq},"openCodeVoiceScope":Value::Null,"teamTurnReceipt":receipt})},|current|current.is_some_and(|s|owns(s)&&s.native_ext["openCodeVoiceScope"]==cycle&&!(s.native_ext["openCodeTerminal"]["generation"]==owner.generation.as_str()&&s.native_ext["openCodeTerminal"]["seq"].as_u64().is_some_and(|old|seq<=old))));

                }
            };
            let url = format!("http://127.0.0.1:{port}/api/event");
            const MAX_SSE_BUFFER_BYTES: usize = 16 * 1024 * 1024;
            const MAX_UNOWNED_RECONNECT_ATTEMPTS: u32 = 8;
            let mut attempt: u32 = 0;
            let mut subscribed = false;
            loop {
                let mut saw_shutdown = false;
                let mut connected_ok = false;
                let usage_opened_at = now_ms();
                let req = client
                    .get(&url)
                    .basic_auth(&auth.username, Some(&auth.password))
                    .header("accept", "text/event-stream")
                    .header("accept-encoding", "gzip");
                match req.send().await {
                    Ok(resp) if !resp.status().is_success() => {
                        let status = resp.status();
                        eprintln!("[agclio:opencode] SSE bridge rejected with HTTP {status}");
                        if status == reqwest::StatusCode::UNAUTHORIZED || status == reqwest::StatusCode::FORBIDDEN {
                            break;
                        }
                    }
                    Ok(resp) => {
                        let _ = ready_tx.send_replace(true);
                        connected_ok = true;
                        attempt = 0;
                        let is_gzip = resp
                            .headers()
                            .get(reqwest::header::CONTENT_ENCODING)
                            .and_then(|v| v.to_str().ok())
                            .is_some_and(|v| v.to_ascii_lowercase().contains("gzip"));
                        let mut gz_decoder = is_gzip.then(|| flate2::write::GzDecoder::new(Vec::<u8>::new()));
                        let mut stream = resp.bytes_stream();
                        let (mut buf, mut data_buf, mut last_sse_warn) = (Vec::new(), Vec::new(), None::<std::time::Instant>);
                        let recover = subscribed;
                        subscribed = true;
                        let recovery = async {
                            if recover {
                                recovery::reconcile(&store, &proxy, &owners, &key, &client, &auth).await;
                            }
                        };
                        tokio::pin!(recovery);
                        let mut recovering = recover;
                        let mut usage = usage_capture::Capture::open(&proxy,&profile,generation.as_deref(),usage_opened_at);
                        loop {
                            let chunk = tokio::select! {
                                chunk = stream.next() => chunk,
                                _ = &mut recovery, if recovering => {
                                    recovering = false;
                                    continue;
                                }
                            };
                            let Some(Ok(chunk)) = chunk else { break; };

                            let decoded_chunk: Vec<u8>;
                            let bytes: &[u8] = if let Some(decoder) = gz_decoder.as_mut() {
                                if decoder.write_all(&chunk).is_err() || decoder.flush().is_err() {
                                    eprintln!("[agclio:opencode] SSE gzip decode failed; closing stream");
                                    break;
                                }
                                decoded_chunk = std::mem::take(decoder.get_mut());
                                &decoded_chunk
                            } else {
                                &chunk
                            };
                            if buf.len().saturating_add(bytes.len()) > MAX_SSE_BUFFER_BYTES {
                                if last_sse_warn.is_none_or(|t| t.elapsed() >= Duration::from_secs(30)) { eprintln!("[agclio:opencode] SSE line buffer exceeded limit; dropping frame"); last_sse_warn = Some(std::time::Instant::now()); }
                                buf.clear();
                                data_buf.clear();
                                usage_capture::gap(&mut usage);
                                continue;
                            }
                            // HTTP chunks can split UTF-8; parse only complete SSE lines.
                            let scan_from = buf.len();
                            buf.extend_from_slice(bytes);
                            let mut consumed = 0;
                            for pos in memchr::memchr_iter(b'\n', &buf[scan_from..]) {
                                let end = scan_from + pos;
                                let line = &buf[consumed..end];
                                consumed = end + 1;
                                if line.iter().all(|&b| b == b'\r') {
                                    if !data_buf.is_empty() {
                                        if let Ok(ev) = serde_json::from_slice::<Value>(&data_buf) {
                                            if ev["type"].as_str() == Some("location.shutdown") {
                                                saw_shutdown = true;
                                            }
                                            let observed_at = now_ms();
                                            project(&ev);
                                            usage_capture::collect_owned(&mut usage,&proxy,&owners,&store,&ev,observed_at).await;
                                        } else { usage_capture::gap(&mut usage); }
                                        data_buf.clear();
                                    }
                                } else if let Some(data) = line.strip_prefix(b"data:") {
                                    let data = std::str::from_utf8(data)
                                        .map_or(data, |text| text.trim().as_bytes());
                                    if data_buf.len().saturating_add(data.len()) > MAX_SSE_BUFFER_BYTES {
                                        if last_sse_warn.is_none_or(|t| t.elapsed() >= Duration::from_secs(30)) { eprintln!("[agclio:opencode] SSE data frame exceeded limit; dropping frame"); last_sse_warn = Some(std::time::Instant::now()); }
                                        data_buf.clear();
                                        usage_capture::gap(&mut usage);
                                        continue;
                                    }
                                    if !data_buf.is_empty() {
                                        data_buf.push(b'\n');
                                    }
                                    data_buf.extend_from_slice(data);
                                }
                            }
                            buf.drain(..consumed);
                        }
                    }
                    Err(_) => {}
                }
                // A disconnected HTTP feed has no native cursor replay. Do not
                // let the old connection's readiness release a new prompt.
                let _ = ready_tx.send_replace(false);
                if saw_shutdown {
                    break;
                }
                if let Some(gen_id) = generation.as_ref() {
                    let still_live = proxy.resolve_upstream_auth(Some(gen_id)).is_some();
                    if !still_live {
                        owners.lock().unwrap().retain(|_, o| &o.generation != gen_id);
                        break;
                    }
                    let still_owned = owners.lock().unwrap().values().any(|o| &o.generation == gen_id);
                    if !still_owned && inventory_events.receiver_count()==0 {
                        break;
                    }
                }
                attempt = attempt.saturating_add(1);
                if generation.is_none() && attempt > MAX_UNOWNED_RECONNECT_ATTEMPTS {
                    break;
                }
                let backoff_secs = if connected_ok { 1 } else { 1u64 << (attempt - 1).min(4) };
                tokio::time::sleep(Duration::from_secs(backoff_secs)).await;
            }
            attached.lock().unwrap().remove(&key);
        });
        ready_rx
    }
}

#[cfg(test)]
mod voice_observation_tests {
    use super::*;

    #[test]
    fn durable_voice_cycle_replay_and_single_prompt_summary() {
        let mut cycle=advance_voice_scope(&Value::Null,"session.execution.started","g",1,"exec",&json!({})).unwrap();
        assert!(advance_voice_scope(&cycle,"session.execution.started","g",1,"duplicate",&json!({})).is_none());
        assert!(advance_voice_scope(&cycle,"session.step.started","old",2,"step",&json!({"assistantMessageID":"wrong"})).is_none());
        cycle=advance_voice_scope(&cycle,"session.inbox.delivered","g",2,"prompt-event",&json!({"inboxID":"prompt"})).unwrap();
        cycle=advance_voice_scope(&cycle,"session.step.started","g",3,"step-event",&json!({"assistantMessageID":"reply-a"})).unwrap();
        assert!(advance_voice_scope(&cycle,"session.step.started","g",3,"replay",&json!({"assistantMessageID":"wrong"})).is_none());
        cycle=advance_voice_scope(&cycle,"session.step.started","g",4,"step-event",&json!({"assistantMessageID":"reply-a"})).unwrap();
        cycle=advance_voice_scope(&cycle,"session.step.started","g",5,"step-event",&json!({"assistantMessageID":"reply-b"})).unwrap();
        assert_eq!(cycle["assistants"],json!(["reply-a","reply-b"]));
        let key=SessionKey::validated("default",ProviderId::Opencode,"voice").unwrap();
        let mut snapshot=SessionSnapshot::empty(key);
        snapshot.messages=(0..10_000).map(|i|serde_json::from_value(json!({
            "id":format!("old-{i}"),"role":"assistant","text":"not part of voice cycle"
        })).unwrap()).collect();
        for (id,text) in [("reply-b","second in ids, first in history"),("reply-a","first in ids, second in history")] {
            snapshot.messages.push(serde_json::from_value(json!({"id":id,"role":"assistant","text":text})).unwrap());
        }
        snapshot.native_ext=json!({"openCodeVoiceScope":cycle,"openCodeTerminal":{"generation":"g","seq":3,"counter":4}});
        let (counter, observed, prompt, summary)=observe_voice_terminal(&snapshot,"g",6).unwrap();
        assert_eq!(counter,5);
        assert_eq!(observed,cycle);
        assert_eq!(prompt.as_deref(),Some("prompt"));
        assert_eq!(summary.as_deref(),Some("second in ids, first in history\n\nfirst in ids, second in history"));
        assert!(observe_voice_terminal(&snapshot,"g",3).is_none());
        let (_,_,prompt,summary)=observe_voice_terminal(&snapshot,"old",6).unwrap();
        assert!(prompt.is_none()&&summary.is_none());
        snapshot.native_ext["openCodeVoiceScope"]["prompts"]=json!(["prompt","another"]);
        let (_,_,prompt,summary)=observe_voice_terminal(&snapshot,"g",6).unwrap();
        assert!(prompt.is_none()&&summary.is_none());
    }
}
