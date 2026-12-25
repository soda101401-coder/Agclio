//! Scoped application voice-turn receipts over the existing SessionStore and native driver. No provider-side voice protocol here.
use super::{SessionRuntime,driver::{DriverContext,DriverError},types::{SessionKey,SessionSnapshot,RunPhase},store::SessionStore,transport_context,err_response};
use axum::{extract::{Query,State},http::HeaderMap,response::{IntoResponse,Response},Json};
use serde::Deserialize;use serde_json::{json,Value};use std::{collections::{HashMap,HashSet},sync::{Arc,Mutex},time::{Duration,Instant}};
const TTL:Duration=Duration::from_secs(300);
#[derive(Clone,Default)]pub(crate) struct VoiceTurns{inner:Arc<Mutex<HashMap<(String,String),Record>>>}
#[derive(Clone)]struct Record{scheduled:bool,reserved:bool,key:Option<SessionKey>,ctx:Option<DriverContext>,initial_ids:HashSet<String>,initial_revision:u64,owner:Option<Value>,native_turn_id:Option<String>,observed_active_id:Option<String>,initial_receipt:Value,initial_prompt:bool,prompt_id:Option<String>,accepted:bool,started:bool,cancel_requested:bool,terminal:Option<String>,error:Option<String>,text:String,revision:u64,expires:Instant}
impl Record{fn pending()->Self{Self{scheduled:false,reserved:false,key:None,ctx:None,initial_ids:HashSet::new(),initial_revision:0,owner:None,native_turn_id:None,observed_active_id:None,initial_receipt:Value::Null,initial_prompt:false,prompt_id:None,accepted:false,started:false,cancel_requested:false,terminal:None,error:None,text:String::new(),revision:0,expires:Instant::now()+TTL}}
 fn finish(&mut self,state:&str,error:Option<String>){self.terminal=Some(state.into());self.error=error;self.expires=Instant::now()+if self.scheduled{Duration::from_secs(1800)}else{TTL};}
 fn reply(&self)->Value{json!({"success":true,"phase":self.terminal.as_deref().unwrap_or(if self.cancel_requested{"cancelling"}else if self.started{"running"}else{"pending"}),"conversationId":self.key.as_ref().map(|k|&k.conversation_id),"turnId":self.native_turn_id,"text":self.text,"revision":self.revision,"error":self.error,"terminal":self.terminal.is_some()})}
 fn can_cancel(&self,s:&SessionSnapshot)->bool{
   if self.terminal.is_some()||!self.accepted||!self.cancel_requested||self.owner.as_ref()!=Some(&owner(s))||!active(s.run_state.phase){return false;}
   self.owns_active(s)
 }
 fn owns_active(&self,s:&SessionSnapshot)->bool{
   use super::types::ProviderId;
   let active_id=s.run_state.active_turn_id.as_deref();
   match s.key.provider{
     ProviderId::Agy=>{
       let Some(id)=self.native_turn_id.as_deref()else{return false;};
       active_id==Some(id)||s.messages.iter().rev().find(|m|m.role=="user").is_some_and(|m|m.meta["clientMessageId"].as_str()==Some(id)||m.meta["tags"].as_array().is_some_and(|tags|tags.iter().any(|tag|tag.as_str().and_then(|t|t.strip_prefix("client_msg:"))==Some(id))))
     },
     ProviderId::Opencode=>{let scope=&s.native_ext["openCodeVoiceScope"];self.prompt_id.as_deref().is_some_and(|id|scope["prompts"].as_array().is_some_and(|a|a.len()==1&&a[0].as_str()==Some(id)))&&self.ctx.as_ref().and_then(|c|c.opencode_generation.as_deref())==scope["generation"].as_str()&&scope["executionId"].is_string()},
     _=>self.native_turn_id.as_deref().is_some_and(|id|active_id==Some(id)),
   }
 }
 fn observe(&mut self,store:&SessionStore){
  if self.terminal.is_some(){return;}if self.expires<=Instant::now(){self.finish("unconfirmed",Some("Voice turn did not produce a terminal native receipt".into()));return;}
  if !self.accepted{return;}
  let Some(snap)=self.key.as_ref().and_then(|key|store.snapshot(key))else{self.finish("unconfirmed",Some("Voice session disappeared".into()));return;};
  if self.owner.as_ref()!=Some(&owner(&snap)){self.finish("unconfirmed",Some("Original voice session owner changed".into()));return;}
  self.revision=snap.revision;
  let receipt=&snap.native_ext["teamTurnReceipt"];
  use super::types::ProviderId;
  if matches!(snap.key.provider,ProviderId::Dsh|ProviderId::Paseo){
    if let Some(prompt)=self.prompt_id.as_deref(){
      if let Some(row)=snap.messages.iter().find(|m|m.role=="user"&&(if snap.key.provider==ProviderId::Dsh{m.meta["data"]["source"]["rpcId"].as_str()==Some(prompt)}else{m.id==prompt||m.meta["clientMessageId"].as_str()==Some(prompt)})){
       if row.meta["rejected"]==true{self.finish("failed",Some("Native prompt was rejected".into()));return;}
       if let Some(turn)=row.turn_id.as_deref(){if self.native_turn_id.as_deref().is_some_and(|old|old!=turn){self.finish("unconfirmed",Some("Native prompt changed turn identity".into()));return;}self.native_turn_id=Some(turn.to_owned());}
      }
    }
  }
  if snap.key.provider==ProviderId::Opencode&&self.prompt_id.as_deref().is_some_and(|id|receipt["voicePromptId"].as_str()==Some(id))&&receipt_matches_owner(&snap,receipt,self.ctx.as_ref())&&receipt!=&self.initial_receipt{
   self.native_turn_id=receipt["turnId"].as_str().map(str::to_owned);
  }
  let receipt_id=receipt["turnId"].as_str();
  let matching_receipt=self.native_turn_id.as_deref().is_some_and(|id|receipt_id==Some(id))&&receipt!=&self.initial_receipt&&receipt_matches_owner(&snap,receipt,self.ctx.as_ref());
  if active(snap.run_state.phase)&&snap.revision>self.initial_revision{
    if self.owns_active(&snap){self.started=true;self.observed_active_id=snap.run_state.active_turn_id.clone();}
    else if self.started&&!matching_receipt&&!matches!(snap.key.provider,ProviderId::Agy|ProviderId::Opencode)&&snap.run_state.active_turn_id.is_some(){self.finish("unconfirmed",Some("Native active turn changed".into()));return;}
  }

  if snap.key.provider==ProviderId::Paseo{
    let Some(id)=self.native_turn_id.as_deref()else{return;};
    if snap.native_ext["lastSettledTurnId"].as_str()==Some(id)&&!active(snap.run_state.phase){
     self.text=snap.messages.iter().filter(|m|m.role=="assistant"&&!m.streaming&&m.turn_id.as_deref()==Some(id)).map(|m|m.text.as_str()).collect::<Vec<_>>().join("\n\n");
     let terminal=&snap.native_ext["paseoTerminal"];
     let phase=if terminal["turnId"].as_str()==Some(id){match terminal["status"].as_str(){Some("turn_failed")=>"failed",Some("turn_canceled")=>"cancelled",Some("turn_completed")=>"completed",_=>"unconfirmed"}}
     else if snap.run_state.phase==RunPhase::Error{"failed"}else if !self.text.is_empty()&&!self.cancel_requested{"completed"}else{"unconfirmed"};
     self.finish(phase,snap.run_state.error.clone());
    }return;
  }
  if matching_receipt {
   if let Some(text)=receipt["summary"].as_str(){self.text=text.to_owned();}
   if let Some(id)=self.native_turn_id.as_deref(){let text=snap.messages.iter().filter(|m|m.role=="assistant"&&!self.initial_ids.contains(&m.id)&&m.turn_id.as_deref()==Some(id)).map(|m|m.text.as_str()).collect::<Vec<_>>().join("\n\n");if !text.is_empty(){self.text=text;}}
   let status=match receipt["status"].as_str(){Some("COMPLETED")=>"completed",Some("CANCELLED")=>"cancelled",Some("FAILED")=>"failed",_=>return};self.finish(status,snap.run_state.error.clone());return;
  }
  if let Some(id)=self.native_turn_id.as_deref(){
   let text=snap.messages.iter().filter(|m|m.role=="assistant"&&!self.initial_ids.contains(&m.id)&&m.turn_id.as_deref()==Some(id)).map(|m|m.text.as_str()).collect::<Vec<_>>().join("\n\n");if !text.is_empty(){self.text=text;}
   let same_active=self.observed_active_id.as_deref()==Some(id);
   if same_active&&snap.revision>self.initial_revision&&!active(snap.run_state.phase){
    if snap.run_state.phase==RunPhase::Error{self.finish("failed",snap.run_state.error.clone());}
    else if snap.run_state.phase==RunPhase::Idle&&!self.text.is_empty(){self.finish(if self.cancel_requested{"unconfirmed"}else{"completed"},None);}
   }
  }
 }
}
fn active(phase:RunPhase)->bool{matches!(phase,RunPhase::Starting|RunPhase::Running|RunPhase::WaitingApproval|RunPhase::Cancelling)}
pub(super) fn owner(s:&SessionSnapshot)->Value{json!({"epoch":s.bridge_epoch,"runtime":s.canonical_meta.runtime_id,"codex":s.native_ext["codexOwner"],"claude":s.native_ext["claudeOwner"],"agy":s.native_ext["agyHub"],"openCodeRuntimeId":s.native_ext["openCodeRuntimeId"],"dsh":s.native_ext["dshOwner"],"acp":s.native_ext["executionId"],"paseo":s.native_ext["paseoOwner"]})}
fn receipt_matches_owner(s:&SessionSnapshot,r:&Value,ctx:Option<&DriverContext>)->bool{
 let Some(ctx)=ctx else{return false};let runtime=ctx.runtime_id.as_deref().or(s.canonical_meta.runtime_id.as_deref());
 if r["runtimeId"].as_str()!=runtime{return false;}
 let generation=r["generation"].as_str().map(str::to_owned).or_else(||r["generation"].as_u64().map(|n|n.to_string()));
 use super::types::ProviderId::*;
 match s.key.provider {
  Acp=>ctx.instance_id.is_some()&&r["executionId"].as_str()==ctx.instance_id.as_deref(),
  Codex=>ctx.codex_generation.is_some()&&generation==ctx.codex_generation.map(|n|n.to_string()),
  Claude|Agy=>ctx.team_generation.is_some()&&generation==ctx.team_generation.map(|n|n.to_string()),
  Opencode=>ctx.opencode_generation.is_some()&&generation==ctx.opencode_generation,
  Dsh=>ctx.instance_id.is_some()&&generation==ctx.instance_id,
  _=>false,
 }
}
fn same_pin(a:&DriverContext,b:&DriverContext)->bool{a.profile==b.profile&&a.runtime_id==b.runtime_id&&a.instance_id==b.instance_id&&a.codex_generation==b.codex_generation&&a.opencode_generation==b.opencode_generation&&a.team_generation==b.team_generation}

