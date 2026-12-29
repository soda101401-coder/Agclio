//! Existing TeamControl admission owns graph authority and durable native-launch reservations.
use super::*;
use crate::session_runtime::{driver::DriverContext,types::{ProviderId,SessionKey}};
use serde::{Deserialize,Serialize};
use sha2::{Digest,Sha256};

#[derive(Debug,Clone,Serialize,Deserialize)]
pub(crate) struct RootScope {pub profile:String,pub runtime_id:String,pub receipt_scope:String,pub binding_epoch:String,pub owner:NativeOwner}
#[derive(Debug,Clone,PartialEq,Eq,Serialize,Deserialize)] #[serde(rename_all="camelCase")]
pub(crate) struct NativeOwner {pub profile:String,pub provider:ProviderId,pub conversation_id:String,pub runtime_id:Option<String>,pub generation:Option<String>,pub execution_id:Option<String>}
#[derive(Debug,Clone,Serialize,Deserialize)] #[serde(rename_all="camelCase")]
pub(crate) struct Attempt {pub attempt_id:String,pub task_id:String,pub scope:String,pub root:String,pub caller:String,pub epoch:String,pub request_key:Option<String>,pub fingerprint:String,pub profile_id:String,pub agent_kind:String,pub model_id:String,pub title:String,pub read_only:bool,pub state:String,pub observed_at_ms:u64,pub owner:Option<NativeOwner>,#[serde(default)]pub workspace_path:Option<String>,#[serde(default)]pub workspace_prepared:bool}
#[derive(Deserialize)] #[serde(tag="action",rename_all="snake_case")]
pub(super) enum Action {
 RegisterRoot{node:TeamNodeRecord,owner:NativeOwner,receipt_scope:String},
 Reserve{caller:String,epoch:String,attempt_id:String,task_id:String,request_key:Option<String>,request:Value,profile_id:String,agent_kind:String,model_id:String,title:String,read_only:bool},
 Commit{attempt_id:String,epoch:String,owner:NativeOwner,capabilities:TeamProviderCapabilities,worktree_path:Option<String>},
 Refuse{attempt_id:String,epoch:String,definitely_not_started:bool},
 RecordWorkspace{attempt_id:String,epoch:String,workspace_path:String},
 EnqueueSend{caller:String,target:String,epoch:String,mode:DeliveryMode,body:String},
 ResolveCancel{caller:String,target:String,epoch:String},
 Status{caller:String,epoch:String,target:Option<String>},
}
type Failure=(StatusCode,String);
fn bad(message:&str)->Failure{(StatusCode::BAD_REQUEST,message.to_owned())}fn conflict(message:&str)->Failure{(StatusCode::CONFLICT,message.to_owned())}fn offline(message:&str)->Failure{(StatusCode::SERVICE_UNAVAILABLE,message.to_owned())}
pub(super) fn node_id(owner:&NativeOwner,epoch:&str)->String{let mut h=Sha256::new();for v in [owner.profile.as_str(),owner.provider.as_str(),owner.conversation_id.as_str(),epoch]{h.update(format!("{}:",v.as_bytes().len()));h.update(v.as_bytes());}format!("team-{:x}",h.finalize())}
pub(super) fn caller_scope<'a>(state:&'a PersistedControlState,caller:&str,epoch:&str)->Result<(&'a TeamNodeRecord,&'a RootScope),Failure>{
 let node=state.nodes.get(caller).filter(|node|node.binding_epoch==epoch&&!node.status.is_terminal()).ok_or_else(||conflict("Team caller no longer owns its binding"))?;
 let root=state.roots.get(&node.root_session_id).filter(|scope|scope.binding_epoch==epoch).ok_or_else(||conflict("Team root binding changed"))?;
 Ok((node,root))
}
pub(super) fn descendant(state:&PersistedControlState,caller:&str,target:&str,epoch:&str)->bool{
 if caller==target{return false}let mut cursor=Some(target);let mut seen=std::collections::HashSet::new();while let Some(id)=cursor{if !seen.insert(id){return false}let Some(node)=state.nodes.get(id).filter(|n|n.binding_epoch==epoch)else{return false};cursor=node.parent_session_id.as_deref();if cursor==Some(caller){return true}}false
}
fn postorder(state:&PersistedControlState,root:&str,epoch:&str,out:&mut Vec<String>){fn walk(state:&PersistedControlState,root:&str,epoch:&str,out:&mut Vec<String>,seen:&mut std::collections::HashSet<String>){if !seen.insert(root.to_owned()){return;}for node in state.nodes.values().filter(|n|n.parent_session_id.as_deref()==Some(root)&&n.binding_epoch==epoch){walk(state,&node.session_id,epoch,out,seen);}if state.nodes.get(root).is_some_and(|n|!n.status.is_terminal()&&n.status!=TeamNodeStatus::CancelRequested){out.push(root.to_owned())}}walk(state,root,epoch,out,&mut std::collections::HashSet::new());}
async fn pin_owner(plane:&TeamControlPlane,owner:&NativeOwner)->Result<(),Failure>{
 let runtime=plane.session_runtime().ok_or_else(||offline("Native SessionRuntime unavailable"))?;let key=SessionKey::validated(&owner.profile,owner.provider,&owner.conversation_id).map_err(|_|bad("Invalid native Team key"))?;
 let mut ctx=DriverContext{profile:owner.profile.clone(),runtime_id:owner.runtime_id.clone(),..Default::default()};
 match owner.provider {
   ProviderId::Codex=>{ctx.codex_generation=owner.generation.as_deref().and_then(|g|g.parse().ok());ctx.instance_id=owner.runtime_id.clone();},
   ProviderId::Claude|ProviderId::Agy=>{ctx.team_generation=owner.generation.as_deref().and_then(|g|g.parse().ok());ctx.instance_id=owner.runtime_id.clone();},
   ProviderId::Opencode=>{ctx.opencode_generation=owner.generation.clone();ctx.instance_id=owner.runtime_id.clone();},
   ProviderId::Dsh=>ctx.instance_id=owner.generation.clone(),
   ProviderId::Acp=>ctx.instance_id=owner.execution_id.clone(),
 }
 let driver=runtime.driver(owner.provider).map_err(|err|(err.status,err.message))?;driver.pin_dispatch_owner(&ctx,&key).await.map_err(|err|(err.status,err.message))?;Ok(())
}
fn mutate(plane:&TeamControlPlane,action:Action,max_depth:Option<u32>)->Result<Value,Failure>{
 mutate_with_claim(plane,action,max_depth,None,None,false)
}

