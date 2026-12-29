//! Native MCP follow-ups to an already admitted Team session. The same Rust
//! graph, mailbox claim and provider drivers are used by the host fallback.
use super::{admission::{self,NativeOwner}, mailbox, model::{DeliveryMode,MailboxMessage,MailboxStatus}, subagent_scheduler::{self,SubagentScheduleAction}, TeamControlPlane, now_ms};
use crate::{services::mcp_team::TeamToolReply, session_runtime::{driver::DriverContext,types::{SessionKey,ProviderId}}};
use serde_json::{Value,json};

#[derive(Clone)]
struct Target { owner:NativeOwner, cwd:Option<String> }

fn error_reply(message:String)->TeamToolReply {TeamToolReply{ok:false,text:message,structured:None}}
fn string_arg(args:&Value,name:&str)->Option<String>{
    args.get(name).filter(|v|!v.is_null()).and_then(|v|v.as_str().map(str::to_owned))
}

/// Match the already authenticated MCP binding to exactly one live graph node.
/// The root token contains the real SessionKey/generation, not a caller-supplied ID.
fn bound_caller(plane:&TeamControlPlane,binding:&Value)->Option<(String,String,NativeOwner)> {
    let key:SessionKey=serde_json::from_value(binding["key"].clone()).ok()?;
    let generation=binding["generation"].as_str().map(str::to_owned)
        .or_else(||binding["generation"].as_u64().map(|g|g.to_string()))?;
    let runtime_id=binding["runtimeId"].as_str().map(str::to_owned).or_else(||
        plane.session_runtime()?.store().inspect_snapshot(&key,|s|s.canonical_meta.runtime_id.clone()).flatten())?;
    let inner=plane.inner.lock().unwrap_or_else(|e|e.into_inner());
    let mut nodes=inner.state.nodes.values().filter(|n| {
        let Some(o)=n.native_owner.as_ref() else{return false;};
        o.profile==key.profile && o.provider==key.provider && o.conversation_id==key.conversation_id &&
            o.runtime_id.as_deref()==Some(runtime_id.as_str()) &&
            (if o.provider==ProviderId::Acp{o.execution_id.as_deref()==binding["executionId"].as_str() && o.execution_id.is_some()}
             else{o.generation.as_deref()==Some(generation.as_str())}) &&
            admission::caller_scope(&inner.state,&n.session_id,&n.binding_epoch).is_ok()
    });
    let n=nodes.next()?;
    if nodes.next().is_some(){return None;}
    Some((n.session_id.clone(),n.binding_epoch.clone(),n.native_owner.clone()?))
}

fn target_for(plane:&TeamControlPlane,target_id:&str,requested:DeliveryMode)->Option<(Target,DeliveryMode)> {
    let (owner,path,mode)={
        let inner=plane.inner.lock().unwrap_or_else(|e|e.into_inner());
        let n=inner.state.nodes.get(target_id)?;
        let mode=n.capabilities.resolve_delivery_mode(requested)?;
        (n.native_owner.clone()?,n.worktree_path.clone(),mode)
    };
    let key=SessionKey::validated(&owner.profile,owner.provider,&owner.conversation_id).ok()?;
    let runtime=plane.session_runtime()?;
    let cwd=runtime.store().inspect_snapshot(&key,|s|s.canonical_meta.cwd.clone()).flatten().or(path);
    // A protocol hasn't published a live execution/workspace owner: retain the
    // existing host path rather than guessing a directory or starting a process.
    let target=Target{owner,cwd};
    wire_request(&target,mode,"bound mailbox delivery","candidate")?;
    Some((target,mode))
}