fn valid(id:&str)->bool{id.len()==36&&id.bytes().all(|b|b.is_ascii_hexdigit()||b==b'-')}
pub(super) fn take_tracked(params:&mut Value,host:bool)->Result<Option<String>,DriverError>{
 let voice=params.as_object_mut().and_then(|m|m.remove("agclioVoiceTxn"));
 let task=params.as_object_mut().and_then(|m|m.remove("agclioScheduledTxn"));
 if task.is_some()&&(!host||voice.is_some()){return Err(DriverError::bad_request("Invalid scheduled transaction authority"));}
 match task.or(voice){None=>Ok(None),Some(v)=>v.as_str().filter(|id|valid(id)).map(|id|Some(id.to_owned())).ok_or_else(||DriverError::bad_request("Invalid tracked transaction ID"))}
}

impl VoiceTurns{
 // The Android ledger owns occurrence IDs. Reserve once before native create, so
 // neither a retried HTTP request nor a late caller can launch another session.
 pub(super) fn reserve_scheduled(&self,ctx:&DriverContext,id:&str,limit:Duration)->Result<(),DriverError>{
  if !valid(id){return Err(DriverError::bad_request("Invalid scheduled run ID"));}
  let mut map=self.records();map.retain(|_,r|r.expires>Instant::now());
  let key=(ctx.profile.clone(),id.to_owned());
  if map.contains_key(&key){return Err(DriverError::conflict("Scheduled run already admitted"));}
  if map.len()>=256{return Err(DriverError::unavailable("Tracked turn capacity reached"));}
  let mut r=Record::pending();r.scheduled=true;r.reserved=true;r.ctx=Some(ctx.clone());r.expires=Instant::now()+limit+Duration::from_secs(30);map.insert(key,r);Ok(())
 }
 fn take_reservation(map:&mut HashMap<(String,String),Record>,key:&(String,String),ctx:&DriverContext)->Result<Record,DriverError>{
  if let Some(r)=map.get(key){
   if !r.scheduled||!r.reserved||r.terminal.is_some()||r.ctx.as_ref().is_none_or(|c|c.profile!=ctx.profile||c.runtime_id!=ctx.runtime_id){return Err(DriverError::conflict("Tracked transaction already admitted or released"));}
   let mut r=map.remove(key).expect("reservation exists");r.reserved=false;Ok(r)
  }else{if map.len()>=256{return Err(DriverError::unavailable("Tracked turn capacity reached"));}Ok(Record::pending())}
 }
 pub(super) fn cancel_before_admission(&self,profile:&str,id:&str)->Result<(),DriverError>{
  if !valid(id){return Err(DriverError::bad_request("Invalid scheduled run"));}
  let mut map=self.records();map.retain(|_,r|r.expires>Instant::now());
  let key=(profile.into(),id.into());
  if let Some(r)=map.get(&key){if !r.scheduled{return Err(DriverError::conflict("Not a scheduled transaction"));}return Ok(());}
  if map.len()>=256{return Err(DriverError::unavailable("Tracked turn capacity reached"));}
  let mut r=Record::pending();r.scheduled=true;r.finish("cancelled",None);map.insert(key,r);Ok(())
 }
 pub(super) fn is_scheduled(&self,profile:&str,id:&str)->bool{self.records().get(&(profile.into(),id.into())).is_some_and(|r|r.scheduled)}
 pub(super) fn scheduled_receipt(&self,store:&SessionStore,profile:&str,id:&str)->Value{self.read(store,profile,id).0}
 pub(super) fn scheduled_unknown(&self,profile:&str,id:&str,why:&str){if let Some(r)=self.records().get_mut(&(profile.into(),id.into())){if r.scheduled&&r.terminal.is_none(){r.finish("unconfirmed",Some(why.into()));}}}
 pub(super) async fn stop_scheduled(&self,rt:&SessionRuntime,profile:&str,id:&str){
  if let Some((key,_,_))=self.mark_cancel(&rt.store,profile,id){let _guard=rt.lock_session(&key).await;self.cancel_exact(rt,&key,id).await;}
 }
 pub(super) fn bind_created(&self,snapshot:&SessionSnapshot,id:&str,pinned:&DriverContext){if let Some(r)=self.records().get_mut(&(snapshot.key.profile.clone(),id.to_owned())){if r.terminal.is_none(){r.owner=Some(owner(snapshot));r.ctx=Some(pinned.clone());r.key=Some(snapshot.key.clone());}}}
 pub(super) async fn cancel_exact(&self,rt:&SessionRuntime,key:&SessionKey,id:&str){
  let original=self.records().get(&(key.profile.clone(),id.to_owned())).and_then(|r|r.ctx.clone());let Some(original)=original else{return};
  let Ok(driver)=rt.driver(key.provider)else{return};let Ok(pinned)=driver.pin_voice_owner(&original,key,&Value::Null).await else{return};if !same_pin(&original,&pinned){return;}
  self.read(&rt.store,&key.profile,id);
  let allowed=rt.store.snapshot(key).is_some_and(|s|self.records().get(&(key.profile.clone(),id.to_owned())).is_some_and(|r|r.can_cancel(&s)));
  if allowed{let _=driver.cancel_turn(&pinned,key).await;}
 }
 fn records(&self)->std::sync::MutexGuard<'_,HashMap<(String,String),Record>>{self.inner.lock().unwrap_or_else(|e|e.into_inner())}
 pub(super) fn admit_send(&self,store:&SessionStore,key:&SessionKey,txn:Option<&str>,ctx:&DriverContext)->Result<(),DriverError>{
  let mut map=self.records();for (_,record) in map.iter_mut().filter(|(_,r)|r.key.as_ref()==Some(key)){record.observe(store);if record.terminal.is_none(){if record.scheduled{return Err(DriverError::conflict("Scheduled task owns this native turn"));}if txn.is_none(){record.finish("released",None);}else{return Err(DriverError::conflict("This conversation already owns an immediate voice turn"));}}}
  let Some(txn)=txn else{return Ok(())};let snap=store.snapshot(key).ok_or_else(||DriverError::conflict("Open the original conversation before starting voice"))?;if active(snap.run_state.phase)||snap.canonical_meta.queued_count!=0{return Err(DriverError::conflict("Voice turns must be immediate, not queued"));}
  let id=(key.profile.clone(),txn.to_owned());map.retain(|_,r|r.expires>Instant::now());let mut r=Self::take_reservation(&mut map,&id,ctx)?;r.key=Some(key.clone());r.ctx=Some(ctx.clone());r.owner=Some(owner(&snap));if key.provider==super::types::ProviderId::Paseo{r.prompt_id=Some(txn.to_owned());}r.initial_receipt=snap.native_ext["teamTurnReceipt"].clone();r.initial_revision=snap.revision;r.initial_ids=snap.messages.iter().map(|m|m.id.clone()).collect();map.insert(id,r);Ok(())
 }
 pub(super) fn admit_create(&self,ctx:&DriverContext,txn:Option<&str>)->Result<(),DriverError>{let Some(txn)=txn else{return Ok(())};let mut map=self.records();map.retain(|_,r|r.expires>Instant::now());let id=(ctx.profile.clone(),txn.into());let mut r=Self::take_reservation(&mut map,&id,ctx)?;r.ctx=Some(ctx.clone());r.initial_prompt=true;r.prompt_id=Some(txn.to_owned());map.insert(id,r);Ok(())}
 pub(super) fn allow_dispatch(&self,profile:&str,txn:Option<&str>)->bool{txn.is_none_or(|id|self.records().get_mut(&(profile.into(),id.into())).is_some_and(|r|{if r.cancel_requested&&r.terminal.is_none(){r.finish("cancelled",None);}r.terminal.is_none()}))}
 pub(super) fn fail(&self,profile:&str,txn:Option<&str>,error:impl Into<String>){if let Some(txn)=txn{if let Some(r)=self.records().get_mut(&(profile.into(),txn.into())){if r.terminal.is_none(){r.finish("failed",Some(error.into()));}}}}
 pub(super) fn accept(&self,store:&SessionStore,txn:Option<&str>,key:&SessionKey,receipt:&Value)->bool{
  let Some(txn)=txn else{return false};let mut map=self.records();let Some(r)=map.get_mut(&(key.profile.clone(),txn.into()))else{return false};if r.terminal.is_some(){return r.cancel_requested;}
  r.key=Some(key.clone());r.accepted=true;let Some(s)=store.snapshot(key)else{r.finish("unconfirmed",Some("Native voice dispatch has no session snapshot".into()));return false;};
  if r.owner.as_ref()!=Some(&owner(&s)){r.finish("unconfirmed",Some("Voice dispatch native owner changed".into()));return false;}
  r.revision=s.revision;
  r.native_turn_id=receipt["turnId"].as_str().or_else(||receipt["result"]["turn"]["id"].as_str()).or_else(||receipt["uuid"].as_str()).or_else(||receipt["clientMessageId"].as_str()).map(str::to_owned);
  if key.provider==super::types::ProviderId::Dsh {r.prompt_id=receipt["requestId"].as_str().map(str::to_owned);r.native_turn_id=None;}
  if key.provider==super::types::ProviderId::Opencode {let native=receipt.get("data").unwrap_or(receipt);if native["sessionID"].as_str()==Some(key.conversation_id.as_str())&&native["type"]=="user"{r.prompt_id=native["id"].as_str().map(str::to_owned);}}
  // Exact native initial timeline row binds Paseo's actual turn.

  if receipt["queued"]==true||receipt["disposition"]=="queued"||receipt["disposition"]=="turn_queued"{r.finish("unconfirmed",Some("Voice turn was queued by the native provider, not dispatched immediately".into()));return false;}
  r.observe(store);r.cancel_requested&&r.terminal.is_none()
 }
 fn read(&self,store:&SessionStore,profile:&str,id:&str)->(Value,Option<SessionKey>){let mut map=self.records();if let Some(r)=map.get_mut(&(profile.into(),id.into())){r.observe(store);(r.reply(),r.key.clone())}else{(json!({"success":true,"phase":"missing","revision":0,"terminal":false}),None)}}
 fn mark_cancel(&self,store:&SessionStore,profile:&str,id:&str)->Option<(SessionKey,DriverContext,Value)>{let mut map=self.records();map.retain(|_,r|r.expires>Instant::now());if map.len()>=256&&!map.contains_key(&(profile.into(),id.into())){return None;}let r=map.entry((profile.into(),id.into())).or_insert_with(Record::pending);r.observe(store);if r.terminal.is_some(){return None;}r.cancel_requested=true;
  if !r.accepted {if r.ctx.is_none(){r.finish("cancelled",None);}return None;}
  Some((r.key.clone()?,r.ctx.clone()?,r.owner.clone()?))
 }
 fn release(&self,profile:&str,id:&str){let mut map=self.records();map.retain(|_,r|r.expires>Instant::now());if map.len()>=256&&!map.contains_key(&(profile.into(),id.into())){return;}let r=map.entry((profile.into(),id.into())).or_insert_with(Record::pending);if r.terminal.is_none(){r.finish("released",None);}}
}
#[derive(Deserialize)]#[serde(rename_all="camelCase")]pub(super) struct TurnQuery{transaction_id:String,profile:Option<String>,after_revision:Option<u64>}
#[derive(Deserialize)]#[serde(rename_all="camelCase",deny_unknown_fields)]pub(super) struct TurnCommand{transaction_id:String,profile:Option<String>}
pub(super) async fn get_turn(State(rt):State<SessionRuntime>,headers:HeaderMap,Query(q):Query<TurnQuery>)->Response{
 let ctx=match transport_context(&headers,q.profile,None){Ok(c)=>c,Err(e)=>return err_response(e)};if !valid(&q.transaction_id){return err_response(DriverError::bad_request("Invalid voice transaction"));}if rt.voice.turns.records().get(&(ctx.profile.clone(),q.transaction_id.clone())).is_some_and(|r|r.scheduled){return err_response(DriverError::bad_request("Scheduled receipt requires host control"));}let (mut value,key)=rt.voice.turns.read(&rt.store,&ctx.profile,&q.transaction_id);
 if value["terminal"]!=true&&value["revision"].as_u64()==q.after_revision{if let Some(key)=key{let (mut events,_)=rt.store.subscribe(&key,q.after_revision);let (now,_)=rt.voice.turns.read(&rt.store,&ctx.profile,&q.transaction_id);if now==value{let _=tokio::time::timeout(Duration::from_secs(8),events.recv()).await;}value=rt.voice.turns.read(&rt.store,&ctx.profile,&q.transaction_id).0;}}
 Json(value).into_response()
}
pub(super) async fn cancel_turn(State(rt):State<SessionRuntime>,headers:HeaderMap,Json(q):Json<TurnCommand>)->Response{
 let ctx=match transport_context(&headers,q.profile,None){Ok(c)=>c,Err(e)=>return err_response(e)};if !valid(&q.transaction_id){return err_response(DriverError::bad_request("Invalid voice transaction"));}
 if rt.voice.turns.records().get(&(ctx.profile.clone(),q.transaction_id.clone())).is_some_and(|r|r.scheduled){return err_response(DriverError::bad_request("Scheduled cancellation requires host control"));}
 if let Some((key,original,expected))=rt.voice.turns.mark_cancel(&rt.store,&ctx.profile,&q.transaction_id){
  let _guard=rt.lock_session(&key).await;
  let driver=match rt.driver(key.provider){Ok(d)=>d,Err(e)=>return err_response(e)};
  let verified=match driver.pin_voice_owner(&original,&key,&Value::Null).await{Ok(v)if same_pin(&original,&v)=>v,_=>return err_response(DriverError::conflict("Original voice owner is unavailable for cancellation"))};
  let current=rt.voice.turns.read(&rt.store,&ctx.profile,&q.transaction_id).0;
  if current["terminal"]==true{return Json(current).into_response();}
  let allowed=rt.store.snapshot(&key).is_some_and(|s|owner(&s)==expected&&rt.voice.turns.records().get(&(ctx.profile.clone(),q.transaction_id.clone())).is_some_and(|r|r.can_cancel(&s)));
  if allowed{if let Err(e)=driver.cancel_turn(&verified,&key).await{return err_response(e);}}
 }
 Json(rt.voice.turns.read(&rt.store,&ctx.profile,&q.transaction_id).0).into_response()
}
pub(super) async fn release_turn(State(rt):State<SessionRuntime>,headers:HeaderMap,Json(q):Json<TurnCommand>)->Response{let ctx=match transport_context(&headers,q.profile,None){Ok(c)=>c,Err(e)=>return err_response(e)};if !valid(&q.transaction_id){return err_response(DriverError::bad_request("Invalid voice transaction"));}if rt.voice.turns.records().get(&(ctx.profile.clone(),q.transaction_id.clone())).is_some_and(|r|r.scheduled){return err_response(DriverError::bad_request("Scheduled release requires host control"));}rt.voice.turns.release(&ctx.profile,&q.transaction_id);Json(json!({"success":true})).into_response()}
#[cfg(test)]mod tests{use super::*;use crate::session_runtime::types::{ProviderId,SessionDelta,RunState};#[test]fn voice_turn_scope_rejects_busy_and_late_release(){let store=SessionStore::new();let turns=VoiceTurns::default();let key=SessionKey::validated("work",ProviderId::Claude,"one").unwrap();let id="01234567-1234-1234-1234-012345678901";let ctx=DriverContext{profile:"work".into(),..Default::default()};store.replace_snapshot(SessionSnapshot::empty(key.clone()));turns.admit_send(&store,&key,Some(id),&ctx).unwrap();assert!(turns.admit_send(&store,&key,Some("01234567-1234-1234-1234-012345678903"),&ctx).is_err());store.apply_delta(&key,SessionDelta::RunStateChanged{run_state:RunState{phase:RunPhase::Running,active_turn_id:Some("real-turn".into()),..Default::default()}});turns.accept(&store,Some(id),&key,&json!({"turnId":"real-turn"}));assert_eq!(turns.read(&store,"work",id).0["phase"],"running");assert_eq!(turns.read(&store,"personal",id).0["phase"],"missing");store.apply_delta(&key,SessionDelta::MessageAppend{message_id:"real-answer".into(),role:"assistant".into(),turn_id:Some("real-turn".into()),delta:"verified".into()});store.apply_delta(&key,SessionDelta::RunStateChanged{run_state:RunState::default()});assert_eq!(turns.read(&store,"work",id).0["phase"],"completed");assert!(turns.admit_send(&store,&key,None,&ctx).is_ok());let other="01234567-1234-1234-1234-012345678902";turns.release("work",other);assert!(turns.admit_send(&store,&key,Some(other),&ctx).is_err());}}