/// A native mailbox writer can reserve its own delivery in the same durable
/// transaction as enqueue. The HTTP/host admission route never requests a claim.
pub(super) fn enqueue_native(plane:&TeamControlPlane,caller:String,target:String,epoch:String,
 mode:DeliveryMode,body:String,caller_owner:&NativeOwner,direct_owner:Option<&NativeOwner>,resume_completed:bool)->Result<Value,Failure>{
 mutate_with_claim(plane,Action::EnqueueSend{caller,target,epoch,mode,body},None,Some(caller_owner),direct_owner,resume_completed)
}

fn mutate_with_claim(plane:&TeamControlPlane,action:Action,max_depth:Option<u32>,caller_owner:Option<&NativeOwner>,direct_owner:Option<&NativeOwner>,resume_completed:bool)->Result<Value,Failure>{
 let _save=plane.save_lock.lock().unwrap_or_else(|e|e.into_inner());let mut inner=plane.inner.lock().unwrap_or_else(|e|e.into_inner());let before=inner.state.clone();let ts=now_ms();let state=&mut inner.state;
 let mut event=None;
 let value=match action {
  Action::RegisterRoot{mut node,owner,receipt_scope}=>{
   let profile=owner.profile.clone();let runtime_id=owner.runtime_id.clone().ok_or_else(||bad("Root runtime is required"))?;
   if node.session_id!=node_id(&owner,&node.binding_epoch){return Err(conflict("Team graph ID does not match native owner and binding"))}
   node.native_owner=Some(owner.clone());
   if !crate::session_runtime::types::valid_profile(&profile)||node.session_id!=node.root_session_id||node.parent_session_id.is_some()||node.binding_epoch.is_empty()||runtime_id.is_empty()||receipt_scope.len()!=64||!receipt_scope.bytes().all(|b|b.is_ascii_hexdigit()){return Err(bad("Invalid Team root scope"))}
   if state.nodes.get(&node.session_id).is_some_and(|n|!n.status.is_terminal()&&n.binding_epoch!=node.binding_epoch&&state.roots.contains_key(&node.session_id)){return Err(conflict("Another live Team root owns this identity"))}
   state.roots.insert(node.session_id.clone(),RootScope{profile,runtime_id,receipt_scope,binding_epoch:node.binding_epoch.clone(),owner});state.nodes.insert(node.session_id.clone(),node.clone());event=Some(("node_upserted",node.root_session_id.clone(),json!(node)));json!({"node":node})
  }
  Action::Reserve{caller,epoch,attempt_id,task_id,request_key,request,profile_id,agent_kind,model_id,title,read_only}=>{
   let(caller_node,scope)=caller_scope(state,&caller,&epoch)?;let root=caller_node.root_session_id.clone();let receipt_scope=scope.receipt_scope.clone();
   if !request.is_object()||attempt_id.is_empty()||attempt_id.len()>160||task_id.is_empty()||profile_id.is_empty()||request_key.as_ref().is_some_and(|k|k.is_empty()||k.len()>128||!k.bytes().all(|b|b.is_ascii_alphanumeric()||b"._-".contains(&b))){return Err(bad("Invalid Team attempt"))}
   let fingerprint=format!("{:x}",Sha256::digest(serde_json::to_vec(&request).map_err(|_|bad("Invalid dispatch intent"))?));
   if let Some(previous)=state.attempts.values().find(|a|a.scope==receipt_scope&&a.caller==caller&&(request_key.as_ref().is_some_and(|k|a.request_key.as_ref()==Some(k))||request_key.is_none()&&a.request_key.is_none()&&a.fingerprint==fingerprint&&(a.epoch==epoch||matches!(a.state.as_str(),"reserved"|"uncertain")))){return Ok(json!({"replayed":true,"attempt":previous}))}
   if state.attempts.contains_key(&attempt_id){return Err(conflict("Attempt ID already used"))}
   if request_key.is_some()&&state.attempts.values().filter(|a|a.request_key.is_some()).count()>=512{return Err(offline("Existing keyed receipt budget reached"))}
   if caller_node.depth>=max_depth.ok_or_else(||offline("Team role depth unavailable"))?{return Err(conflict("Maximum delegation depth reached"))}
   let active_children=state.nodes.values().filter(|n|n.parent_session_id.as_deref()==Some(caller.as_str())&&n.binding_epoch==epoch&&!n.status.is_terminal()).count()+state.attempts.values().filter(|a|a.caller==caller&&a.epoch==epoch&&a.state=="reserved").count();
   let active_total=state.nodes.values().filter(|n|n.root_session_id==root&&n.binding_epoch==epoch&&!n.status.is_terminal()).count()+state.attempts.values().filter(|a|a.root==root&&a.epoch==epoch&&a.state=="reserved").count();
   if active_children>=32||active_total>=64{return Err(conflict("Team active delegation capacity reached"))}
   let a=Attempt{attempt_id:attempt_id.clone(),task_id,scope:receipt_scope,root:root.clone(),caller,epoch,request_key,fingerprint,profile_id,agent_kind,model_id,title,read_only,state:"reserved".into(),observed_at_ms:ts,owner:None,workspace_path:request.get("worktree_path").or_else(||request.get("workspace")).and_then(Value::as_str).filter(|v|!v.is_empty()).map(str::to_owned),workspace_prepared:false};let mut attempts=state.attempts.clone();attempts.insert(attempt_id,a.clone());
   let mut terminal_unkeyed=attempts.values().filter(|a|a.request_key.is_none()&&matches!(a.state.as_str(),"rejected"|"completed"|"failed"|"cancelled")).map(|a|(a.observed_at_ms,a.attempt_id.clone())).collect::<Vec<_>>();terminal_unkeyed.sort();let drop_count=terminal_unkeyed.len().saturating_sub(128);for(_,id)in terminal_unkeyed.into_iter().take(drop_count){attempts.remove(&id);}
   if serde_json::to_vec(&attempts).map_err(|_|offline("Team receipt serialization failed"))?.len()>384*1024{return Err(offline("Existing durable Team receipt budget exhausted"))}state.attempts=attempts;event=Some(("attempt_reserved",root,json!(a)));json!({"replayed":false,"attempt":a})
  }
  Action::RecordWorkspace{attempt_id,epoch,workspace_path}=>{
   if !workspace_path.starts_with('/')||workspace_path.chars().any(char::is_control){return Err(bad("Invalid native worktree path"))}
   let a=state.attempts.get(&attempt_id).filter(|a|a.state=="reserved"&&a.epoch==epoch).cloned().ok_or_else(||conflict("Team attempt is not reserved"))?;
   caller_scope(state,&a.caller,&epoch)?;
   let entry=state.attempts.get_mut(&attempt_id).unwrap();entry.workspace_path=Some(workspace_path);entry.workspace_prepared=true;entry.observed_at_ms=ts;event=Some(("attempt_workspace_prepared",a.root,json!(entry)));json!({"attempt":entry})
  }
  Action::Commit{attempt_id,epoch,owner,capabilities,worktree_path}=>{
   let baseline=plane.session_runtime().and_then(|runtime|SessionKey::validated(&owner.profile,owner.provider,&owner.conversation_id).ok().and_then(|key|runtime.store().inspect_snapshot(&key,|snap|snap.native_ext["teamTurnReceipt"]["turnId"].as_str().filter(|id|!id.is_empty()).map(str::to_owned)).flatten()));
   let a=state.attempts.get(&attempt_id).filter(|a|a.state=="reserved"&&a.epoch==epoch).cloned().ok_or_else(||conflict("Team attempt is not reserved"))?;let(caller,scope)=caller_scope(state,&a.caller,&epoch)?;if owner.profile!=scope.profile||owner.runtime_id.as_deref()!=Some(scope.runtime_id.as_str())||state.nodes.contains_key(&node_id(&owner,&epoch)){return Err(conflict("Prepared native owner conflicts with Team scope"))}
   let node=TeamNodeRecord{session_id:node_id(&owner,&epoch),root_session_id:a.root.clone(),parent_session_id:Some(a.caller.clone()),depth:caller.depth+1,profile_id:a.profile_id.clone(),agent_kind:a.agent_kind.clone(),model_id:a.model_id.clone(),title:a.title.clone(),status:TeamNodeStatus::Pending,turn_count:0,read_only:a.read_only,worktree_path,binding_epoch:epoch.clone(),native_owner:Some(owner.clone()),last_native_turn_id:baseline,last_summary:String::new(),error:None,error_code:None,capabilities,checkpoints:Vec::new(),last_triggered_by:None,last_heartbeat_ms:ts,created_at_ms:ts,updated_at_ms:ts};
   state.nodes.insert(node.session_id.clone(),node.clone());let entry=state.attempts.get_mut(&attempt_id).unwrap();entry.state="prepared".into();entry.owner=Some(owner);entry.workspace_path=node.worktree_path.clone();entry.workspace_prepared=entry.workspace_path.is_some();entry.observed_at_ms=ts;event=Some(("node_upserted",a.root,json!(node)));json!({"node":node,"attempt":entry})
  }
  Action::Refuse{attempt_id,epoch,definitely_not_started}=>{let a=state.attempts.get_mut(&attempt_id).filter(|a|a.epoch==epoch&&a.state=="reserved").ok_or_else(||conflict("Team attempt is not pending"))?;a.state=if definitely_not_started{"rejected"}else{"uncertain"}.into();a.observed_at_ms=ts;event=Some(("attempt_settled",a.root.clone(),json!(a)));json!({"attempt":a})}
  Action::EnqueueSend{caller,target,epoch,mode,body}=>{
   let (sender,_)=caller_scope(state,&caller,&epoch)?;if caller_owner.is_some_and(|owner|sender.native_owner.as_ref()!=Some(owner)){return Err(conflict("Team native caller owner changed"))}let root=sender.root_session_id.clone();if !descendant(state,&caller,&target,&epoch){return Err(conflict("Target is outside caller's team descendants"))}if body.trim().is_empty(){return Err(bad("Missing Team message"))}
   let n=state.nodes.get(&target).ok_or_else(||conflict("Target does not exist"))?;
   let exact_owner=direct_owner.is_some_and(|owner|n.native_owner.as_ref()==Some(owner));
   let completed=n.status==TeamNodeStatus::Completed;
   let resuming=completed&&resume_completed&&exact_owner;
   if n.status.is_terminal()&&!resuming{return Err(conflict("Target is terminal"))}
   if resume_completed&&!completed{return Err(conflict("Completed Team target changed before recovery admission"))}
   let mut caps=n.capabilities.clone();let turns=n.turn_count;let outstanding=state.mailbox.iter().filter(|m|m.recipient_session_id==target&&matches!(m.status,MailboxStatus::Queued|MailboxStatus::Held|MailboxStatus::Dispatching)).count() as u32;if turns.saturating_add(outstanding)>=16{return Err(conflict("Team turn capacity reached"))}
   // A native dispatch can claim only its exact current owner and never overtake
   // a held, queued, in-flight, or unconfirmed earlier message.
   let claim_direct=exact_owner &&
     !state.mailbox.iter().any(|m|m.recipient_session_id==target&&matches!(m.status,MailboxStatus::Queued|MailboxStatus::Held|MailboxStatus::Dispatching|MailboxStatus::Uncertain));
   if resuming {
     if !claim_direct{return Err(conflict("The completed Team thread already has unresolved delivery"))}
     // A completed turn has nothing to steer or interrupt. The actual new native turn is queued.
     caps.steer=false;caps.interrupt=false;
   }
   let enqueued=mailbox::enqueue_message(&mut state.mailbox,target.clone(),caller,mode,Some(&caps),body,false,Some(turns+1),ts).map_err(|msg|(StatusCode::BAD_REQUEST,msg))?;
   let message=if claim_direct {mailbox::claim_next_queued(&mut state.mailbox,&target,ts).unwrap_or(enqueued.message)}else{enqueued.message};
   event=Some(("mailbox_enqueued",root,json!(message)));json!({"message":message,"effectiveMode":message.effective_mode})
  }
  Action::ResolveCancel{caller,target,epoch}=>{caller_scope(state,&caller,&epoch)?;if !descendant(state,&caller,&target,&epoch){return Err(conflict("Target is outside caller's team descendants"))}let mut ids=Vec::new();postorder(state,&target,&epoch,&mut ids);return Ok(json!({"sessionIds":ids}))}
  Action::Status{caller,epoch,target}=>{
    let (n,_)=caller_scope(state,&caller,&epoch)?;
    let rows=state.nodes.values().filter(|row|row.root_session_id==n.root_session_id&&row.binding_epoch==epoch&&target.as_ref().is_none_or(|id|id==&row.session_id)).cloned().collect::<Vec<_>>();
    if target.is_some()&&rows.is_empty(){return Err(conflict("Target is outside caller's team"))}
    let ancestor=target.as_deref().unwrap_or(&n.session_id);
    let active=state.nodes.values().any(|row|row.binding_epoch==epoch&&!row.status.is_terminal()&&descendant(state,ancestor,&row.session_id,&epoch))
      ||state.attempts.values().any(|attempt|attempt.epoch==epoch&&attempt.root==n.root_session_id
        &&matches!(attempt.state.as_str(),"reserved"|"prepared"|"uncertain")
        &&(attempt.caller==ancestor||descendant(state,ancestor,&attempt.caller,&epoch)));
    return Ok(json!({"rootSessionId":n.root_session_id,"nodes":rows,"hasActiveDescendants":active}))
  }
 };
 plane.persist_locked_mutation(&mut inner,before,ts).map_err(|_|offline("Team authority could not be durably committed"))?;if let Some((kind,root,payload))=event{inner.events.emit(kind,Some(root),payload,ts,Some(&plane.ws_hub));}Ok(value)
}
pub(super) async fn handle(State(plane):State<TeamControlPlane>,Json(action):Json<Action>)->Response {
 if let Action::EnqueueSend{caller,target,epoch,mode,body}=&action {
   if let Some(result)=super::direct_mail::resume_from_host(&plane,caller,target,epoch,*mode,body).await {
     return match result {Ok(value)=>ok_json(value),Err((status,error))=>err_json(status,error)};
   }
 }
 let _workspace_guard=if matches!(&action,Action::Reserve{..}|Action::RegisterRoot{..}|Action::Commit{..}|Action::RecordWorkspace{..}){if let Some(runtime)=plane.session_runtime(){Some(runtime.workspace_read_guard().await)}else{None}}else{None};
 if let Action::Commit{owner,..}|Action::RegisterRoot{owner,..}=&action{if let Err((code,msg))=pin_owner(&plane,owner).await{return err_json(code,msg)}}
 let depth=if let Action::Reserve{caller,epoch,..}=&action{let profile={let inner=plane.inner.lock().unwrap_or_else(|e|e.into_inner());match caller_scope(&inner.state,caller,epoch){Ok((_,scope))=>scope.profile.clone(),Err((code,msg))=>return err_json(code,msg)}};match roles::current_depth(&plane.store,&profile){Ok(n)=>Some(n),Err(_)=>return err_json(StatusCode::SERVICE_UNAVAILABLE,"Team role depth unavailable")}}else{None};
 match tokio::task::spawn_blocking(move||mutate(&plane,action,depth)).await{Ok(Ok(value))=>ok_json(value),Ok(Err((code,msg)))=>err_json(code,msg),Err(_)=>err_json(StatusCode::SERVICE_UNAVAILABLE,"Team authority unavailable")}
}