/// Native message schemas already used by the Team adapters. No model or
/// permissions are reselected; use the current bound provider's native config.
fn wire_request(target:&Target,mode:DeliveryMode,body:&str,id:&str)->Option<(Value,Value)>{
    let mode_text=match mode {DeliveryMode::Queue=>"queue",DeliveryMode::Steer=>"steer",DeliveryMode::Interrupt=>"interrupt"};
    let owner=&target.owner;
    let runtime=owner.runtime_id.as_ref()?;
    if runtime.is_empty(){return None;}
    if owner.provider==ProviderId::Acp {
        owner.execution_id.as_ref().filter(|id|!id.is_empty())?;
    } else {owner.generation.as_ref().filter(|g|!g.is_empty())?;}
    let input=json!(body);
    Some(match owner.provider {
        // Native Codex exposes queue/add and queue/start, or its interrupt
        // variant. Reuse the mailbox message ID as the durable native receipt.
        ProviderId::Codex=>(json!([{"type":"text","text":body}]),json!({
            "teamDeliveryMode":if mode==DeliveryMode::Interrupt{"interrupt"}else{"queue"},
            "receiptId":id,
        })),
        ProviderId::Claude=>(input,json!({"teamDeliveryMode":mode_text})),
        ProviderId::Dsh if mode!=DeliveryMode::Interrupt=>(input,json!({"mode":mode_text,"generation":owner.generation,"requestId":id})),
        ProviderId::Agy if mode!=DeliveryMode::Interrupt=>(input,json!({
            "deliveryStrategy":if mode==DeliveryMode::Steer{"MESSAGE_DELIVERY_STRATEGY_NEXT_INVOCATION"}else{"MESSAGE_DELIVERY_STRATEGY_WHEN_IDLE"},
            "isSupplement":mode==DeliveryMode::Steer,
        })),
        ProviderId::Opencode if mode!=DeliveryMode::Interrupt=>{
            let cwd=target.cwd.as_ref().filter(|s|!s.is_empty())?;
            (input,json!({"directory":cwd,"deliveryMode":if mode==DeliveryMode::Steer{"steer"}else{"followUp"}}))
        }
        ProviderId::Acp if mode!=DeliveryMode::Interrupt=>(input,json!({"steer":mode==DeliveryMode::Steer,"clientTxnId":id})),
        // The native negotiated adapter may still decline a mode or require
        // host-specific preparation. Never fake acceptance or a protocol.
        _=>return None,
    })
}

fn context_for(owner:&NativeOwner)->Option<DriverContext>{
    let mut ctx=DriverContext{profile:owner.profile.clone(),runtime_id:owner.runtime_id.clone(),..Default::default()};
    match owner.provider {
        ProviderId::Codex=>{ctx.codex_generation=Some(owner.generation.as_deref()?.parse().ok()?);ctx.instance_id=owner.runtime_id.clone();},
        ProviderId::Claude|ProviderId::Agy=>{ctx.team_generation=Some(owner.generation.as_deref()?.parse().ok()?);ctx.instance_id=owner.runtime_id.clone();},
        ProviderId::Opencode=>{ctx.opencode_generation=owner.generation.clone();ctx.instance_id=owner.runtime_id.clone();},
        ProviderId::Dsh=>ctx.instance_id=owner.generation.clone(),
        ProviderId::Acp=>ctx.instance_id=owner.execution_id.clone(),
    }
    Some(ctx)
}

fn accepted(provider:ProviderId,mode:DeliveryMode,result:&Value)->bool{
    // Native drivers already authenticate their protocol receipt: AGY RPC,
    // DSH prompt admission, OpenCode native_turn_receipt and ACP steering
    // response. Explicit negative receipts still fail.
    if result["accepted"]==false||result["written"]==false{return false;}
    match provider {
        ProviderId::Codex=>result["accepted"]==true,
        ProviderId::Claude=>result["written"]==true,
        ProviderId::Dsh=>result["requestId"].is_string()&&result.get("result").is_some(),
        ProviderId::Agy=>result["cascadeId"].is_string()&&result["clientMessageId"].is_string()&&result.get("response").is_some(),
        ProviderId::Opencode=>result.is_object(),
        ProviderId::Acp=>if mode==DeliveryMode::Steer{true}else{result["written"]==true||result["stopReason"].is_string()},
    }
}

#[derive(Clone,Copy,PartialEq,Eq)]
enum DeliveryResult { Accepted, NotDispatched, Unknown }

async fn deliver_claimed(plane:&TeamControlPlane,target:&Target,msg:&MailboxMessage)->DeliveryResult{
    let Some(runtime)=plane.session_runtime() else{return DeliveryResult::NotDispatched;};
    let _lease=runtime.command_lease();
    let owner=&target.owner;
    let Ok(key)=SessionKey::validated(&owner.profile,owner.provider,&owner.conversation_id) else{return DeliveryResult::NotDispatched;};
    let Some(ctx)=context_for(owner) else{return DeliveryResult::NotDispatched;};
    let Some((input,params))=wire_request(target,msg.effective_mode,&msg.body,&msg.message_id) else{return DeliveryResult::NotDispatched;};
    let Ok(driver)=runtime.driver(owner.provider) else{return DeliveryResult::NotDispatched;};
    let _guard=runtime.lock_session(&key).await;
    // The durable claim and its exact target still own delivery at dispatch.
    let owned={
        let inner=plane.inner.lock().unwrap_or_else(|e|e.into_inner());
        inner.state.nodes.get(&msg.recipient_session_id).is_some_and(|n|!n.status.is_terminal()&&n.native_owner.as_ref()==Some(owner))
            &&inner.state.mailbox.iter().any(|m|m.message_id==msg.message_id&&m.status==MailboxStatus::Dispatching)
    };
    if !owned{return DeliveryResult::NotDispatched;}
    let Ok(mut ctx)=driver.pin_dispatch_owner(&ctx,&key).await else{return DeliveryResult::NotDispatched;};
    ctx.team_dispatch=true;ctx.host_requests=None;
    if runtime.ensure_no_voice_dispatch(&key,&ctx).is_err(){return DeliveryResult::NotDispatched;}
    // submit_turn uses native write receipt for ACP instead of waiting for the
    // entire model response. Other providers default to their native send.
    match driver.submit_turn(&ctx,&key,input,vec![],params,None).await {
        Ok(result) if accepted(owner.provider,msg.effective_mode,&result)=>DeliveryResult::Accepted,
        // Once a native call was issued, only actual acceptance confirms it;
        // an ambiguous error must not be resent by the host.
        Ok(_)|Err(_)=>DeliveryResult::Unknown,
    }
}

