//! One-shot execution of an occurrence claimed by the Android host ledger.
 //! Scheduling and OS keep-awake remain outside Rust. This route uses the same
 //! session driver, generation-pinned native receipt and cancellation as the app.
use super::{dispatch_command,err_response,transport_context,CommandQuery,SessionRuntime,
    driver::DriverError,types::{ProviderId,SessionCommand,SessionKey}};
use axum::{body::to_bytes,extract::{Query,State},http::HeaderMap,response::{IntoResponse,Response},Json};
use serde::Deserialize;
use serde_json::{json,Value};
use std::time::Duration;

#[derive(Deserialize)]
#[serde(rename_all="camelCase",deny_unknown_fields)]
pub(super) struct Execution{
    run_id:String,profile:String,runtime_id:String,provider:ProviderId,
    cwd:String,prompt:String,timeout_ms:u64,target:Option<String>,
}
impl Execution{
    fn valid(&self)->bool{
        let target=self.target.as_deref().is_some_and(|v|!v.is_empty()&&v.len()<=256&&!v.chars().any(char::is_control));
        self.cwd.starts_with('/')&&self.cwd.len()<=4096&&!self.cwd.chars().any(char::is_control)
        &&!self.prompt.trim().is_empty()&&self.prompt.len()<=32000&&!self.prompt.contains('\0')
        &&(30000..=480000).contains(&self.timeout_ms)
        &&if matches!(self.provider,ProviderId::Acp|ProviderId::Paseo){target}else{self.target.is_none()}
    }
    fn query(&self)->Query<CommandQuery>{Query(CommandQuery{profile:Some(self.profile.clone()),runtime_id:Some(self.runtime_id.clone())})}
    fn creation(&self)->Value{
        let mut p=json!({"cwd":self.cwd});
        match self.provider {
            ProviderId::Acp=>p["providerId"]=json!(self.target),
            ProviderId::Paseo=>{
                p["provider"]=json!(self.target);p["initialPrompt"]=json!(self.prompt);
                p["clientMessageId"]=json!(self.run_id);p["idempotencyKey"]=json!(self.run_id);
                p["agclioScheduledTxn"]=json!(self.run_id);
            }
            _=>{}
        }
        json!({"command":"create","provider":self.provider,"params":p})
    }
}
async fn command(rt:&SessionRuntime,headers:&HeaderMap,q:&Execution,body:Value)->Result<Value,DriverError>{
    let command:SessionCommand=serde_json::from_value(body).map_err(|e|DriverError::bad_request(e.to_string()))?;
    let response=dispatch_command(State(rt.clone()),headers.clone(),q.query(),Json(command)).await;
    let ok=response.status().is_success();
    let bytes=to_bytes(response.into_body(),8*1024*1024).await.map_err(|_|DriverError::internal("Scheduled command response unavailable"))?;
    let result:Value=serde_json::from_slice(&bytes).map_err(|_|DriverError::internal("Invalid scheduled command response"))?;
    if !ok||result["success"]!=true{return Err(DriverError::conflict(result["error"].as_str().unwrap_or("Native command unconfirmed")));}
    Ok(result)
}

