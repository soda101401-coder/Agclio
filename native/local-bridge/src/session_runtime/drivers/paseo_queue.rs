//! Native Paseo agent.queue collection; connection-local subscription and exact sequence.
use super::*;
use std::collections::BTreeMap;
fn current(s:&SessionSnapshot,id:&str)->bool{s.native_ext["paseoQueueSubscription"].as_str()==Some(id)}
pub(super) fn invalidate(store:&SessionStore,key:&SessionKey,id:&str){
    let _=store.apply_delta_if(key,SessionDelta::NativeExtPatched{patch:json!({"paseoQueueRows":null,"paseoQueueEpoch":null,"paseoQueueSeq":null,"paseoQueueHeld":null})},|s|s.is_some_and(|s|current(s,id)));
}
fn normalize(item:&Value)->Option<(String,Value)>{
    let version=item["seq"].as_u64()?;let v=&item["value"];let id=v["id"].as_str().filter(|s|!s.is_empty())?;
    let order=v["seq"].as_u64()?;let state=v["state"].as_str().filter(|s|matches!(*s,"queued"|"dispatching"))?;
    Some((id.to_owned(),json!({"id":id,"version":version,"order":order,"state":state,"text":v["text"].as_str()?,"held":v["held"].as_bool()?,"attachmentCount":v["attachments"].as_array().map_or(0,Vec::len)})))
}
fn rows(data:&Value)->Option<BTreeMap<String,Value>>{
    let mut out=BTreeMap::new();for item in data.as_array()?{let (id,row)=normalize(item)?;if out.insert(id,row).is_some(){return None;}}Some(out)
}
fn publish(store:&SessionStore,key:&SessionKey,id:&str,epoch:&str,seq:u64,held:bool,rows:BTreeMap<String,Value>){
    let mut values:Vec<_>=rows.into_values().collect();values.sort_by_key(|v|v["order"].as_u64().unwrap_or(0));
    let _=store.apply_delta_if(key,SessionDelta::NativeExtPatched{patch:json!({"paseoQueueRows":values,"paseoQueueEpoch":epoch,"paseoQueueSeq":seq,"paseoQueueHeld":held})},|s|s.is_some_and(|s|current(s,id)));
}
pub(super) fn observe(store:&SessionStore,key:&SessionKey,id:&str,msg:&Value)->bool{
    let p=&msg["payload"];if p["subscriptionId"].as_str()!=Some(id){return false;}
    let Some(s)=store.snapshot(key).filter(|s|current(s,id))else{return false};
    let bad=||{invalidate(store,key,id);true};
    match msg["type"].as_str(){
        Some("agent.queue.sync.response")=>{
            if !p["error"].is_null(){invalidate(store,key,id);return false;}
            let (Some(epoch),Some(seq),Some(held),Some(items))=(p["sync"]["epoch"].as_str(),p["sync"]["headSeq"].as_u64(),p["snapshot"]["meta"]["held"].as_bool(),rows(&p["snapshot"]["items"]))else{return bad()};
            if p["sync"]["mode"]!="snapshot"{return bad();}
            publish(store,key,id,epoch,seq,held,items);false
        },
        Some("agent.queue.update")=>{
            let (Some(epoch),Some(seq),Some(previous))=(p["epoch"].as_str(),p["seq"].as_u64(),p["prevSeq"].as_u64())else{return bad()};
            if s.native_ext["paseoQueueEpoch"].as_str()!=Some(epoch){return bad();}
            let Some(head)=s.native_ext["paseoQueueSeq"].as_u64()else{return bad()};
            if seq<=head{return false;}if previous!=head{return bad();}
            let Some(old)=s.native_ext["paseoQueueRows"].as_array()else{return bad();};let mut items=old.iter().filter_map(|v|v["id"].as_str().map(|k|(k.to_owned(),v.clone()))).collect::<BTreeMap<_,_>>();
            let event=&p["event"];let Some(new)=rows(&event["upserts"])else{return bad();};let Some(removals)=event["removals"].as_array()else{return bad();};
            for (k,v) in new{if items.get(&k).is_none_or(|old|old["version"].as_u64()<=v["version"].as_u64()){items.insert(k,v);}}
            for rm in removals{let (Some(k),Some(ver))=(rm["id"].as_str(),rm["seq"].as_u64())else{return bad();};if items.get(k).is_some_and(|v|v["version"].as_u64().is_some_and(|old|old<=ver)){items.remove(k);}}
            let held=event["meta"]["held"].as_bool().or_else(||s.native_ext["paseoQueueHeld"].as_bool()).unwrap_or(false);
            publish(store,key,id,epoch,seq,held,items);false
        },_=>false
    }
}
pub(super) fn watch(conn:&Arc<Connection>,store:SessionStore,key:SessionKey){
    let id=conn.queue_id.clone();
    store.apply_delta(&key,SessionDelta::NativeExtPatched{patch:json!({"paseoQueueSubscription":id,"paseoQueueRows":null,"paseoQueueEpoch":null,"paseoQueueSeq":null,"paseoQueueHeld":null})});
    let Some(id)=id else{return;};let conn=Arc::downgrade(conn);
    tokio::spawn(async move{loop{
        let Some(c)=conn.upgrade().filter(|c|c.live())else{return;};
        if !store.inspect_snapshot(&key,|s|current(s,&id)).unwrap_or(false){return;}
        let wake=c.queue_wakeup.clone();let _=c.call(request("agent.queue.sync.request","agent.queue.sync.response",json!({"args":{"agentId":key.conversation_id},"subscribe":{"subscriptionId":id}})),REQUEST_TIMEOUT).await;
        drop(c);while tokio::time::timeout(Duration::from_secs(30),wake.notified()).await.is_err(){if !conn.upgrade().is_some_and(|c|c.live()){return;}}
    }});
}
#[cfg(test)]mod tests{use super::*;
 #[test]fn collection_snapshot_changes_and_gap_are_scoped(){let store=SessionStore::default();let key=SessionKey::validated("work",ProviderId::Paseo,"a").unwrap();store.apply_delta(&key,SessionDelta::NativeExtPatched{patch:json!({"paseoQueueSubscription":"s"})});
 let item=json!({"seq":1,"value":{"id":"m","seq":1,"state":"queued","text":"hi","held":false}});
 assert!(!observe(&store,&key,"s",&json!({"type":"agent.queue.sync.response","payload":{"subscriptionId":"s","error":null,"sync":{"mode":"snapshot","epoch":"e","headSeq":1},"snapshot":{"items":[item],"meta":{"held":false}}}})));assert_eq!(store.snapshot(&key).unwrap().canonical_meta.queued_items.len(),1);
 assert!(!observe(&store,&key,"s",&json!({"type":"agent.queue.update","payload":{"subscriptionId":"other","epoch":"e","prevSeq":1,"seq":2,"event":{"upserts":[],"removals":[{"id":"m","seq":2}]}}})));assert_eq!(store.snapshot(&key).unwrap().canonical_meta.queued_items.len(),1);
 assert!(observe(&store,&key,"s",&json!({"type":"agent.queue.update","payload":{"subscriptionId":"s","epoch":"e","prevSeq":7,"seq":8,"event":{"upserts":[],"removals":[]}}})));assert!(!store.snapshot(&key).unwrap().canonical_meta.queue_details_complete);
 }
}