fn settle(plane:&TeamControlPlane,target:&Target,msg:&MailboxMessage,result:DeliveryResult)->Option<MailboxMessage>{
    let ts=now_ms();
    let _save=plane.save_lock.lock().unwrap_or_else(|e|e.into_inner());
    let mut inner=plane.inner.lock().unwrap_or_else(|e|e.into_inner());
    let before=inner.state.clone();
    let root=inner.state.nodes.get(&msg.recipient_session_id).map(|n|n.root_session_id.clone());
    if result==DeliveryResult::NotDispatched {
        // Only the exclusive Rust claimant can release this message, and only
        // before invoking a native driver. Let the existing host wake/prepare it.
        let entry=inner.state.mailbox.iter_mut().find(|m|m.message_id==msg.message_id&&m.status==MailboxStatus::Dispatching)?;
        entry.status=MailboxStatus::Queued;entry.updated_at_ms=ts;let queued=entry.clone();
        if plane.persist_locked_mutation(&mut inner,before,ts).is_ok(){
            inner.events.emit("mailbox_enqueued",root,json!(queued),ts,Some(&plane.ws_hub));
        }
        return None;
    }
    let delivered=result==DeliveryResult::Accepted;
    let receipt=mailbox::resolve_dispatching(&mut inner.state.mailbox,&msg.message_id,delivered,ts)?;
    let next=if delivered && inner.state.nodes.get(&msg.recipient_session_id)
        .is_some_and(|n|!n.status.is_terminal()&&n.native_owner.as_ref()==Some(&target.owner)) {
        // Ordinary later messages remain in FIFO order. Completion/wakeup
        // subscriptions retain their existing delivery path and role policy.
        let eligible=inner.state.mailbox.iter().find(|m|m.recipient_session_id==msg.recipient_session_id&&m.status==MailboxStatus::Queued)
            .is_some_and(|m|!m.from_subscription&&wire_request(target,m.effective_mode,&m.body,&m.message_id).is_some());
        if eligible {mailbox::claim_next_queued(&mut inner.state.mailbox,&msg.recipient_session_id,ts)}else{None}
    }else{None};
    if plane.persist_locked_mutation(&mut inner,before,ts).is_err(){return None;}
    inner.events.emit(if delivered{"mailbox_delivered"}else{"mailbox_uncertain"},root.clone(),json!(receipt),ts,Some(&plane.ws_hub));
    if next.is_none()&&delivered {
        // A queued host-only/subscription message may have arrived while the
        // direct claim was busy. Re-notify its existing event, without a second enqueue.
        let pending=inner.state.mailbox.iter().find(|m|m.recipient_session_id==msg.recipient_session_id&&m.status==MailboxStatus::Queued).cloned();
        if let Some(pending)=pending{inner.events.emit("mailbox_enqueued",root,json!(pending),ts,Some(&plane.ws_hub));}
    }
    next
}

async fn run_claims(plane:TeamControlPlane,target:Target,mut msg:MailboxMessage){
    loop {
        let result=deliver_claimed(&plane,&target,&msg).await;
        let p=plane.clone();let target_copy=target.clone();let sent=msg.clone();
        let next=tokio::task::spawn_blocking(move||settle(&p,&target_copy,&sent,result)).await.ok().flatten();
        match next{Some(m)=>msg=m,None=>return}
    }
}