pub(super) async fn execute(State(rt):State<SessionRuntime>,headers:HeaderMap,Json(req):Json<Execution>)->Response{
    if !rt.host_requests.as_ref().is_some_and(|h|h.authorized(&headers)){
        return err_response(DriverError::bad_request("Host control authorization required"));
    }
    if !req.valid(){return err_response(DriverError::bad_request("Invalid scheduled run or native target"));}
    let ctx=match transport_context(&headers,Some(req.profile.clone()),Some(req.runtime_id.clone())){Ok(v)=>v,Err(e)=>return err_response(e)};
    if rt.is_shutting_down(){return err_response(DriverError::unavailable("Host is shutting down"));}
    let limit=Duration::from_millis(req.timeout_ms);
    if let Err(e)=rt.voice.turns.reserve_scheduled(&ctx,&req.run_id,limit){return err_response(e);}
    // An HTTP disconnect must not abandon a live native task. This bounded
    // Rust future keeps the host lease and still reaches exact cancellation.
    match tokio::spawn(async move{
    let _lease=rt.command_lease();
    // The deadline includes native startup, create and send. A cancelled HTTP
    // operation is not a reason to retry a command whose native receipt is absent.
    let result=tokio::time::timeout(limit,async {
        let created=command(&rt,&headers,&req,req.creation()).await?;
        let key:SessionKey=serde_json::from_value(created["snapshot"]["key"].clone())
            .map_err(|_|DriverError::internal("Native creation returned no session key"))?;
        if key.profile!=ctx.profile||key.provider!=req.provider{return Err(DriverError::conflict("Scheduled native owner changed"));}
        if req.provider!=ProviderId::Paseo {
            command(&rt,&headers,&req,json!({"command":"send","provider":req.provider,
              "conversationId":key.conversation_id,"input":req.prompt,
              "clientTxnId":req.run_id,"params":{"agclioScheduledTxn":req.run_id},
              "timeoutMs":req.timeout_ms})).await?;
        }
        loop{
            let current=rt.voice.turns.scheduled_receipt(&rt.store,&ctx.profile,&req.run_id);
            if current["terminal"]==true{return Ok::<_,DriverError>(current);}
            if rt.is_shutting_down(){return Err(DriverError::unavailable("Host is shutting down"));}
            tokio::time::sleep(Duration::from_millis(500)).await;
        }
    }).await;
    match result{
      Ok(Ok(receipt))=>Json(receipt).into_response(),
      _=>{
        // Cancel only the exact confirmed native turn, never a different run or session.
        let _=tokio::time::timeout(Duration::from_secs(10),rt.voice.turns.stop_scheduled(&rt,&ctx.profile,&req.run_id)).await;
        rt.voice.turns.scheduled_unknown(&ctx.profile,&req.run_id,"Native scheduled turn was not confirmed before interruption or deadline");
        Json(rt.voice.turns.scheduled_receipt(&rt.store,&ctx.profile,&req.run_id)).into_response()
      }
    }
    }).await {Ok(response)=>response,Err(_)=>err_response(DriverError::internal("Scheduled owner interrupted"))}
}
#[derive(Deserialize)]
#[serde(rename_all="camelCase",deny_unknown_fields)]
pub(super) struct StopRequest{run_id:String,profile:String}
pub(super) async fn cancel(State(rt):State<SessionRuntime>,headers:HeaderMap,Json(req):Json<StopRequest>)->Response{
    if !rt.host_requests.as_ref().is_some_and(|h|h.authorized(&headers)){return err_response(DriverError::bad_request("Host control authorization required"));}
    let ctx=match transport_context(&headers,Some(req.profile),None){Ok(v)=>v,Err(e)=>return err_response(e)};
    if let Err(e)=rt.voice.turns.cancel_before_admission(&ctx.profile,&req.run_id){return err_response(e);}
    rt.voice.turns.stop_scheduled(&rt,&ctx.profile,&req.run_id).await;
    Json(rt.voice.turns.scheduled_receipt(&rt.store,&ctx.profile,&req.run_id)).into_response()
}
#[cfg(test)] mod tests{
  use super::*;
  fn sample(p:ProviderId)->Execution{Execution{run_id:"01234567-1234-1234-1234-012345678901".into(),profile:"work".into(),runtime_id:"app:linux:debian".into(),provider:p,cwd:"/home".into(),prompt:"review".into(),timeout_ms:480000,target:None}}
  #[test] fn does_not_invent_nested_provider_and_paseo_first_send_is_atomic(){
    let mut acp=sample(ProviderId::Acp);assert!(!acp.valid());acp.target=Some("registered-acp".into());assert!(acp.valid());assert_eq!(acp.creation()["params"]["providerId"],"registered-acp");assert!(acp.creation()["params"]["initialPrompt"].is_null());
    let mut paseo=sample(ProviderId::Paseo);assert!(!paseo.valid());paseo.target=Some("codex".into());assert!(paseo.valid());let c=paseo.creation();assert_eq!(c["params"]["initialPrompt"],"review");assert_eq!(c["params"]["idempotencyKey"],paseo.run_id);
    for provider in [ProviderId::Codex,ProviderId::Claude,ProviderId::Opencode,ProviderId::Dsh,ProviderId::Agy]{let r=sample(provider);assert!(r.valid());assert!(r.creation()["params"]["initialPrompt"].is_null());}
  }
}