#[cfg(test)] mod tests {
 use super::*;
 fn owner(profile:&str,provider:ProviderId)->NativeOwner {NativeOwner{profile:profile.into(),provider,conversation_id:"same-id".into(),runtime_id:Some("app:linux:debian".into()),generation:Some("1".into()),execution_id:None}}
 fn root(owner:&NativeOwner,epoch:&str)->TeamNodeRecord {let id=node_id(owner,epoch);TeamNodeRecord{session_id:id.clone(),root_session_id:id,parent_session_id:None,depth:0,profile_id:"root".into(),agent_kind:"CODEX".into(),model_id:"".into(),title:"Root".into(),status:TeamNodeStatus::Running,turn_count:0,read_only:false,worktree_path:None,binding_epoch:epoch.into(),native_owner:Some(owner.clone()),last_native_turn_id:None,last_summary:String::new(),error:None,error_code:None,capabilities:TeamProviderCapabilities::default(),checkpoints:vec![],last_triggered_by:None,last_heartbeat_ms:1,created_at_ms:1,updated_at_ms:1}}
 #[test]fn same_native_id_is_distinct_and_reservation_replay_survives_restart(){let d=tempfile::tempdir().unwrap();let plane=TeamControlPlane::new(d.path().to_path_buf(),WsHub::new());plane.load_and_recover().unwrap();let a=owner("work",ProviderId::Codex);let b=owner("work",ProviderId::Claude);let c=owner("personal",ProviderId::Codex);let root_a=root(&a,"e");let root_b=root(&b,"e");assert_ne!(node_id(&a,"e"),node_id(&b,"e"));assert_ne!(node_id(&a,"e"),node_id(&c,"e"));assert_ne!(node_id(&a,"e"),node_id(&a,"next"));for (o,scope) in [(&a,"a".repeat(64)),(&b,"b".repeat(64)),(&c,"c".repeat(64))]{mutate(&plane,Action::RegisterRoot{node:root(o,"e"),owner:o.clone(),receipt_scope:scope},None).unwrap();}assert_eq!(plane.inner.lock().unwrap().state.nodes.len(),3);
 let reserve=|id:&str|Action::Reserve{caller:root_a.session_id.clone(),epoch:"e".into(),attempt_id:id.into(),task_id:format!("task-{id}"),request_key:Some("request-1".into()),request:json!({"prompt":"test"}),profile_id:"codex".into(),agent_kind:"CODEX".into(),model_id:"model".into(),title:"Child".into(),read_only:false};assert_eq!(mutate(&plane,reserve("a1"),Some(3)).unwrap()["replayed"],false);assert_eq!(mutate(&plane,reserve("a2"),Some(3)).unwrap()["replayed"],true);assert_eq!(plane.inner.lock().unwrap().state.attempts.len(),1);
  let status=|id:&str|Action::Status{caller:id.into(),epoch:"e".into(),target:Some(id.into())};
  assert_eq!(mutate(&plane,status(&root_a.session_id),None).unwrap()["hasActiveDescendants"],true);
  assert_eq!(mutate(&plane,status(&root_b.session_id),None).unwrap()["hasActiveDescendants"],false);
  drop(plane);
 let recovered=TeamControlPlane::new(d.path().to_path_buf(),WsHub::new());recovered.load_and_recover().unwrap();let g=recovered.inner.lock().unwrap();assert_eq!(g.state.attempts["a1"].state,"uncertain");assert_eq!(g.state.nodes.len(),3);assert!(g.state.nodes.values().all(|n|n.status==TeamNodeStatus::Interrupted));}
 #[test]
 fn native_enqueue_claim_is_atomic_and_does_not_overtake_other_mail() {
   let d=tempfile::tempdir().unwrap();let plane=TeamControlPlane::new(d.path().to_path_buf(),WsHub::new());
   plane.load_and_recover().unwrap();let a=owner("work",ProviderId::Codex);let b=owner("work",ProviderId::Claude);
   let parent=root(&a,"e");let mut child=root(&b,"e");child.root_session_id=parent.session_id.clone();child.parent_session_id=Some(parent.session_id.clone());child.depth=1;
   mutate(&plane,Action::RegisterRoot{node:parent.clone(),owner:a.clone(),receipt_scope:"a".repeat(64)},None).unwrap();
   {let mut inner=plane.inner.lock().unwrap();inner.state.nodes.insert(child.session_id.clone(),child.clone());}
   let send=||enqueue_native(&plane,parent.session_id.clone(),child.session_id.clone(),"e".into(),DeliveryMode::Queue,"follow up".into(),&a,Some(&b),false).unwrap();
   let mut stale=a.clone();stale.generation=Some("retired".into());
   assert!(enqueue_native(&plane,parent.session_id.clone(),child.session_id.clone(),"e".into(),DeliveryMode::Queue,"stale sender".into(),&stale,Some(&b),false).is_err());
   let first=send();assert_eq!(first["message"]["status"],"DISPATCHING");
   let second=send();assert_eq!(second["message"]["status"],"QUEUED");
   let mut inner=plane.inner.lock().unwrap();
   assert!(mailbox::claim_next_queued(&mut inner.state.mailbox,&child.session_id,9).is_none());
   let id=first["message"]["message_id"].as_str().unwrap();
   assert_eq!(mailbox::resolve_dispatching(&mut inner.state.mailbox,id,true,10).unwrap().status,MailboxStatus::Delivered);
   assert!(mailbox::resolve_dispatching(&mut inner.state.mailbox,id,true,11).is_none());
   assert_eq!(mailbox::claim_next_queued(&mut inner.state.mailbox,&child.session_id,12).unwrap().message_id,second["message"]["message_id"].as_str().unwrap());
 }

 #[test]
 fn completed_thread_only_accepts_exclusive_explicit_native_recovery() {
   let dir=tempfile::tempdir().unwrap();let plane=TeamControlPlane::new(dir.path().to_path_buf(),WsHub::new());plane.load_and_recover().unwrap();
   let parent_owner=owner("work",ProviderId::Codex);let mut child_owner=owner("work",ProviderId::Codex);child_owner.conversation_id="child".into();
   let parent=root(&parent_owner,"e");let mut child=root(&child_owner,"e");child.root_session_id=parent.session_id.clone();child.parent_session_id=Some(parent.session_id.clone());child.status=TeamNodeStatus::Completed;child.last_native_turn_id=Some("old-turn".into());
   mutate(&plane,Action::RegisterRoot{node:parent.clone(),owner:parent_owner.clone(),receipt_scope:"a".repeat(64)},None).unwrap();
   plane.inner.lock().unwrap().state.nodes.insert(child.session_id.clone(),child.clone());
   let legacy=Action::EnqueueSend{caller:parent.session_id.clone(),target:child.session_id.clone(),epoch:"e".into(),mode:DeliveryMode::Queue,body:"followup".into()};
   assert!(mutate(&plane,legacy,None).is_err());
   let mut stale=child_owner.clone();stale.generation=Some("retired".into());
   let send=|owner:&NativeOwner,resume|enqueue_native(&plane,parent.session_id.clone(),child.session_id.clone(),"e".into(),DeliveryMode::Steer,"followup".into(),&parent_owner,Some(owner),resume);
   assert!(send(&stale,true).is_err());assert!(send(&child_owner,false).is_err());
   let receipt=send(&child_owner,true).unwrap();
   assert_eq!(receipt["message"]["status"],"DISPATCHING");assert_eq!(receipt["effectiveMode"],"QUEUE");
   assert!(send(&child_owner,true).is_err());
   let inner=plane.inner.lock().unwrap();
   assert_eq!(inner.state.nodes[&child.session_id].status,TeamNodeStatus::Completed);
   assert_eq!(inner.state.nodes[&child.session_id].last_native_turn_id.as_deref(),Some("old-turn"));
   assert_eq!(inner.state.mailbox.len(),1);
 }

 #[test]
 fn reserved_workspace_path_is_real_receipt_before_child_binding() {
   let dir=tempfile::tempdir().unwrap();let plane=TeamControlPlane::new(dir.path().to_path_buf(),WsHub::new());
   plane.load_and_recover().unwrap();let owner=owner("work",ProviderId::Codex);let parent=root(&owner,"e");
   mutate(&plane,Action::RegisterRoot{node:parent.clone(),owner,receipt_scope:"a".repeat(64)},None).unwrap();
   mutate(&plane,Action::Reserve{caller:parent.session_id.clone(),epoch:"e".into(),attempt_id:"a".into(),task_id:"t".into(),request_key:None,request:json!({"workspace_strategy":"new_worktree"}),profile_id:"claude".into(),agent_kind:"CLAUDE".into(),model_id:"".into(),title:"Review".into(),read_only:false},Some(3)).unwrap();
   let record=|epoch:&str,path:&str|Action::RecordWorkspace{attempt_id:"a".into(),epoch:epoch.into(),workspace_path:path.into()};
   assert!(mutate(&plane,record("expired","/repo-wt"),None).is_err());
   assert!(mutate(&plane,record("e","relative-path"),None).is_err());
   let receipt=mutate(&plane,record("e","/repo-wt"),None).unwrap();
   assert_eq!(receipt["attempt"]["workspacePath"],"/repo-wt");
   assert_eq!(receipt["attempt"]["workspacePrepared"],true);
   assert_eq!(receipt["attempt"]["state"],"reserved");
 }

}
