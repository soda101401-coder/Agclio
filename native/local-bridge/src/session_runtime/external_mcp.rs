//! The loopback MCP gateway's host-only control surface. No UI state or native protocol here.
use super::{dispatch_command,err_response,transport_context,CommandQuery,SessionRuntime,
    driver::{DriverError,DriverContext},host_requests::HostRequests,
    types::{ProviderId,SessionCommand,SessionKey,SessionSnapshot,RunPhase}};
use axum::{body::to_bytes,extract::{Query,State},http::HeaderMap,response::{IntoResponse,Response},Json};
use serde::{Deserialize,Serialize};
use serde_json::{json,Value};
use sha2::{Digest,Sha256};
use std::{fs,path::{Path,PathBuf},time::Duration,io::Write};
use crate::services::storage::write_json_atomic;

#[derive(Clone,Deserialize)]
#[serde(rename_all="camelCase",deny_unknown_fields)]
pub(super) struct Request {
    profile:String,runtime_id:String,cwd:String,default_provider:Option<ProviderId>, executor_revision:u64,install_identity:String,
    operation:String,args:Value,
}
#[derive(Clone,Serialize,Deserialize)]
struct Intent {
    fingerprint:String,epoch:u64,txn:String,profile:String,runtime_id:String,
    agent:ProviderId,session_id:Option<String>,install_identity:String,result:Value,
}
fn digest(bytes:&[u8])->String {format!("{:x}",Sha256::digest(bytes))}
fn txn(id:&str)->String {let h=digest(id.as_bytes());format!("{}-{}-{}-{}-{}",&h[..8],&h[8..12],&h[12..16],&h[16..20],&h[20..32])}
fn valid_token(s:&str)->bool { !s.is_empty()&&s.len()<=128&&s.bytes().all(|b|b.is_ascii_alphanumeric()||matches!(b,b'-'|b'_')) }
fn active(p:RunPhase)->bool {matches!(p,RunPhase::Starting|RunPhase::Running|RunPhase::WaitingApproval|RunPhase::Cancelling)}
fn scoped(s:&SessionSnapshot,q:&Request)->bool {s.key.profile==q.profile&&s.canonical_meta.runtime_id.as_deref()==Some(q.runtime_id.as_str())&&!s.canonical_meta.archived}
fn phase(s:&SessionSnapshot)->&'static str {match s.run_state.phase {RunPhase::Idle=>"idle",RunPhase::Starting|RunPhase::Running|RunPhase::Cancelling=>"running",RunPhase::WaitingApproval=>"waiting_approval",RunPhase::Error=>"failed"}}
fn bounded(s:&str,n:usize)->String{s.chars().take(n).collect()}
fn preview(s:&SessionSnapshot)->String{s.messages.iter().rev().find(|m|matches!(m.role.as_str(),"assistant"|"user")&&!m.text.trim().is_empty()).map(|m|bounded(&m.text,240)).unwrap_or_default()}
fn summary(s:&SessionSnapshot)->Value {json!({"session_id":s.key.conversation_id,"agent":s.key.provider,"profile":s.key.profile,
    "runtime_id":s.canonical_meta.runtime_id,"title":s.canonical_meta.title.as_deref().unwrap_or(""),"status":phase(s),
    "updated_at":s.updated_at_ms,"preview":preview(s)})}