#[cfg(test)]mod receipt_tests {
 use super::*;use crate::session_runtime::types::{ProviderId,SessionDelta,SessionMessage,RunState};
 const ID:&str="abcdef01-1234-1234-1234-012345678901";
 fn row(store:&SessionStore,key:&SessionKey,id:&str,role:&str,turn:&str,text:&str,meta:Value){store.apply_delta(key,SessionDelta::MessageUpsert{message:SessionMessage{id:id.into(),role:role.into(),text:text.into(),thought:None,tool_calls:vec![],turn_id:Some(turn.into()),streaming:false,meta,updated_at_ms:0,blocks:vec![],content_rev:0}});}
 #[test]fn exact_fast_correlation_never_speaks_previous_history(){
  let store=SessionStore::new();let turns=VoiceTurns::default();let key=SessionKey::validated("work",ProviderId::Dsh,"dsh").unwrap();
  let ctx=DriverContext{profile:"work".into(),runtime_id:Some("runtime".into()),instance_id:Some("gen".into()),..Default::default()};
  let mut snap=SessionSnapshot::empty(key.clone());snap.native_ext=json!({"dshOwner":{"kind":"hosted","runtimeId":"runtime","generation":"gen"}});store.replace_snapshot(snap);
  row(&store,&key,"old","assistant","1","old secret",Value::Null);turns.admit_send(&store,&key,Some(ID),&ctx).unwrap();
  row(&store,&key,"user","user","2","prompt",json!({"data":{"source":{"rpcId":"req"}}}));row(&store,&key,"right","assistant","2","answer",Value::Null);row(&store,&key,"wrong","assistant","3","other turn",Value::Null);
  store.apply_delta(&key,SessionDelta::NativeExtPatched{patch:json!({"teamTurnReceipt":{"turnId":"2","status":"COMPLETED","runtimeId":"runtime","generation":"gen"}})});
  turns.accept(&store,Some(ID),&key,&json!({"requestId":"req","result":{"accepted":true}}));let result=turns.read(&store,"work",ID).0;assert_eq!(result["phase"],"completed");assert_eq!(result["text"],"answer");
 }
 #[test]fn known_turn_never_cancels_unrelated_active(){
  let store=SessionStore::new();let turns=VoiceTurns::default();let key=SessionKey::validated("work",ProviderId::Codex,"codex").unwrap();let ctx=DriverContext{profile:"work".into(),codex_generation:Some(1),..Default::default()};store.replace_snapshot(SessionSnapshot::empty(key.clone()));turns.admit_send(&store,&key,Some(ID),&ctx).unwrap();
  store.apply_delta(&key,SessionDelta::RunStateChanged{run_state:RunState{phase:RunPhase::Running,active_turn_id:Some("other".into()),..Default::default()}});turns.accept(&store,Some(ID),&key,&json!({"turnId":"expected"}));turns.mark_cancel(&store,"work",ID);assert!(!turns.records().get(&("work".into(),ID.into())).unwrap().can_cancel(&store.snapshot(&key).unwrap()));
 }
 #[test]fn paseo_fast_initial_replay_is_exact_anchored_turn(){
  let store=SessionStore::new();let turns=VoiceTurns::default();let key=SessionKey::validated("work",ProviderId::Paseo,"agent").unwrap();let ctx=DriverContext{profile:"work".into(),..Default::default()};turns.admit_create(&ctx,Some(ID)).unwrap();
  let mut snap=SessionSnapshot::empty(key.clone());snap.native_ext=json!({"paseoOwner":{"runtimeId":"rt","serverId":"s","executionId":"e","endpointHash":"h","bridgeEpoch":1},"lastSettledTurnId":"initial"});store.replace_snapshot(snap);row(&store,&key,"old","assistant","old","old",Value::Null);row(&store,&key,ID,"user","initial","ask",json!({"clientMessageId":ID}));row(&store,&key,"answer","assistant","initial","new answer",Value::Null);let created=store.snapshot(&key).unwrap();turns.bind_created(&created,ID,&ctx);turns.accept(&store,Some(ID),&key,&Value::Null);let result=turns.read(&store,"work",ID).0;assert_eq!(result["phase"],"completed");assert_eq!(result["text"],"new answer");
 }
}