/// Only native authenticated actors with a unique current graph identity take
/// this route. Unbound legacy actors still use the existing host MCP path.
pub(crate) async fn try_send_native_mail(plane:&TeamControlPlane,binding:&Value,args:&Value)->Option<TeamToolReply>{
    let (caller,epoch,caller_owner)=bound_caller(plane,binding)?;
    let target=["target_session_id","agent_id","session_id"].into_iter().find_map(|k|string_arg(args,k)).map(|s|s.trim().to_owned()).filter(|s|!s.is_empty());
    let Some(target)=target else{return Some(error_reply("Missing required argument: target_session_id".into()));};
    let formatted=match subagent_scheduler::execute_action(plane,SubagentScheduleAction::FormatFollowUp{
        message:string_arg(args,"message").unwrap_or_default(),role_instructions:string_arg(args,"role_instructions"),mode:string_arg(args,"mode")
    }){Ok(v)=>v,Err((_,e))=>return Some(error_reply(e))};
    let mode=match serde_json::from_value::<DeliveryMode>(formatted["mode"].clone()){Ok(v)=>v,Err(_)=>return Some(error_reply("Invalid Team delivery mode".into()))};
    let body=formatted["outgoing"].as_str().unwrap_or_default().to_owned();
    let direct=target_for(plane,&target,mode).map(|(target,_)|target);
    let p=plane.clone();
    // Detach this short admission handoff from the MCP HTTP response. If A
    // disconnects after durable enqueue, the owned Rust claim still settles.
    tokio::spawn(async move {
        let direct_owner=direct.as_ref().map(|t|t.owner.clone());
        let admission_plane=p.clone();
        let result=tokio::task::spawn_blocking(move||admission::enqueue_native(&admission_plane,caller,target,epoch,mode,body,&caller_owner,direct_owner.as_ref())).await;
        let reply=match result{Ok(Ok(v))=>v,Ok(Err((_,e)))=>return error_reply(e),Err(_)=>return error_reply("Rust Team mail admission unavailable".into())};
        if let Some(target)=direct {
            if let Ok(msg)=serde_json::from_value::<MailboxMessage>(reply["message"].clone()){
                if msg.status==MailboxStatus::Dispatching{
                    tokio::spawn(run_claims(p,target,msg));
                }
            }
        }
        TeamToolReply{ok:true,text:"Queued by Rust TeamControl; native delivery is not yet confirmed".into(),structured:Some(reply)}
    }).await.ok().or_else(||Some(error_reply("Rust Team mail admission unavailable".into())))
}

#[cfg(test)]
mod tests {
 use super::*;
#[test]fn maps_native_receipts_and_owners(){
 fn target(provider:ProviderId)->Target{Target{owner:NativeOwner{profile:"work".into(),provider,conversation_id:"session".into(),runtime_id:Some("run".into()),generation:Some("19".into()),execution_id:Some("exec-19".into())},cwd:Some("/work".into())}}
 let (i,p)=wire_request(&target(ProviderId::Codex),DeliveryMode::Queue,"test","receipt").unwrap();assert_eq!(i[0]["text"],"test");assert_eq!(p["receiptId"],"receipt");
 assert_eq!(context_for(&target(ProviderId::Codex).owner).unwrap().codex_generation,Some(19));assert!(accepted(ProviderId::Codex,DeliveryMode::Queue,&json!({"accepted":true})));assert!(!accepted(ProviderId::Codex,DeliveryMode::Queue,&json!({})));
 let (_,p)=wire_request(&target(ProviderId::Claude),DeliveryMode::Interrupt,"test","r").unwrap();assert_eq!(p["teamDeliveryMode"],"interrupt");assert!(!accepted(ProviderId::Claude,DeliveryMode::Interrupt,&json!({"written":false})));
 let (_,p)=wire_request(&target(ProviderId::Dsh),DeliveryMode::Steer,"test","r").unwrap();assert_eq!(p["generation"],"19");assert_eq!(p["requestId"],"r");assert!(accepted(ProviderId::Dsh,DeliveryMode::Steer,&json!({"requestId":"r","result":{}})));
 let (_,p)=wire_request(&target(ProviderId::Agy),DeliveryMode::Queue,"test","r").unwrap();assert_eq!(p["deliveryStrategy"],"MESSAGE_DELIVERY_STRATEGY_WHEN_IDLE");assert!(accepted(ProviderId::Agy,DeliveryMode::Queue,&json!({"clientMessageId":"c","cascadeId":"s","response":{}})));
 let (_,p)=wire_request(&target(ProviderId::Opencode),DeliveryMode::Steer,"test","r").unwrap();assert_eq!(p["directory"],"/work");assert!(wire_request(&Target{cwd:None,..target(ProviderId::Opencode)},DeliveryMode::Queue,"test","r").is_none());
 let (_,p)=wire_request(&target(ProviderId::Acp),DeliveryMode::Queue,"test","r").unwrap();assert_eq!(p["clientTxnId"],"r");assert_eq!(context_for(&target(ProviderId::Acp).owner).unwrap().instance_id.as_deref(),Some("exec-19"));assert!(!accepted(ProviderId::Acp,DeliveryMode::Queue,&json!({})));assert!(accepted(ProviderId::Acp,DeliveryMode::Queue,&json!({"written":true})));
}

}