fn detail(s:&SessionSnapshot)->Value {
    let mut v=summary(s);
    v["phase"]=json!(phase(s));
    v["latest_reply"]=json!(s.messages.iter().rev().find(|m|m.role=="assistant"&&!m.streaming&&!m.text.is_empty()).map(|m|bounded(&m.text,12000)));
    v["pending_prompt"]=json!(s.pending_approvals.first().map(|a|bounded(&a.title,512)));
    v["turn_id"]=json!(s.run_state.active_turn_id);
    v["error"]=json!(s.run_state.error.as_ref().map(|e|bounded(e,512))); v
}
fn resolve(rt:&SessionRuntime,q:&Request,id:&str,agent:Option<ProviderId>)->Result<SessionSnapshot,DriverError>{
    let mut found=Vec::new();
    for provider in rt.drivers.keys().copied().filter(|p|agent.is_none_or(|a|a==*p)){
        let key=SessionKey::validated(&q.profile,provider,id).map_err(DriverError::bad_request)?;
        if let Some(s)=rt.store.snapshot(&key).filter(|s|scoped(s,q)){found.push(s);}
    }
    if found.len()!=1{return Err(DriverError::conflict("Session missing in selected scope or ambiguous; specify agent"));}
    Ok(found.remove(0))
}
fn arg<'a>(q:&'a Request,key:&str)->Option<&'a str>{q.args[key].as_str().filter(|v|!v.trim().is_empty())}
fn provider(q:&Request)->Result<Option<ProviderId>,DriverError>{arg(q,"agent").map(|a|ProviderId::parse(a).ok_or_else(||DriverError::bad_request("Unknown agent"))).transpose()}
fn fence(host:&HostRequests,stamp:&Value)->Result<(),DriverError>{host.with_selected_runtime_stamp(stamp,||Ok(())).map_err(|_|DriverError::conflict("Selected Android host changed"))}
fn root(rt:&SessionRuntime)->Result<PathBuf,DriverError>{
    rt.store.sync().map(|s|s.home_dir().join(".agclio/external-mcp-intents")).ok_or_else(||DriverError::unavailable("Durable external intent storage unavailable"))
}
fn path(rt:&SessionRuntime,id:&str)->Result<PathBuf,DriverError>{
    if !valid_token(id){return Err(DriverError::bad_request("Invalid request_id"));}
    Ok(root(rt)?.join(format!("{}.json",digest(id.as_bytes()))))
}
fn read(p:&Path)->Result<Option<Intent>,DriverError>{
    match fs::read(p){Ok(b)=>serde_json::from_slice(&b).map(Some).map_err(|_|DriverError::conflict("External intent receipt damaged; do not replay")),Err(e) if e.kind()==std::io::ErrorKind::NotFound=>Ok(None),Err(_)=>Err(DriverError::unavailable("External intent storage unavailable"))}
}
fn reserve(p:&Path,r:&Intent)->Result<bool,DriverError>{
    fs::create_dir_all(p.parent().unwrap()).map_err(|_|DriverError::unavailable("External intent storage unavailable"))?;
    // Exclusive durable creation before a possible native side effect. A torn record
    // is an unknown receipt, never permission to repeat create/send.
    let mut f=match fs::OpenOptions::new().create_new(true).write(true).open(p){Ok(v)=>v,Err(e) if e.kind()==std::io::ErrorKind::AlreadyExists=>return Ok(false),Err(_)=>return Err(DriverError::unavailable("External intent reservation failed"))};
    let bytes=serde_json::to_vec(r).map_err(|_|DriverError::internal("External intent serialization failed"))?;
    f.write_all(&bytes).and_then(|_|f.sync_all()).and_then(|_|fs::File::open(p.parent().unwrap())?.sync_all()).map_err(|_|DriverError::conflict("External intent was not confirmed; do not replay"))?;
    Ok(true)
}
fn receipt(rt:&SessionRuntime,q:&Request,id:&str,p:&Path)->Result<Value,DriverError>{
    let r=read(p)?.ok_or_else(||DriverError::conflict("Unknown request_id"))?;
    if r.profile!=q.profile||r.runtime_id!=q.runtime_id||r.install_identity!=q.install_identity{return Err(DriverError::conflict("External intent belongs to another scope"));}
    let mut v=r.result;
    if r.epoch!=rt.store.bridge_epoch()&&matches!(v["status"].as_str(),Some("starting"|"running"|"waiting_approval")){
        v["status"]=json!("unknown");v["error"]=json!("Original native receipt was interrupted; do not replay");
    }
    v["request_id"]=json!(id);v["session_id"]=json!(r.session_id.as_deref().unwrap_or(""));v["agent"]=json!(r.agent);
    Ok(v)
}
fn set(p:&Path,r:&mut Intent,phase:&str,text:Option<&str>,error:Option<&str>)->Result<(),DriverError>{
    let next=json!({"status":phase,"reply":text.map(|s|bounded(s,12000)),"error":error.map(|s|bounded(s,512))});
    if r.result==next{return Ok(());}r.result=next;
    write_json_atomic(p,r).map_err(|_|DriverError::conflict("External receipt could not be persisted"))
}
async fn command(rt:&SessionRuntime,h:&HeaderMap,q:&Request,c:Value)->Result<Value,DriverError>{
    let cmd=serde_json::from_value::<SessionCommand>(c).map_err(|_|DriverError::bad_request("Invalid external native command"))?;
    let res=dispatch_command(State(rt.clone()),h.clone(),Query(CommandQuery{profile:Some(q.profile.clone()),runtime_id:Some(q.runtime_id.clone())}),Json(cmd)).await;
    let ok=res.status().is_success();
    let b=to_bytes(res.into_body(),8*1024*1024).await.map_err(|_|DriverError::conflict("Native receipt unavailable"))?;
    let result:Value=serde_json::from_slice(&b).map_err(|_|DriverError::conflict("Native receipt invalid"))?;
    if !ok||result["success"]!=true{return Err(DriverError::conflict("Native command not confirmed; inspect session before retrying"));}
    Ok(result)
}
fn enabled(rt:&SessionRuntime)->Result<Vec<ProviderId>,DriverError>{
    super::provider_selection::external_enabled(rt.store.provider_selection_path())
}
fn preferred(q:&Request,enabled:&[ProviderId])->Option<ProviderId>{
    q.default_provider.filter(|p|enabled.contains(p)).or_else(||(enabled.len()==1).then(||enabled[0]))
}
fn agents(rt:&SessionRuntime,q:&Request)->Result<Vec<Value>,DriverError>{
    let enabled=enabled(rt)?;
    Ok(rt.provider_capabilities(None).into_iter().map(|c|{
        let p=c.provider;let selected=enabled.contains(&p);
        let state=rt.auth.get_for_runtime(&q.profile,p,Some(&q.runtime_id));
        let phase=state.as_ref().map(|s|s.phase);
        let ready=selected&&phase==Some(super::auth_catalog::AuthPhase::SignedIn);
        json!({"id":p,"name":p.as_str(),"ready":ready,"status":if !selected{json!("disabled")}else if ready{json!("ready")}else{json!(phase.unwrap_or_default())},"is_default":preferred(q,&enabled)==Some(p),
            "requires_target":matches!(p,ProviderId::Acp|ProviderId::Paseo),"enabled":selected})
    }).collect())
}
async fn worker(rt:SessionRuntime,h:HeaderMap,q:Request,host:HostRequests,stamp:Value,p:PathBuf,mut r:Intent,ctx:DriverContext){
    let _lease=rt.command_lease();
    let deadline=Duration::from_secs(480);
    let attempt=tokio::time::timeout(deadline,async {
        fence(&host,&stamp)?;
        let prompt=arg(&q,"prompt").ok_or_else(||DriverError::bad_request("Prompt required"))?;
        rt.voice.turns.reserve_scheduled(&ctx,&r.txn,deadline)?;
        if r.session_id.is_none(){
            let mut params=json!({"cwd":q.cwd});
            if r.agent==ProviderId::Claude{params["prepare"]=json!(true);}
            if r.agent==ProviderId::Agy{params["startStream"]=json!(true);}
            if r.agent==ProviderId::Acp{params["providerId"]=json!(arg(&q,"target"));}
            if r.agent==ProviderId::Paseo {
                params["provider"]=json!(arg(&q,"target"));params["initialPrompt"]=json!(prompt);
                params["clientMessageId"]=json!(r.txn);params["idempotencyKey"]=json!(r.txn);params["agclioScheduledTxn"]=json!(r.txn);
            }
            let actual=command(&rt,&h,&q,json!({"command":"create","provider":r.agent,"params":params})).await?;
            let s:SessionSnapshot=serde_json::from_value(actual["snapshot"].clone()).map_err(|_|DriverError::conflict("No native creation snapshot"))?;
            if !scoped(&s,&q)||s.key.provider!=r.agent{return Err(DriverError::conflict("Native creation ownership not confirmed"));}
            r.session_id=Some(s.key.conversation_id);
            write_json_atomic(&p,&r).map_err(|_|DriverError::conflict("Native creation receipt persistence failed"))?;
        }
        let initial_paseo=r.agent==ProviderId::Paseo&&arg(&q,"session_id").is_none();
        if !initial_paseo{
            fence(&host,&stamp)?;
            let s=resolve(&rt,&q,r.session_id.as_deref().unwrap(),Some(r.agent))?;
            if active(s.run_state.phase)||s.canonical_meta.queued_count!=0{return Err(DriverError::conflict("Selected native session is already busy"));}
            command(&rt,&h,&q,json!({"command":"send","provider":r.agent,"conversationId":s.key.conversation_id,"input":prompt,
                "clientTxnId":r.txn,"params":{"agclioScheduledTxn":r.txn}})).await?;
        }
        loop{
            let tracked=rt.voice.turns.scheduled_receipt(&rt.store,&q.profile,&r.txn);
            let state=match tracked["phase"].as_str(){Some("completed")=>"idle",Some("failed")=>"failed",Some("cancelled")=>"cancelled",
                Some("running"|"cancelling")=>"running",Some("unconfirmed"|"missing"|"released")=>"unknown",_=>"starting"};
            let state=if state=="running"&&r.session_id.as_deref().and_then(|id|resolve(&rt,&q,id,Some(r.agent)).ok()).is_some_and(|s|s.run_state.phase==RunPhase::WaitingApproval){"waiting_approval"}else{state};
            set(&p,&mut r,state,tracked["text"].as_str().filter(|s|!s.is_empty()),tracked["error"].as_str())?;
            if tracked["terminal"]==true||state=="unknown" {return Ok::<_,DriverError>(());}
            if rt.is_shutting_down(){return Err(DriverError::unavailable("Bridge interrupted"));}
            tokio::time::sleep(Duration::from_millis(500)).await;
        }
    }).await;
    if !matches!(attempt,Ok(Ok(()))){
        rt.voice.turns.scheduled_unknown(&q.profile,&r.txn,"External native receipt unconfirmed");
        let _=set(&p,&mut r,"unknown",None,Some("Native receipt unconfirmed; do not replay. Inspect request_id."));
    }
}
async fn run(rt:&SessionRuntime,h:&HeaderMap,q:&Request,host:&HostRequests,stamp:&Value,ctx:DriverContext)->Result<Value,DriverError>{
    let id=arg(q,"request_id").filter(|s|valid_token(s)).ok_or_else(||DriverError::bad_request("request_id required"))?;
    let p=path(rt,id)?;
    let prompt=arg(q,"prompt").filter(|s|s.len()<=32000&&!s.contains('\0')).ok_or_else(||DriverError::bad_request("Invalid prompt"))?;
    let fingerprint=digest(serde_json::to_vec(&json!([q.profile,q.runtime_id,q.install_identity,q.cwd,q.default_provider,arg(q,"agent"),arg(q,"session_id"),arg(q,"target"),prompt])).unwrap().as_slice());
    if let Some(r)=read(&p)?{
        if r.fingerprint!=fingerprint{return Err(DriverError::conflict("request_id already belongs to another intent"));}
    }else{
        let selected=enabled(rt)?;
        let chosen=provider(q)?;
        let existing=arg(q,"session_id").map(|id|resolve(rt,q,id,chosen)).transpose()?;
        let agent=existing.as_ref().map(|s|s.key.provider).or(chosen).or_else(||preferred(q,&selected)).ok_or_else(||DriverError::bad_request("Select an enabled agent"))?;
        if !selected.contains(&agent)||!rt.drivers.contains_key(&agent){return Err(DriverError::bad_request("Agent not enabled"));}
        if existing.as_ref().is_some_and(|s|active(s.run_state.phase)||s.canonical_meta.queued_count!=0){return Err(DriverError::conflict("Session busy"));}
        let target=arg(q,"target");
        if existing.is_none()&&matches!(agent,ProviderId::Acp|ProviderId::Paseo)!=target.is_some()||existing.is_some()&&target.is_some()||target.is_some_and(|s|s.len()>256||s.chars().any(char::is_control)){
            return Err(DriverError::bad_request("New ACP/Paseo sessions require a native target; existing sessions use their original owner"));
        }
        let r=Intent{fingerprint:fingerprint.clone(),epoch:rt.store.bridge_epoch(),txn:txn(id),profile:q.profile.clone(),runtime_id:q.runtime_id.clone(),agent,
            session_id:existing.map(|s|s.key.conversation_id),install_identity:q.install_identity.clone(),result:json!({"status":"starting"})};
        fence(host,stamp)?;
        if reserve(&p,&r)?{tokio::spawn(worker(rt.clone(),h.clone(),q.clone(),host.clone(),stamp.clone(),p.clone(),r,ctx));}
        else if read(&p)?.is_none_or(|other|other.fingerprint!=fingerprint){return Err(DriverError::conflict("Concurrent request_id reservation differs"));}
    }
    let wait=q.args["wait_seconds"].as_u64().unwrap_or(10).min(25);
    let until=tokio::time::Instant::now()+Duration::from_secs(wait);
    loop{
        fence(host,stamp)?;
        let value=receipt(rt,q,id,&p)?;
        if !matches!(value["status"].as_str(),Some("starting"|"running"))||tokio::time::Instant::now()>=until{return Ok(value)}
        tokio::time::sleep(Duration::from_millis(150)).await;
    }
}
async fn stop(rt:&SessionRuntime,q:&Request,h:&HeaderMap,host:&HostRequests,stamp:&Value,mut ctx:DriverContext)->Result<Value,DriverError>{
    let id=arg(q,"session_id").ok_or_else(||DriverError::bad_request("session_id required"))?;
    let before=resolve(rt,q,id,provider(q)?)?;
    let _guard=rt.lock_session(&before.key).await;
    fence(host,stamp)?;
    let now=resolve(rt,q,id,Some(before.key.provider))?;
    let turn=before.run_state.active_turn_id.as_deref();
    if before.canonical_meta.queued_count!=0||now.canonical_meta.queued_count!=0{return Ok(json!({"session_id":id,"stopped":false,"message":"Queued native work needs explicit in-app review before cancel"}));}
    if !active(now.run_state.phase)||turn.is_none()||turn!=now.run_state.active_turn_id.as_deref()||arg(q,"turn_id").is_some_and(|wanted|Some(wanted)!=turn)||super::voice_turns::owner(&before)!=super::voice_turns::owner(&now){
        return Ok(json!({"session_id":id,"stopped":false,"message":"Original active native turn not confirmed"}));
    }
    ctx.host_requests=rt.host_requests.clone();
    let d=rt.driver(now.key.provider)?;
    let pinned=d.pin_voice_owner(&ctx,&now.key,&Value::Null).await?;
    fence(host,stamp)?;
    let after=resolve(rt,q,id,Some(now.key.provider))?;
    if !active(after.run_state.phase)||after.canonical_meta.queued_count!=0||after.run_state.active_turn_id.as_deref()!=turn||super::voice_turns::owner(&after)!=super::voice_turns::owner(&now){return Ok(json!({"session_id":id,"stopped":false,"message":"Native turn changed"}));}
    let _=h;
    let cancel=d.cancel_turn(&pinned,&now.key).await?;
    if cancel["success"]==false||cancel["cancelled"]==false||cancel["accepted"]==false{return Ok(json!({"session_id":id,"stopped":false,"message":"Native cancel not accepted"}));}
    Ok(json!({"session_id":id,"stopped":true,"message":"Native cancel requested; wait for terminal receipt"}))
}
async fn handle(rt:&SessionRuntime,h:&HeaderMap,q:&Request)->Result<Value,DriverError>{
    let host=rt.host_requests.as_ref().filter(|hreq|hreq.has_android_binding()&&hreq.authorized(h)).ok_or_else(||DriverError::bad_request("Android host control required"))?;
    let ctx=transport_context(h,Some(q.profile.clone()),Some(q.runtime_id.clone()))?;
    let stamp=host.selected_runtime_stamp(&ctx.profile,&q.runtime_id).await?;
    if stamp["installIdentity"].as_str()!=Some(q.install_identity.as_str())||stamp["executorRevision"].as_u64()!=Some(q.executor_revision){
        return Err(DriverError::conflict("Android installation or executor changed"));
    }
    if q.cwd.len()>4096||!q.cwd.starts_with('/')||q.cwd.chars().any(char::is_control){return Err(DriverError::bad_request("Invalid local project directory"));}

    let result=match q.operation.as_str(){
        "status"|"list_agents"=>{
            let agents=agents(rt,q)?;
            if q.operation=="status"{let count=rt.store.external_snapshots(&q.profile,&q.runtime_id).iter().filter(|s|active(s.run_state.phase)).count();json!({"status":"ready","ready_agents":agents.iter().filter(|a|a["ready"]==true).count(),"active_sessions":count})}else{json!({"agents":agents})}
        },
        "list_sessions"=>{let mut snapshots=rt.store.external_snapshots(&q.profile,&q.runtime_id);snapshots.sort_by_key(|s|std::cmp::Reverse(s.updated_at_ms));json!({"sessions":snapshots.iter().take(q.args["limit"].as_u64().unwrap_or(10).clamp(1,50) as usize).map(summary).collect::<Vec<_>>()})},
        "get_session"=>if let Some(id)=arg(q,"request_id"){let v=receipt(rt,q,id,&path(rt,id)?)?;if arg(q,"session_id").is_some_and(|id|v["session_id"].as_str()!=Some(id))||provider(q)?.is_some_and(|p|v["agent"].as_str()!=Some(p.as_str())){return Err(DriverError::conflict("Requested receipt/session does not match"));}v}else{detail(&resolve(rt,q,arg(q,"session_id").ok_or_else(||DriverError::bad_request("session_id or request_id required"))?,provider(q)?)?)},
        "run_agent"=>run(rt,h,q,host,&stamp,ctx).await?,
        "stop_session"=>stop(rt,q,h,host,&stamp,ctx).await?,
        _=>return Err(DriverError::bad_request("Unsupported external MCP operation"))
    };
    fence(host,&stamp)?;
    Ok(result)
}
pub(super) async fn call(State(rt):State<SessionRuntime>,h:HeaderMap,Json(q):Json<Request>)->Response{
    match handle(&rt,&h,&q).await{Ok(v)=>Json(json!({"success":true,"result":v})).into_response(),Err(e)=>err_response(e)}
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::session_runtime::{driver::{BoxFuture,ProviderDriver},store::SessionStore,types::{SessionSummary,SessionAttachment,SessionDelta,RunState}};
    use std::sync::{Arc,atomic::{AtomicUsize,Ordering}};
    struct Fixture{provider:ProviderId,store:SessionStore,creates:Arc<AtomicUsize>,sends:Arc<AtomicUsize>,stops:Arc<AtomicUsize>}
    impl ProviderDriver for Fixture{
        fn id(&self)->ProviderId{self.provider}
        fn list_sessions<'a>(&'a self,_:&'a DriverContext)->BoxFuture<'a,Result<Vec<SessionSummary>,DriverError>>{Box::pin(async{panic!("MCP observation must not wake provider")})}
        fn create_session<'a>(&'a self,ctx:&'a DriverContext,_:Value)->BoxFuture<'a,Result<SessionSnapshot,DriverError>>{Box::pin(async move{
            self.creates.fetch_add(1,Ordering::SeqCst);
            let key=SessionKey::validated(&ctx.profile,self.provider,"real-native").unwrap();
            let mut s=SessionSnapshot::empty(key);s.canonical_meta.runtime_id=ctx.runtime_id.clone();
            s.native_ext=json!({"codexOwner":{"runtimeId":ctx.runtime_id,"generation":1}});
            Ok(self.store.replace_snapshot(s))
        })}
        fn resume_session<'a>(&'a self,_:&'a DriverContext,_:&'a SessionKey,_:Value)->BoxFuture<'a,Result<SessionSnapshot,DriverError>>{Box::pin(async{panic!("MCP should not issue an extra resume")})}
        fn pin_voice_owner<'a>(&'a self,ctx:&'a DriverContext,_:&'a SessionKey,_:&'a Value)->BoxFuture<'a,Result<DriverContext,DriverError>>{Box::pin(async move{let mut c=ctx.clone();c.codex_generation=Some(1);Ok(c)})}
        fn send_turn<'a>(&'a self,ctx:&'a DriverContext,key:&'a SessionKey,input:Value,_:Vec<SessionAttachment>,_:Value,_:Option<u64>)->BoxFuture<'a,Result<Value,DriverError>>{Box::pin(async move{
            self.sends.fetch_add(1,Ordering::SeqCst);
            self.store.apply_delta(key,SessionDelta::MessageAppend{message_id:"new-reply".into(),role:"assistant".into(),turn_id:Some("native-turn".into()),delta:input.as_str().unwrap().to_owned()});
            self.store.apply_delta(key,SessionDelta::MessageFinish{message_id:"new-reply".into(),final_text:Some("actual reply".into())});
            let mut s=self.store.snapshot(key).unwrap();s.run_state=RunState::default();
            s.native_ext["teamTurnReceipt"]=json!({"turnId":"native-turn","runtimeId":ctx.runtime_id,"generation":1,"status":"COMPLETED"});
            self.store.replace_snapshot(s);
            Ok(json!({"turnId":"native-turn"}))
        })}
        fn cancel_turn<'a>(&'a self,_:&'a DriverContext,_:&'a SessionKey)->BoxFuture<'a,Result<Value,DriverError>>{Box::pin(async move{self.stops.fetch_add(1,Ordering::SeqCst);Ok(json!({"cancelled":true}))})}
        fn respond_approval<'a>(&'a self,_:&'a DriverContext,_:&'a SessionKey,_:&'a str,_:Option<Value>,_:Option<Value>)->BoxFuture<'a,Result<Value,DriverError>>{Box::pin(async{panic!("MCP must not approve")})}
        fn set_config<'a>(&'a self,_:&'a DriverContext,_:&'a SessionKey,_:Value)->BoxFuture<'a,Result<Value,DriverError>>{Box::pin(async{panic!("MCP must not mutate configuration")})}
    }
    #[tokio::test]
    async fn private_http_scope_at_rest_and_durable_native_turn(){
        let temp=tempfile::tempdir().unwrap();
        let broker=HostRequests::new_android("a".repeat(64),"owner".into()).unwrap();
        let builder=SessionRuntime::builder_with_home(temp.path().to_path_buf()).with_host_requests(broker);
        let store=builder.store();
        let creates=Arc::new(AtomicUsize::new(0));let sends=Arc::new(AtomicUsize::new(0));let stops=Arc::new(AtomicUsize::new(0));
        let fixture=|p|Arc::new(Fixture{provider:p,store:store.clone(),creates:creates.clone(),sends:sends.clone(),stops:stops.clone()});
        let rt=builder.register_driver(fixture(ProviderId::Codex)).register_driver(fixture(ProviderId::Claude)).build();
        write_json_atomic(&rt.store.provider_selection_path().unwrap(),&json!({"revision":1,"enabled":["codex","claude"]})).unwrap();
        for (profile,p,runtime,id) in [("work",ProviderId::Codex,"local","duplicate"),("work",ProviderId::Claude,"local","duplicate"),("other",ProviderId::Codex,"local","private"),("work",ProviderId::Codex,"remote","remote")]{let mut s=SessionSnapshot::empty(SessionKey::validated(profile,p,id).unwrap());s.canonical_meta.runtime_id=Some(runtime.into());s.native_ext=match p {ProviderId::Codex=>json!({"codexOwner":{"runtimeId":runtime}}),_=>json!({"claudeOwner":{"runtimeId":runtime}})};store.replace_snapshot(s);}
        let listener=tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();let base=format!("http://{}",listener.local_addr().unwrap());
        let routes:axum::Router=rt.routes();let server=tokio::spawn(async move{axum::serve(listener,routes).await.unwrap()});
        let http=reqwest::Client::new();
        let binding=json!({"ownerGeneration":"owner","revision":1,"profile":"work","runtimeId":"local","installIdentity":"1:42","installed":true,"executorRevision":0});
        let heartbeat=http.post(format!("{base}/api/local/session-host/activity")).header("x-agclio-host-control","a".repeat(64)).json(&json!({"profile":"work","foreground":true,"pressure":false,"focus":null,"backgroundAgeMs":null,"startupRemainingMs":null,"externalWork":false,"runtimeBinding":binding})).send().await.unwrap();
        assert!(heartbeat.status().is_success(),"heartbeat {:?}",heartbeat.text().await);
        let request=|op:&str,args:Value,profile:&str|json!({"profile":profile,"runtimeId":"local","cwd":"/projects","executorRevision":0,"installIdentity":"1:42","defaultProvider":"codex","operation":op,"args":args});
        let post=|q:Value|http.post(format!("{base}/api/local/external-mcp")).header("x-agclio-host-control","a".repeat(64)).json(&q).send();
        assert!(!http.post(format!("{base}/api/local/external-mcp")).json(&request("status",json!({}),"work")).send().await.unwrap().status().is_success());
        assert!(!post(request("status",json!({}),"other")).await.unwrap().status().is_success());
        let rows:Value=post(request("list_sessions",json!({}),"work")).await.unwrap().json().await.unwrap();
        assert_eq!(rows["result"]["sessions"].as_array().unwrap().len(),2);
        assert!(!post(request("get_session",json!({"session_id":"duplicate"}),"work")).await.unwrap().status().is_success());
        assert_eq!(post(request("get_session",json!({"session_id":"duplicate","agent":"codex"}),"work")).await.unwrap().status(),200);
        assert_eq!(creates.load(Ordering::SeqCst),0);assert_eq!(sends.load(Ordering::SeqCst),0);
        let run=request("run_agent",json!({"prompt":"actual test","request_id":"stable-test","wait_seconds":5}),"work");
        let first:Value=post(run.clone()).await.unwrap().json().await.unwrap();
        assert_eq!(first["result"]["status"],"idle","{first}");
        assert_eq!(first["result"]["reply"],"actual reply");
        assert_eq!(first["result"]["session_id"],"real-native");
        let repeat:Value=post(run).await.unwrap().json().await.unwrap();assert_eq!(repeat["result"],first["result"]);
        assert_eq!(creates.load(Ordering::SeqCst),1);assert_eq!(sends.load(Ordering::SeqCst),1);
        assert!(!post(request("run_agent",json!({"prompt":"different","request_id":"stable-test"}),"work")).await.unwrap().status().is_success());
        let stop:Value=post(request("stop_session",json!({"session_id":"real-native","agent":"codex"}),"work")).await.unwrap().json().await.unwrap();
        assert_eq!(stop["result"]["stopped"],false);assert_eq!(stops.load(Ordering::SeqCst),0);
        server.abort();
    }
    #[test]
    fn durable_reservation_and_restart_are_not_replay_permission(){
        let home=tempfile::tempdir().unwrap();let rt=SessionRuntime::builder_with_home(home.path().to_path_buf()).build();
        let q=Request{profile:"work".into(),runtime_id:"local".into(),cwd:"/projects".into(),executor_revision:0,install_identity:"1:42".into(),default_provider:Some(ProviderId::Codex),operation:"run_agent".into(),args:json!({})};
        let p=path(&rt,"stable").unwrap();
        let rec=Intent{fingerprint:"original".into(),epoch:rt.store.bridge_epoch(),txn:txn("stable"),profile:q.profile.clone(),runtime_id:q.runtime_id.clone(),agent:ProviderId::Codex,session_id:None,install_identity:q.install_identity.clone(),result:json!({"status":"starting"})};
        assert!(reserve(&p,&rec).unwrap());assert!(!reserve(&p,&rec).unwrap());
        let restarted=SessionRuntime::builder_with_home(home.path().to_path_buf()).build();
        assert_eq!(receipt(&restarted,&q,"stable",&p).unwrap()["status"],"unknown");
        let mut changed=q.clone();changed.runtime_id="other".into();assert!(receipt(&restarted,&changed,"stable",&p).is_err());
    }
}
